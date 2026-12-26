package com.claws.dsh.desktop;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.Reader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/** 桌面端本地配置：%LOCALAPPDATA%\\CloudDSH\\desktop.properties。
 *  这台机器的计划任务上下文会拒绝 Java 新建文件（AccessDeniedException），但 PowerShell 可以写；
 *  因此所有落盘都支持 PowerShell 子进程兜底，不再依赖 Files.writeString 在建目录/新文件上成功。
 */
public final class DesktopPrefs {
    private Path dir;
    private Path file;
    private final Properties p = new Properties();
    private String initReport = "";
    private String writeMode = "java";

    public DesktopPrefs() {
        String base = System.getenv("LOCALAPPDATA");
        if (base == null || base.isEmpty()) base = System.getProperty("user.home");
        dir = Paths.get(base, "CloudDSH");
        file = dir.resolve("desktop.properties");
        load();
    }

    /**
     * 先用 Java 建目录+写探针；失败后改成 PowerShell New-Item / WriteAllText 写探针。
     * 任何一步失败都把异常类+stack 放进 report（供 DesktopLog 落地）。
     */
    public synchronized boolean ensureWritable() {
        List<Path> candidates = new ArrayList<>();
        candidates.add(dir);
        // 这台机器任务上下文里只有程序目录能由 PowerShell 新建文件（Temp/AppData 目录都被拒），
        // 所以默认位置失败后优先落盘到程序同目录 desktop.properties（设置页会显示实际目录）。
        try { Path appDir = DesktopLog.appDirectory(); if (!candidates.contains(appDir)) candidates.add(appDir); } catch (Throwable ignored) {}
        String appData = System.getenv("APPDATA");
        if (appData != null && !appData.isEmpty()) candidates.add(Paths.get(appData, "CloudDSH"));
        candidates.add(Paths.get(System.getProperty("user.home"), ".clouddsh"));
        candidates.add(Paths.get(System.getProperty("java.io.tmpdir"), "CloudDSH"));
        StringBuilder report = new StringBuilder();
        for (Path cand : candidates) {
            String javaErr = "";
            try {
                Files.createDirectories(cand);
                Path probe = cand.resolve(".write-probe-" + System.nanoTime());
                Files.writeString(probe, "ok");
                Files.deleteIfExists(probe);
                selectCandidate(cand, "java", report);
                return true;
            } catch (Throwable t) {
                javaErr = t.getClass().getName() + ": " + t.getMessage();
                report.append('[').append(cand).append("] java probe: ").append(javaErr).append('\n')
                        .append(DesktopLog.stack(t));
            }
            // PowerShell 子进程：New-Item -Force + WriteAllText（可创建目录/文件）
            try {
                Path probe = cand.resolve(".write-probe-" + System.nanoTime());
                if (DesktopLog.writeFileShell(probe, "ok")) {
                    report.append('[').append(cand).append("] java failed (").append(javaErr)
                            .append(") -> PowerShell probe OK\n");
                    selectCandidate(cand, "powershell", report);
                    return true;
                }
                report.append('[').append(cand).append("] PowerShell probe returned failure: ")
                        .append(DesktopLog.lastShellWriteOutput).append('\n');
            } catch (Throwable t2) {
                report.append('[').append(cand).append("] PowerShell probe exception: ")
                        .append(t2.getClass().getName()).append(": ").append(t2.getMessage()).append('\n')
                        .append(DesktopLog.stack(t2));
            }
        }
        initReport = report.toString();
        return false;
    }

    private void selectCandidate(Path cand, String mode, StringBuilder report) {
        if (!cand.equals(dir)) {
            Path oldDir = dir;
            dir = cand;
            file = cand.resolve("desktop.properties");
            report.append("switch from ").append(oldDir).append(" to ").append(cand).append(" (mode=").append(mode).append(")\n");
            load();
        }
        writeMode = mode;
        initReport = report.toString();
    }

    public synchronized String initReport() { return initReport; }
    public synchronized String writeMode() { return writeMode; }

    public synchronized void load() {
        try (InputStream in = Files.newInputStream(file)) {
            p.load(new InputStreamReader(in, StandardCharsets.UTF_8));
        } catch (Throwable ignored) {}
    }

    public synchronized String get(String k, String def) { return p.getProperty(k, def == null ? "" : def); }

    public synchronized void put(String k, String v) {
        if (v == null) p.remove(k); else p.setProperty(k, v);
        save();
    }

    public synchronized void remove(String k) { p.remove(k); save(); }

    /** 序列化为 ASCII-only properties（Properties.store 会把非 ASCII 转 \\uXXXX）。 */
    private String serialize() {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            p.store(bos, "CloudDSH Desktop");
            return new String(bos.toByteArray(), StandardCharsets.ISO_8859_1);
        } catch (Throwable t) { return null; }
    }

    public synchronized void save() {
        String text = serialize();
        if (text == null) return;
        Throwable last = null;
        // 先试 Java（能写的正常桌面上下文最快）；不要 .tmp，直接写目标文件。
        try {
            Files.createDirectories(dir);
            Files.writeString(file, text, StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
                    java.nio.file.StandardOpenOption.WRITE);
            writeMode = "java";
            return;
        } catch (Throwable t) { last = t; }
        // Java Files 被这台机器的安全策略拒 → 改走 PowerShell 子进程 Set-Content/WriteAllText。
        DesktopLog.log("[prefs] Java save failed (" + (last == null ? "?" : last.getClass().getName() + ": " + last.getMessage())
                + ") -> try PowerShell write " + file);
        if (DesktopLog.writeFileShell(file, text)) {
            writeMode = "powershell";
            DesktopLog.log("[prefs] PowerShell save OK: " + file);
            return;
        }
        DesktopLog.fatal("[prefs] save failed: Java and PowerShell both failed for " + file, last);
    }

    public Path dir() { return dir; }
    public Path file() { return file; }
}
