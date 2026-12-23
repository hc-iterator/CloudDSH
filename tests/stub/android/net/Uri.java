package android.net;

import java.io.UnsupportedEncodingException;
import java.net.URI;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.List;

/** JVM 单测用最小 android.net.Uri 桩：只实现 MainActivity 的 URL 校验用到的 3 个方法。 */
public final class Uri {
    private final String raw;

    private Uri(String s) { raw = s; }

    public static Uri parse(String s) {
        if (s == null) throw new NullPointerException("uri");
        return new Uri(s);
    }

    private URI j() {
        try { return new URI(raw); } catch (Exception e) { return null; }
    }

    public String getScheme() {
        URI u = j();
        return u == null ? null : u.getScheme();
    }

    public String getHost() {
        URI u = j();
        String h = u == null ? null : u.getHost();
        return h == null || h.isEmpty() ? null : h;
    }

    public int getPort() {
        URI u = j();
        return u == null ? -1 : u.getPort();
    }

    /** 行为对齐 Android：只认 query 里的参数，URL 解码，找不到返回 null。 */
    public String getQueryParameter(String key) {
        String q = j() == null ? null : j().getRawQuery();
        if (q == null) return null;
        for (String pair : q.split("&")) {
            int eq = pair.indexOf('=');
            String k = eq < 0 ? pair : pair.substring(0, eq);
            if (!key.equals(decode(k))) continue;
            return eq < 0 ? "" : decode(pair.substring(eq + 1));
        }
        return null;
    }

    private static String decode(String s) {
        try { return URLDecoder.decode(s, "UTF-8"); } catch (UnsupportedEncodingException e) { return s; }
    }
}
