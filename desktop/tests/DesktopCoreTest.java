package com.claws.dsh.desktop;

import java.lang.reflect.Method;

/** 核心规则 smoke（不联网）：URL 校验/归一、内网限制、四档断点。 */
public final class DesktopCoreTest {
    private static int ok = 0, fail = 0;
    private static void check(String name, boolean b) {
        if (b) ok++; else { fail++; System.out.println("FAIL " + name); }
    }
    public static void main(String[] args) throws Exception {
        check("wide", ResponsiveLayout.metrics(1600, 900).bucket == ResponsiveLayout.Bucket.WIDE);
        check("standard", ResponsiveLayout.metrics(1280, 960).bucket == ResponsiveLayout.Bucket.STANDARD);
        check("square", ResponsiveLayout.metrics(1000, 1000).bucket == ResponsiveLayout.Bucket.SQUARE);
        check("tall", ResponsiveLayout.metrics(800, 1200).bucket == ResponsiveLayout.Bucket.TALL);
        check("lan-192", OtaUpdater.isLanUrl("http://192.168.8.54:8123/latest"));
        check("lan-10", OtaUpdater.isLanUrl("https://10.1.2.3:8443/x"));
        check("not-lan", !OtaUpdater.isLanUrl("https://example.com/x"));
        Method m = DesktopApp.class.getDeclaredMethod("isCompleteDshUrl", String.class);
        m.setAccessible(true);
        check("url-good", (Boolean)m.invoke(null, "https://3300-x.sandbox.test/?token=abcdefghijklmnop"));
        check("url-short", !(Boolean)m.invoke(null, "https://3300-x.sandbox.test/?token=abc"));
        check("url-no-token", !(Boolean)m.invoke(null, "https://3300-x.sandbox.test/"));
        check("url-http", !(Boolean)m.invoke(null, "http://3300-x.sandbox.test/?token=abcdefghijklmnop"));
        Method c = DesktopApp.class.getDeclaredMethod("canonicalDshUrl", String.class);
        c.setAccessible(true);
        check("canonical", "https://h.test/?token=abcdefghijklmnop".equals(c.invoke(null, "https://h.test/?a=1&token=abcdefghijklmnop#x")));
        System.out.println("DesktopCoreTest ok=" + ok + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }
}
