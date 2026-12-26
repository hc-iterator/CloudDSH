package com.claws.dsh.desktop;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

/**
 * 自动登录：用临时浏览器配置打开系统 Edge/Chrome，开 remote-debugging-port，
 * 通过 CDP Runtime.evaluate 轮询 localStorage 的 clawsgo_token / userToken。
 * 拿到非空 token 后回调 onToken，随即关闭本次登录窗口并清掉临时配置——
 * 用户不需要 F12、Console、复制粘贴任何东西。
 */
public final class BrowserLogin {
    public interface Listener {
        void onStatus(String message);
        void onToken(String token);
        /** err == null 表示成功拿到 token 并已结束。 */
        void onFinished(String err);
    }

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final String provider;            // "clawsgo" | "platform"
    private final DesktopPrefs prefs;
    private final Listener listener;
    private volatile Process browser;
    private volatile boolean cancelled = false;

    public BrowserLogin(String provider, DesktopPrefs prefs, Listener listener) {
        this.provider = provider;
        this.prefs = prefs;
        this.listener = listener;
    }

    public void cancel() {
        cancelled = true;
        stopBrowser();
    }

    public void run() {
        Path profile = null;
        boolean success = false;
        boolean deleteProfile = true;
        try {
            String browserExe = findBrowser();
            if (browserExe == null) {
                listener.onFinished("找不到系统 Edge/Chrome 浏览器，无法打开登录窗口");
                return;
            }
            DesktopLog.log("[login] provider=" + provider + " browser=" + browserExe + " prefsDir=" + prefs.dir());
            // 一定要全新 profile（旧 CloudDSH 目录残留 SingletonLock 会导致 Edge exit 21）。
            // 完全不经 Java 建目录：PowerShell New-Item / cmd mkdir 子进程建 %TEMP%\clouddsh-login-…，
            // 再退到程序同目录、prefs 目录；都失败才复用 prefs 目录。
            String tmpBase = System.getProperty("java.io.tmpdir");
            if (tmpBase == null || tmpBase.isEmpty()) tmpBase = System.getenv("TEMP");
            long stamp = System.currentTimeMillis();
            List<Path> parents = new ArrayList<>();
            parents.add(java.nio.file.Paths.get(tmpBase));
            parents.add(DesktopLog.appDirectory());
            parents.add(prefs.dir());
            Path tempProfile = null;
            for (Path parent : parents) {
                if (parent == null || !Files.isDirectory(parent)) continue;
                Path cand = parent.resolve("clouddsh-login-" + provider + "-" + stamp);
                boolean ok = powerShellMkdir(cand);
                DesktopLog.log("[login] PowerShell New-Item fresh profile=" + cand + " rcOk=" + ok
                        + " exists=" + Files.isDirectory(cand));
                if (!Files.isDirectory(cand)) {
                    boolean cok = cmdMkdir(cand);
                    DesktopLog.log("[login] cmd mkdir fresh profile=" + cand + " rcOk=" + cok
                            + " exists=" + Files.isDirectory(cand));
                }
                if (Files.isDirectory(cand)) { tempProfile = cand; break; }
            }
            if (tempProfile == null && Files.isDirectory(prefs.dir())) {
                // 最后兜底：不创建任何目录，直接把已存在的 prefs 目录交给 Edge 当 user-data-dir。
                tempProfile = prefs.dir();
                deleteProfile = false;
                DesktopLog.log("[login] 所有候选 profile 都建不了 → 复用已存在目录作 Edge --user-data-dir: " + tempProfile);
                powerShellRemoveProfileLocks(tempProfile);
            }
            if (tempProfile == null) {
                DesktopLog.log("[login] 无可用 profile 目录");
                listener.onFinished("自动登录失败：无法创建/定位登录 profile 目录");
                return;
            }
            DesktopLog.log("[login] profile chosen=" + tempProfile + " fresh=" + deleteProfile
                    + " exists=" + Files.isDirectory(tempProfile) + " tmpdir=" + tmpBase);
            profile = tempProfile;
            int port = freePort();
            String url = "platform".equals(provider) ? "https://platform.deepseek.com/sign_in"
                    : "https://app.clawsgo.cn/login";
            List<String> cmd = new ArrayList<>(Arrays.asList(
                    browserExe,
                    "--user-data-dir=" + profile,
                    "--remote-debugging-port=" + port,
                    "--remote-allow-origins=*",
                    "--no-sandbox",
                    "--test-type",
                    "--disable-infobars",
                    "--no-first-run",
                    "--no-default-browser-check",
                    "--disable-extensions",
                    "--disable-sync",
                    "--window-size=1160,820",
                    "--new-window",
                    url
            ));
            // Java ProcessBuilder 直接拼 cmd /c start 时 Edge 从 javaw 子进程启动会秒退（shell 手工起同参数正常）。
            // 改由 PowerShell Start-Process 启动（与用户 shell 实测成功的路径一致），参数用环境变量传，
            // 避免 Java 的 Windows 引号转义把 cmd 命令行拼坏；同时读取并记录 PowerShell 的 stdout/stderr。
            StringBuilder argString = new StringBuilder();
            for (int ai = 1; ai < cmd.size(); ai++) {
                if (argString.length() > 0) argString.append(' ');
                argString.append(cmd.get(ai));
            }
            String ps = "$ErrorActionPreference='Stop'; try { $p=Start-Process -FilePath $env:DC_BROWSER "
                    + "-ArgumentList $env:DC_ARGS -WorkingDirectory $env:DC_WD -PassThru; "
                    + "Write-Output ('DC_STARTED ' + $p.Id); $p.WaitForExit(); "
                    + "Write-Output ('DC_EXITED code=' + $p.ExitCode) } catch { Write-Error $_; exit 1 }";
            String encoded = Base64.getEncoder().encodeToString(ps.getBytes(StandardCharsets.UTF_16LE));
            ProcessBuilder pb = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive",
                    "-EncodedCommand", encoded);
            pb.environment().put("DC_BROWSER", browserExe);
            pb.environment().put("DC_ARGS", argString.toString());
            pb.environment().put("DC_WD", DesktopLog.appDirectory().toString());
            pb.redirectErrorStream(true);
            final Process p = pb.start();
            new Thread(() -> {
                try (java.io.BufferedReader br = new java.io.BufferedReader(
                        new java.io.InputStreamReader(p.getInputStream()))) {
                    String line;
                    while ((line = br.readLine()) != null) DesktopLog.log("[login] ps-launcher: " + line);
                } catch (Throwable ignored) {}
            }, "browser-launcher-log").start();
            browser = p;
            DesktopLog.log("[login] browser launch via PowerShell Start-Process, ps pid=" + p.pid()
                    + " cdpPort=" + port + " url=" + url + " args=" + argString);
            listener.onStatus("登录窗口已打开（本地 CDP 端口 " + port + "），请在该窗口完成登录…完成后会自动回填");
            long started = System.currentTimeMillis();
            long deadline = started + 600_000L;
            boolean everUp = false;
            long lastUp = 0L;
            while (!cancelled && System.currentTimeMillis() < deadline) {
                List<JSONObject> pages = fetchPages(port);
                if (pages != null) {
                    everUp = true;
                    lastUp = System.currentTimeMillis();
                    for (JSONObject pg : pages) {
                        if (cancelled) break;
                        if (!"page".equals(pg.optString("type"))) continue;
                        if (!pg.optString("url", "").startsWith("https://")) continue;
                        String wsUrl = pg.optString("webSocketDebuggerUrl", "");
                        if (wsUrl.isEmpty()) continue;
                        String tok = eval(wsUrl, tokenExpression());
                        if (tok == null) continue;
                        tok = tok.trim();
                        if ("platform".equals(provider)) tok = normalizePlatform(tok);
                        if (tok.length() < 10) continue;
                        success = true;
                        DesktopLog.log("[login] CDP 读到 " + provider + " token（len=" + tok.length() + "，不打印）");
                        listener.onToken(tok);
                        listener.onFinished(null);
                        closePages(port);
                        return;
                    }
                }
                long now = System.currentTimeMillis();
                if (!p.isAlive()) {
                    // 某些 Edge 版本会由 launcher 先退出而主进程继续在后台起 CDP；不要用 launcher 退出当窗口关闭。
                    if (everUp && now - lastUp > 3000L) {
                        listener.onFinished("登录窗口已关闭，未取得 Token");
                        return;
                    }
                    if (!everUp && now - started > 15000L) {
                        listener.onFinished("登录窗口没能打开（可能启动失败或已被关闭）");
                        return;
                    }
                }
                Thread.sleep(650L);
            }
            if (cancelled) listener.onFinished("已取消登录");
            else if (System.currentTimeMillis() >= deadline) listener.onFinished("登录超时（10 分钟），请重试");
            else listener.onFinished("登录窗口已关闭，未取得 Token");
        } catch (Throwable t) {
            DesktopLog.fatal("[login] EXCEPTION provider=" + provider + " " + t.getClass().getName() + ": " + t.getMessage(), t);
            if (!success) listener.onFinished("自动登录失败: " + t.getClass().getSimpleName() + ": " + t.getMessage());
        } finally {
            stopBrowser();
            if (deleteProfile) cleanup(profile);
        }
    }

    private static String readProcessOutput(Process pr, int maxLen) {
        try (java.io.BufferedReader br = new java.io.BufferedReader(
                new java.io.InputStreamReader(pr.getInputStream()))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null && sb.length() < maxLen) {
                if (sb.length() > 0) sb.append(" | ");
                sb.append(line);
            }
            return sb.length() > maxLen ? sb.substring(0, maxLen) : sb.toString();
        } catch (Throwable t) { return ""; }
    }

    private static boolean powerShellMkdir(Path p) {
        try {
            ProcessBuilder pb = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
                    "New-Item -ItemType Directory -Force -Path $env:DC_LOGIN_PROFILE -ErrorAction Stop | Out-Null");
            pb.environment().put("DC_LOGIN_PROFILE", p.toString());
            pb.redirectErrorStream(true);
            Process pr = pb.start();
            boolean done = pr.waitFor(12, TimeUnit.SECONDS);
            String out = readProcessOutput(pr, 1600);
            int rc = done ? pr.exitValue() : -1;
            if (!done) pr.destroyForcibly();
            DesktopLog.log("[login] ps-mkdir rc=" + rc + " out=" + out);
            return Files.isDirectory(p);
        } catch (Throwable t) {
            DesktopLog.log("[login] ps-mkdir exception: " + t);
            return false;
        }
    }

    private static boolean cmdMkdir(Path p) {
        try {
            ProcessBuilder pb = new ProcessBuilder("cmd.exe", "/c", "mkdir", p.toString());
            pb.redirectErrorStream(true);
            Process pr = pb.start();
            boolean done = pr.waitFor(6, TimeUnit.SECONDS);
            String out = readProcessOutput(pr, 1200);
            int rc = done ? pr.exitValue() : -1;
            if (!done) pr.destroyForcibly();
            DesktopLog.log("[login] cmd-mkdir rc=" + rc + " out=" + out);
            return Files.isDirectory(p);
        } catch (Throwable t) {
            DesktopLog.log("[login] cmd-mkdir exception: " + t);
            return false;
        }
    }

    /** 复用旧 profile 前尝试清掉 Chromium 的 Singleton 与 lockfile（无新目录可用时的最后兜底，避免 exit 21）。 */
    private static void powerShellRemoveProfileLocks(Path dir) {
        try {
            String ps = "foreach($n in @('SingletonLock','SingletonCookie','SingletonSocket','lockfile')){"
                    + "$p=Join-Path $env:DC_PROFILE $n; if(Test-Path -LiteralPath $p){"
                    + " Remove-Item -LiteralPath $p -Force -ErrorAction SilentlyContinue; Write-Output ('removed ' + $n) } }";
            ProcessBuilder pb = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", ps);
            pb.environment().put("DC_PROFILE", dir.toString());
            pb.redirectErrorStream(true);
            Process pr = pb.start();
            boolean done = pr.waitFor(8, TimeUnit.SECONDS);
            String out = readProcessOutput(pr, 1200);
            int rc = done ? pr.exitValue() : -1;
            if (!done) pr.destroyForcibly();
            DesktopLog.log("[login] cleanup reused-profile locks rc=" + rc + " out=" + out);
        } catch (Throwable t) { DesktopLog.log("[login] cleanup locks exception: " + t); }
    }

    private String tokenExpression() {
        if ("platform".equals(provider)) {
            return "(()=>{try{let v=localStorage.getItem('userToken')||'';try{let j=JSON.parse(v);if(j&&typeof j==='object')v=j.value||j.token||''}catch(e){}return v||''}catch(e){return ''}})()";
        }
        return "(()=>{try{return localStorage.getItem('clawsgo_token')||''}catch(e){return ''}})()";
    }

    private static String normalizePlatform(String raw) {
        String v = raw == null ? "" : raw.trim();
        if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) v = v.substring(1, v.length() - 1);
        try {
            JSONObject j = new JSONObject(v);
            String x = j.optString("value", j.optString("token", ""));
            if (!x.isEmpty()) v = x;
        } catch (Throwable ignored) {}
        return v.trim().replace("\r", "").replace("\n", "");
    }

    private static String findBrowser() {
        String pf = System.getenv("ProgramFiles");
        String pf86 = System.getenv("ProgramFiles(x86)");
        String local = System.getenv("LOCALAPPDATA");
        List<String> paths = new ArrayList<>();
        if (pf86 != null) paths.add(pf86 + "\\Microsoft\\Edge\\Application\\msedge.exe");
        if (pf != null) paths.add(pf + "\\Microsoft\\Edge\\Application\\msedge.exe");
        if (local != null) paths.add(local + "\\Microsoft\\Edge\\Application\\msedge.exe");
        if (pf != null) paths.add(pf + "\\Google\\Chrome\\Application\\chrome.exe");
        if (pf86 != null) paths.add(pf86 + "\\Google\\Chrome\\Application\\chrome.exe");
        if (local != null) paths.add(local + "\\Google\\Chrome\\Application\\chrome.exe");
        for (String p : paths) {
            try { if (Files.isRegularFile(Path.of(p))) return p; } catch (Throwable ignored) {}
        }
        return null;
    }

    private static int freePort() throws IOException {
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return ss.getLocalPort();
        }
    }

    private static List<JSONObject> fetchPages(int port) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/json/list"))
                    .timeout(Duration.ofSeconds(2)).GET().build();
            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) return null;
            JSONArray arr = new JSONArray(resp.body());
            List<JSONObject> out = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) out.add(arr.getJSONObject(i));
            return out;
        } catch (Throwable t) { return null; }
    }

    /** 用 CDP HTTP /json/close 关掉登录窗口的标签页（通过 cmd start 启动时拿不到 Edge 的 pid）。 */
    private static void closePages(int port) {
        try {
            List<JSONObject> pages = fetchPages(port);
            if (pages == null) return;
            for (JSONObject pg : pages) {
                if (!"page".equals(pg.optString("type"))) continue;
                String id = pg.optString("id", "");
                if (id.isEmpty()) continue;
                try {
                    HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/json/close/" + id))
                            .timeout(Duration.ofSeconds(2)).GET().build();
                    HTTP.send(req, HttpResponse.BodyHandlers.ofString());
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    /** 单次 CDP Runtime.evaluate（只读 localStorage），任何错误返回 null。 */
    private static String eval(String wsUrl, String expression) {
        CompletableFuture<String> fut = new CompletableFuture<>();
        StringBuilder buf = new StringBuilder();
        final WebSocket[] holder = new WebSocket[1];
        try {
            String request = new JSONObject().put("id", 1).put("method", "Runtime.evaluate")
                    .put("params", new JSONObject().put("expression", expression).put("returnByValue", true)
                            .put("awaitPromise", true)).toString();
            WebSocket ws = HTTP.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(2))
                    .buildAsync(URI.create(wsUrl), new WebSocket.Listener() {
                        @Override public void onOpen(WebSocket w) {
                            holder[0] = w;
                            try { w.sendText(request, true); } catch (Throwable e) { fut.completeExceptionally(e); }
                            w.request(1);
                        }
                        @Override public CompletionStage<?> onText(WebSocket w, CharSequence data, boolean last) {
                            buf.append(data);
                            if (last) {
                                String msg = buf.toString(); buf.setLength(0);
                                try {
                                    JSONObject o = new JSONObject(msg);
                                    if (o.has("id") && o.optInt("id") == 1) {
                                        JSONObject r = o.optJSONObject("result");
                                        JSONObject res = r == null ? null : r.optJSONObject("result");
                                        if (r != null && r.has("exceptionDetails")) { fut.complete(""); return null; }
                                        Object v = res == null ? null : res.opt("value");
                                        fut.complete(v == null || v == JSONObject.NULL ? "" : String.valueOf(v));
                                    }
                                } catch (Throwable ignored) {}
                            }
                            w.request(1);
                            return null;
                        }
                        @Override public void onError(WebSocket w, Throwable t) { fut.completeExceptionally(t); }
                        @Override public CompletionStage<?> onClose(WebSocket w, int code, String reason) {
                            if (!fut.isDone()) fut.complete("");
                            return null;
                        }
                    }).get(3, TimeUnit.SECONDS);
            String result = fut.get(2, TimeUnit.SECONDS);
            try { ws.abort(); } catch (Throwable ignored) {}
            return result;
        } catch (Throwable t) {
            try { if (holder[0] != null) holder[0].abort(); } catch (Throwable ignored) {}
            return null;
        }
    }

    private void stopBrowser() {
        Process p = browser;
        if (p == null) return;
        try {
            List<ProcessHandle> kids = new ArrayList<>();
            p.descendants().forEach(kids::add);
            for (ProcessHandle k : kids) { try { k.destroy(); } catch (Throwable ignored) {} }
            p.destroy();
            if (!p.waitFor(2, TimeUnit.SECONDS)) {
                p.descendants().forEach(h -> { try { h.destroyForcibly(); } catch (Throwable ignored) {} });
                p.destroyForcibly();
            }
        } catch (Throwable ignored) {}
    }

    private static void cleanup(Path profile) {
        if (profile == null) return;
        try {
            Thread.sleep(300L);
            try (java.util.stream.Stream<Path> s = Files.walk(profile)) {
                s.sorted(java.util.Comparator.reverseOrder()).forEach(pp -> {
                    try { Files.deleteIfExists(pp); } catch (Throwable ignored) {}
                });
            }
        } catch (Throwable ignored) {}
    }
}
