package com.claws.dsh.desktop;

/** 手动探针：验证 Edge 临时配置 + remote-debugging-port + CDP 能起来（15 秒后取消，不要求登录）。 */
public final class BrowserLoginProbe {
    public static void main(String[] args) throws Exception {
        DesktopPrefs prefs = new DesktopPrefs();
        DesktopLog.init(prefs);
        BrowserLogin bl = new BrowserLogin("clawsgo", prefs, new BrowserLogin.Listener() {
            @Override public void onStatus(String m) { System.out.println("STATUS " + m); System.out.flush(); }
            @Override public void onToken(String t) { System.out.println("TOKEN_LEN=" + t.length()); System.out.flush(); }
            @Override public void onFinished(String err) { System.out.println("FINISHED " + err); System.out.flush(); }
        });
        Thread t = new Thread(bl::run, "browser-login-probe");
        t.start();
        Thread.sleep(15000);
        System.out.println("PROBE alive=" + t.isAlive()); System.out.flush();
        bl.cancel();
        t.join(5000);
        System.out.println("PROBE_DONE"); System.out.flush();
    }
}
