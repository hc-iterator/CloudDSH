package com.claws.dsh.desktop;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 桌面版 OTA：3600（返回家中 LAN 站点 URL）→ LAN /latest 的 windows* 字段 →
 * 下载 app-image 压缩包 → SHA-256 校验 → 解包 → 退出后 cmd 脚本替换并重启。
 *
 * 仅允许私网/链路本地地址；不跟随重定向。
 */
public final class OtaUpdater {
    private OtaUpdater() {}
    public static final class Release {
        public final long versionCode;
        public final String versionName;
        public final String url;
        public final String sha256;
        public final String notes;
        Release(long c, String n, String u, String s, String notes) {
            this.versionCode = c; this.versionName = n; this.url = u; this.sha256 = s; this.notes = notes == null ? "" : notes;
        }
    }
    @FunctionalInterface public interface Progress { void onProgress(int percent); }

    public static boolean isLanUrl(String s) {
        try {
            URI u = URI.create(s);
            String scheme = u.getScheme();
            if (scheme == null || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) return false;
            String host = u.getHost();
            if (host == null || host.isEmpty()) return false;
            InetAddress[] addrs = InetAddress.getAllByName(host);
            if (addrs == null || addrs.length == 0) return false;
            for (InetAddress a : addrs) if (!(a.isSiteLocalAddress() || a.isLinkLocalAddress())) return false;
            return true;
        } catch (Throwable t) { return false; }
    }

