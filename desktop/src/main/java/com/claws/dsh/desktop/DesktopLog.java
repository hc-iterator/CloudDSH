package com.claws.dsh.desktop;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.function.Consumer;

/** 轻量日志：stderr + %LOCALAPPDATA%\\CloudDSH\\desktop.log；UI 另有最近一行状态。 */
public final class DesktopLog {
    private DesktopLog() {}
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    private static volatile Path filePath;
    private static volatile Consumer<String> uiSink;

    /** 程序所在目录：打包后优先 jpackage.app-path 的父目录；开发运行时由 jar/classes 位置或 user.dir 推断。 */
    public static Path appDirectory() {
        try {
            String app = System.getProperty("jpackage.app-path");
            if (app != null && !app.isEmpty()) {
                Path p = java.nio.file.Paths.get(app).toAbsolutePath();
                if (p.getParent() != null) return p.getParent();
            }
        } catch (Throwable ignored) {}
        try {
            java.net.URL u = DesktopLog.class.getProtectionDomain().getCodeSource().getLocation();
            if (u != null) {
                Path p = java.nio.file.Paths.get(u.toURI()).toAbsolutePath();
                if (Files.isRegularFile(p)) {
                    Path app = p.getParent();
                    if (app != null && app.getParent() != null) return app.getParent();
                    if (app != null) return app;
                }
                return p;
            }
        } catch (Throwable ignored) {}
        return java.nio.file.Paths.get(System.getProperty("user.dir")).toAbsolutePath();
    }

