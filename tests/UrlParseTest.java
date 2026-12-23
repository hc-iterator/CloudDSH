import java.lang.reflect.Method;

/**
 * JVM 单测：直接反射调用 MainActivity 里打包进 APK 的 URL 解析/校验方法。
 * 运行：pwsh tests\run-url-test.ps1
 */
public class UrlParseTest {
    static int pass = 0, fail = 0;

    static void check(String name, boolean ok) {
        if (ok) pass++; else fail++;
        System.out.println((ok ? "PASS " : "FAIL ") + name);
    }

    public static void main(String[] args) throws Exception {
        Class<?> c = Class.forName("com.claws.term.MainActivity");
        Method extract = c.getDeclaredMethod("extractDshUrl", CharSequence.class);
        extract.setAccessible(true);
        Method complete = c.getDeclaredMethod("isCompleteDshUrl", String.class);
        complete.setAccessible(true);
        Method canon = c.getDeclaredMethod("canonicalDshUrl", String.class);
        canon.setAccessible(true);
        Method bare = c.getDeclaredMethod("bareDshUrl", String.class);
        bare.setAccessible(true);

        final String TOK = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-";
        final String HOST = "3300-0fac9b35-57fc-4db6-85af-402bb29bb491.sandbox.dormice.clawsgo.cn";
        final String URL = "https://" + HOST + "/?token=" + TOK;

        check("plain URL extracted", URL.equals(extract.invoke(null, URL)));
        check("plain URL complete", Boolean.TRUE.equals(complete.invoke(null, URL)));

        String ansi = "\u001b[32m" + URL + "\u001b[0m\r\n";
        check("ANSI-wrapped URL cleaned (token intact)", URL.equals(extract.invoke(null, ansi)));

        String transcript = "root@host:~# cat /tmp/dsh_token.txt\r\n" + URL + "\r\nroot@host:~# ";
        check("URL extracted from terminal transcript", URL.equals(extract.invoke(null, transcript)));

        String multi = "https://" + HOST + "/\r\n" + URL + "\r\nhttps://3400-0fac9b35-57fc-4db6-85af-402bb29bb491.sandbox.dormice.clawsgo.cn/\r\n";
        check("no-token gate URL skipped, token URL picked", URL.equals(extract.invoke(null, multi)));

        String url2 = "https://" + HOST + "/?token=ZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZ";
        check("last complete URL wins", url2.equals(extract.invoke(null, URL + "\n" + url2)));

        check("missing token anywhere -> null", extract.invoke(null, "https://" + HOST + "/") == null);
        check("gate fixed URL alone -> null", extract.invoke(null, "https://3400-0fac9b35-57fc-4db6-85af-402bb29bb491.sandbox.dormice.clawsgo.cn/") == null);
        check("truncated token -> null", extract.invoke(null, "https://" + HOST + "/?token=abc") == null);
        check("trailing punctuation stripped", URL.equals(extract.invoke(null, "see " + URL + ").")));

        check("no query rejected", Boolean.FALSE.equals(complete.invoke(null, "https://h/")));
        check("http rejected", Boolean.FALSE.equals(complete.invoke(null, URL.replace("https://", "http://"))));
        check("short token rejected", Boolean.FALSE.equals(complete.invoke(null, "https://h/?token=abc")));
        check("10-char token accepted", Boolean.TRUE.equals(complete.invoke(null, "https://h/?token=abcdefghij")));
        check("token with bad char rejected", Boolean.FALSE.equals(complete.invoke(null, "https://h/?token=abcdefghij%20bad")));
        check("token not first param accepted", Boolean.TRUE.equals(complete.invoke(null, "https://h/?a=1&token=abcdefghijklmnop")));
        check("extra params after token accepted", Boolean.TRUE.equals(complete.invoke(null, "https://h/?token=abcdefghijklmnop&x=1")));
        check("no host rejected", Boolean.FALSE.equals(complete.invoke(null, "https:///?token=abcdefghijklmnop")));
        check("null rejected", Boolean.FALSE.equals(complete.invoke(null, (String) null)));

        check("canonical clean URL unchanged", URL.equals(canon.invoke(null, URL)));
        check("canonical drops extra query/fragment",
                "https://h/?token=abcdefghijklmnop".equals(canon.invoke(null, "https://h/?token=abcdefghijklmnop&x=1#frag")));
        check("canonical forces root path",
                "https://h/?token=abcdefghijklmnop".equals(canon.invoke(null, "https://h/foo?token=abcdefghijklmnop")));
        check("canonical keeps explicit port",
                "https://h:8443/?token=abcdefghijklmnop".equals(canon.invoke(null, "https://h:8443/?a=1&token=abcdefghijklmnop&b=2#x")));

        check("bare URL removes token (notoken variant helper)", ("https://" + HOST + "/").equals(bare.invoke(null, URL)));
        check("bare URL keeps port", "https://h:8443/".equals(bare.invoke(null, "https://h:8443/?token=abcdefghijklmnop")));

        System.out.println("RESULT pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }
}