    private static String httpText(String urlString, boolean requireLan, int timeoutMs) throws Exception {
        if (requireLan && !isLanUrl(urlString)) throw new Exception("非家中内网地址");
        HttpURLConnection c = (HttpURLConnection) new URL(urlString).openConnection();
        try {
            c.setInstanceFollowRedirects(false);
            c.setUseCaches(false);
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            c.setRequestMethod("GET");
            c.setRequestProperty("Cache-Control", "no-cache");
            c.setRequestProperty("Connection", "close");
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) throw new Exception("HTTP " + code);
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line).append('\n');
                    if (sb.length() > 200000) throw new Exception("响应过大");
                }
            }
            return sb.toString();
        } finally { try { c.disconnect(); } catch (Throwable ignored) {} }
    }

    public static String discoverLanOrigin() throws Exception {
        String discovered = httpText(DesktopInfo.DISCOVERY_URL, false, 4500).trim();
        int nl = discovered.indexOf('\n');
        if (nl >= 0) discovered = discovered.substring(0, nl).trim();
        if (discovered.startsWith("\"") && discovered.endsWith("\"") && discovered.length() > 1)
            discovered = discovered.substring(1, discovered.length() - 1).trim();
        if (!isLanUrl(discovered)) throw new Exception("发现端返回的不是家里内网网址");
        URI u = URI.create(discovered);
        return u.getScheme() + "://" + u.getRawAuthority() + "/";
    }

    /** 返回 null 表示已是最新；没有 windows* 字段也视为暂无桌面更新。 */
    public static Release check() throws Exception {
        String base = discoverLanOrigin();
        String body = httpText(base + "latest", true, 4500).trim();
        JSONObject j = new JSONObject(body);
        Object wc = j.opt("windowsVersionCode");
        if (wc == null || wc == JSONObject.NULL) return null;   // Low: 无桌面包时四个 windows* 字段都是 null
        long code = j.optLong("windowsVersionCode", -1);
        String name = j.optString("windowsVersionName", "").trim();
        String url = j.optString("windowsUrl", "").trim();
        String sha = j.optString("windowsSha256", "").trim().toLowerCase(Locale.ROOT);
        if (code <= 0) throw new Exception("windowsVersionCode 无效");
        if (url.isEmpty()) throw new Exception("windowsUrl 为空");
        String abs = new URL(new URL(base), url).toString();
        if (!isLanUrl(abs)) throw new Exception("windowsUrl 不是家里内网地址");
        if (sha.length() != 64 || !sha.matches("[0-9a-f]{64}")) throw new Exception("windowsSha256 无效");
        DesktopLog.log("[ota] windows latest=" + name + " (" + code + ") current=" + DesktopInfo.VERSION_CODE + " url=" + abs);
        if (code <= DesktopInfo.VERSION_CODE) return null;
        String notes = j.optString("windowsNotes", j.optString("notes", "")).trim();
        return new Release(code, name, abs, sha, notes);
    }

    public static Path updatesDir() {
        String base = System.getenv("LOCALAPPDATA");
        if (base == null || base.isEmpty()) base = System.getProperty("user.home");
        return Paths.get(base, "CloudDSH", "updates");
    }

    public static File download(Release r, Progress cb) throws Exception {
        if (!isLanUrl(r.url)) throw new Exception("windowsUrl 非内网地址");
        Path dir = updatesDir();
        Files.createDirectories(dir);
        Path part = dir.resolve("CloudDSH-Desktop-v" + r.versionCode + ".zip.part");
        Path out = dir.resolve("CloudDSH-Desktop-v" + r.versionCode + ".zip");
        Files.deleteIfExists(part);
        HttpURLConnection c = (HttpURLConnection) new URL(r.url).openConnection();
        try {
            c.setInstanceFollowRedirects(false);
            c.setUseCaches(false);
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setRequestProperty("Cache-Control", "no-cache");
            c.setRequestProperty("Connection", "close");
            int http = c.getResponseCode();
            if (http != 200) throw new Exception("下载 HTTP " + http);
            long total = c.getContentLengthLong();
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            long got = 0, lastNotify = 0;
            int lastPct = -1;
            try (InputStream in = c.getInputStream(); FileOutputStream fos = new FileOutputStream(part.toFile())) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (n <= 0) continue;
                    fos.write(buf, 0, n);
                    md.update(buf, 0, n);
                    got += n;
                    if (got > 500L * 1024 * 1024) throw new Exception("更新包过大");
                    if (total > 0) {
                        int pct = (int) Math.min(100L, got * 100L / total);
                        if (pct != lastPct && (System.currentTimeMillis() - lastNotify >= 250 || pct == 100)) {
                            lastPct = pct; lastNotify = System.currentTimeMillis();
                            if (cb != null) { try { cb.onProgress(pct); } catch (Throwable ignored) {} }
                        }
                    }
                }
            }
            String actual = hex(md.digest());
            if (!actual.equalsIgnoreCase(r.sha256)) throw new Exception("SHA-256 不匹配");
            try { Files.deleteIfExists(out); } catch (Throwable ignored) {}
            Files.move(part, out, StandardCopyOption.REPLACE_EXISTING);
            DesktopLog.log("[ota] windows APK包 下载/SHA校验通过 size=" + Files.size(out) + " sha256=" + actual);
            return out.toFile();
        } catch (Throwable t) {
            try { Files.deleteIfExists(part); } catch (Throwable ignored) {}
            throw t;
        } finally { try { c.disconnect(); } catch (Throwable ignored) {} }
    }

    private static String hex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return sb.toString();
    }

    /** 解压 zip（防 zip-slip），返回包含 CloudDSH.exe 的 app-image 目录。 */
    public static Path stage(File zip) throws Exception {
        Path work = updatesDir().resolve("staging-" + System.currentTimeMillis());
        Files.createDirectories(work);
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zip)))) {
            ZipEntry e;
            byte[] buf = new byte[65536];
            while ((e = zis.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                String n = e.getName().replace('\\', '/');
                Path dest = work.resolve(n).normalize();
                if (!dest.startsWith(work)) throw new Exception("zip-slip 路径: " + n);
                if (dest.getParent() != null) Files.createDirectories(dest.getParent());
                Path tmp = dest.resolveSibling(dest.getFileName() + ".tmp");
                try (FileOutputStream fos = new FileOutputStream(tmp.toFile())) {
                    int r;
                    while ((r = zis.read(buf)) != -1) fos.write(buf, 0, r);
                }
                Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING);
            }
        }
        List<Path> exes = new ArrayList<>();
        try (java.util.stream.Stream<Path> s = Files.walk(work, 6)) {
            s.filter(Files::isRegularFile).filter(p -> {
                String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
                return n.equals("clouddsh.exe") || (n.endsWith(".exe") && n.contains("clouddsh"));
            }).forEach(exes::add);
        }
        if (exes.isEmpty()) throw new Exception("更新包里找不到 CloudDSH.exe");
        exes.sort((a, b) -> Integer.compare(a.getNameCount(), b.getNameCount()));
        return exes.get(0).getParent();
    }

    private static Path currentExe() {
        try {
            String p = System.getProperty("jpackage.app-path");
            if (p != null && !p.isEmpty()) return Paths.get(p).toAbsolutePath().normalize();
            String cmd = ProcessHandle.current().info().command().orElse("");
            if (!cmd.isEmpty() && cmd.toLowerCase(Locale.ROOT).contains("clouddsh")) return Paths.get(cmd).toAbsolutePath().normalize();
        } catch (Throwable ignored) {}
        return null;
    }

    /**
     * 生成并启动 apply-update.cmd：等本进程退出 → robocopy 新 app-image 覆盖当前安装目录 → 重新启动 exe。
     * 调用方确认后应立即 System.exit(0)。
     */
    public static void applyUpdate(File zip) throws Exception {
        Path newDir = stage(zip);
        Path cur = currentExe();
        if (cur == null) throw new Exception("无法定位当前 CloudDSH.exe（请在打包后的 exe 内更新）");
        Path dstDir = cur.getParent();
        if (dstDir == null) throw new Exception("无法定位安装目录");
        Path script = updatesDir().resolve("apply-update.cmd");
        String nl = "\r\n";
        String s = "@echo off" + nl + "setlocal" + nl
                + "set PID=" + ProcessHandle.current().pid() + nl
                + ":wait" + nl
                + "tasklist /FI \"PID eq %PID%\" | find \"%PID%\" >nul" + nl
                + "if not errorlevel 1 (" + nl + "ping -n 2 127.0.0.1 >nul" + nl + "goto wait" + nl + ")" + nl
                + "robocopy \"" + newDir + "\" \"" + dstDir + "\" /E /COPY:DAT /R:3 /W:1 /NFL /NDL /NJH /NJS /NP > \"%TEMP%\\clouddsh-update.log\" 2>&1" + nl
                + "if errorlevel 8 exit /b 1" + nl
                + "start \"\" \"" + dstDir.resolve("CloudDSH.exe") + "\"" + nl;
        Files.writeString(script, s, StandardCharsets.US_ASCII);
        new ProcessBuilder("cmd.exe", "/c", "start", "", "/min", "cmd.exe", "/c", script.toString()).start();
        DesktopLog.log("[ota] 已启动更新脚本；等待进程退出后替换并重启: " + script);
    }
}