    /**
     * 日志优先写「程序同目录\desktop.log」，其次 prefs 目录、user.home\.clouddsh、java.io.tmpdir。
     * 每个失败候选的异常类+stack 记到最后选中的日志里（若全失败则由 appendDesktopDiagnostic 尝试外部路径）。
     */
    public static void init(DesktopPrefs prefs) {
        Path appDir = appDirectory();
        Path[] cands;
        try {
            cands = new Path[] {
                    appDir.resolve("desktop.log"),
                    prefs.dir().resolve("desktop.log"),
                    java.nio.file.Paths.get(System.getProperty("user.home"), ".clouddsh", "desktop.log"),
                    java.nio.file.Paths.get(System.getProperty("java.io.tmpdir"), "clouddsh-desktop.log")
            };
        } catch (Throwable t) {
            cands = new Path[] { appDir.resolve("desktop.log") };
        }
        StringBuilder failures = new StringBuilder();
        filePath = null;
        for (Path p : cands) {
            try {
                if (p.getParent() != null) Files.createDirectories(p.getParent());
                Files.writeString(p, "", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                filePath = p;
                break;
            } catch (Throwable t) {
                failures.append('[').append(p).append("] ").append(t.getClass().getName()).append(": ")
                        .append(t.getMessage()).append('\n').append(stack(t));
            }
        }
        if (filePath == null) {
            System.err.println("[log] no candidate writable:\n" + failures);
            appendDesktopDiagnostic("[log] no candidate writable:\n" + failures);
        } else if (failures.length() > 0) {
            log("[log] some log candidates failed (selected " + filePath + "):\n" + failures);
        }
    }
    public static void setUiSink(Consumer<String> sink) { uiSink = sink; }
    public static String stack(Throwable t) {
        if (t == null) return "";
        java.io.StringWriter sw = new java.io.StringWriter();
        t.printStackTrace(new java.io.PrintWriter(sw));
        return sw.toString();
    }
    private static boolean writeLineJava(Path p, String line) {
        try {
            Files.writeString(p, line, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            return true;
        } catch (Throwable ignored) { return false; }
    }
    /** Java 文件 API 被安全软件/令牌拦时，用外部 PowerShell Add-Content 作为最后的日志通道。 */
    private static boolean writeLineShell(Path p, String line) {
        try {
            ProcessBuilder pb = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
                    "Add-Content -LiteralPath $env:DC_LOG_PATH -Value $env:DC_LOG_LINE -Encoding UTF8 -ErrorAction Stop");
            pb.environment().put("DC_LOG_PATH", p.toString());
            pb.environment().put("DC_LOG_LINE", line);
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            Process pr = pb.start();
            if (!pr.waitFor(8, java.util.concurrent.TimeUnit.SECONDS)) { pr.destroyForcibly(); return false; }
            return pr.exitValue() == 0;
        } catch (Throwable ignored) { return false; }
    }
    /** 最近一次 writeFileShell 的输出（供确保写入成功/失败原因日志）。 */
    public static volatile String lastShellWriteOutput = "";
    /** 覆盖写一个文件（必要时由 PowerShell 建父目录）；用 UTF-8 无 BOM。失败必须返回 false。 */
    public static boolean writeFileShell(Path p, String text) {
        try {
            ProcessBuilder pb = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
                    "$ErrorActionPreference='Stop'; try { $d=Split-Path -Parent $env:DC_WRITE_PATH; "
                    + "if($d){New-Item -ItemType Directory -Force -Path $d -ErrorAction Stop | Out-Null}; "
                    + "[IO.File]::WriteAllText($env:DC_WRITE_PATH,$env:DC_WRITE_TEXT,(New-Object Text.UTF8Encoding($false))); exit 0 "
                    + "} catch { Write-Output ('DC_WRITE_ERROR ' + $_.Exception.GetType().FullName + ': ' + $_.Exception.Message); exit 9 }");
            pb.environment().put("DC_WRITE_PATH", p.toString());
            pb.environment().put("DC_WRITE_TEXT", text);
            pb.redirectErrorStream(true);
            Process pr = pb.start();
            if (!pr.waitFor(12, java.util.concurrent.TimeUnit.SECONDS)) { pr.destroyForcibly(); lastShellWriteOutput = "timeout"; return false; }
            String out = "";
            try (java.io.InputStream is = pr.getInputStream()) {
                out = new String(is.readAllBytes(), StandardCharsets.UTF_8).trim();
            } catch (Throwable ignored) {}
            lastShellWriteOutput = out;
            return pr.exitValue() == 0;
        } catch (Throwable ignored) { return false; }
    }
    private static boolean appendLine(Path p, String line) {
        return writeLineJava(p, line) || writeLineShell(p, line);
    }
    /** 额外写诊断：Java 写失败就调 shell；再失败尝试桌面固定诊断文件/临时目录。 */
    public static void appendDesktopDiagnostic(String msg) {
        String line = FMT.format(LocalDateTime.now()) + " " + msg + System.lineSeparator();
        if (appendLine(java.nio.file.Paths.get("C:\\Users\\Chen\\Desktop\\clouddsh-log.txt"), line)) return;
        if (appendLine(java.nio.file.Paths.get(System.getProperty("java.io.tmpdir"), "clouddsh-log.txt"), line)) return;
        Path p2 = java.nio.file.Paths.get(System.getProperty("user.home"), "Desktop", "clouddsh-log.txt");
        if (!p2.toString().equalsIgnoreCase("C:\\Users\\Chen\\Desktop\\clouddsh-log.txt")) appendLine(p2, line);
        if (filePath == null) appendLine(appDirectory().resolve("desktop.log"), line);
    }
    /** 普通日志 + 桌面固定诊断文件（带完整 stack）。 */
    public static void fatal(String msg, Throwable t) {
        String full = msg + (t == null ? "" : "\n" + stack(t));
        try { log(full); } catch (Throwable ignored) {}
        appendDesktopDiagnostic(full);
    }

    public static void log(String msg) {
        String line = FMT.format(LocalDateTime.now()) + " " + msg;
        System.err.println(line);
        Path f = filePath;
        if (f != null) {
            synchronized (DesktopLog.class) {
                try { Files.writeString(f, line + System.lineSeparator(), StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND); } catch (Throwable ignored) {}
            }
        }
        Consumer<String> sink = uiSink;
        if (sink != null) { try { sink.accept(line); } catch (Throwable ignored) {} }
    }
    public static Path file() { return filePath; }
}
