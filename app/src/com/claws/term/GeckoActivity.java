package com.claws.term;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.WindowManager;
import java.util.ArrayList;
import java.util.List;

import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoView;
import org.mozilla.geckoview.WebExtension;

/**
 * v0.90：最新 GeckoView（162）最小内嵌页。
 * intent.getExtra("url") 指定要加载的页面；没有就给 ClawsGO 登录页。
 */
public class GeckoActivity extends Activity {
    private static final String TAG = "ClawsTerm";
    private GeckoRuntime runtime;
    private GeckoSession session;
    private GeckoView view;
    private volatile boolean tokenDelivered = false;
    private static final int REQ_GECKO_FILE = 4201;
    private static final int GECKO_FILE_PROMPT_MULTIPLE = 2; // GeckoSession.PromptDelegate.FilePrompt.Type.MULTIPLE
    private GeckoSession.PromptDelegate.FilePrompt pendingFilePrompt;
    private GeckoResult<GeckoSession.PromptDelegate.PromptResponse> pendingFileResult;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // P35 修复：GeckoActivity 之前没有声明 windowSoftInputMode，键盘弹出时窗口不 resize，
        // GeckoView 的输入框被 IME 挡住。与 MainActivity 一致：adjustResize，让 GeckoView 高度随 IME 缩小。
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED);
        String url = getIntent() != null ? getIntent().getStringExtra("url") : null;
        if (url == null || url.isEmpty()) url = "https://app.clawsgo.cn/login";
        Log.i(TAG, "[gecko] GeckoActivity onCreate url=" + url + " sdk=" + Build.VERSION.SDK_INT);
        try {
            runtime = GeckoRuntime.getDefault(this);
            Log.i(TAG, "[gecko] GeckoRuntime.getDefault ok");
            installTokenExtension(runtime);
            session = new GeckoSession();
            session.setPromptDelegate(new GeckoSession.PromptDelegate() {
                @Override public GeckoResult<GeckoSession.PromptDelegate.PromptResponse> onFilePrompt(
                        GeckoSession s, GeckoSession.PromptDelegate.FilePrompt prompt) {
                    return openGeckoFilePrompt(prompt);
                }
            });
            session.setProgressDelegate(new GeckoSession.ProgressDelegate() {
                @Override public void onPageStart(GeckoSession s, String u) {
                    Log.i(TAG, "[gecko] pageStart " + u);
                }
                @Override public void onPageStop(GeckoSession s, boolean success) {
                    Log.i(TAG, "[gecko] pageStop success=" + success);
                }
            });
            session.setContentDelegate(new GeckoSession.ContentDelegate() {
                @Override public void onTitleChange(GeckoSession s, String title) {
                    Log.i(TAG, "[gecko] title=" + title);
                }
                @Override public void onCrash(GeckoSession s) {
                    Log.e(TAG, "[gecko] ContentDelegate.onCrash");
                }
            });
            session.setNavigationDelegate(new GeckoSession.NavigationDelegate() {
                @Override public void onLocationChange(GeckoSession s, String url,
                        java.util.List<GeckoSession.PermissionDelegate.ContentPermission> perms,
                        Boolean hasUserGesture) {
                    Log.i(TAG, "[gecko] location=" + url);
                }
            });
            session.open(runtime);
            Log.i(TAG, "[gecko] session.open ok");
            view = new GeckoView(this);
            view.setSession(session);
            setContentView(view);
            Log.i(TAG, "[gecko] setContentView(GeckoView) ok");
            session.loadUri(url);
            Log.i(TAG, "[gecko] loadUri called");
        } catch (Throwable t) {
            Log.e(TAG, "[gecko] exception: " + Log.getStackTraceString(t));
            finish();
        }
    }

    @Override protected void onDestroy() {
        releasePendingFilePrompt();
        try { if (session != null) session.close(); } catch (Throwable ignored) {}
        super.onDestroy();
    }

    /**
     * v0.4.3：GeckoView 的 <input type=file> / DSH「文件」命令不走 WebChromeClient（那是 WebView）。
     * GeckoView 必须实现 PromptDelegate.onFilePrompt，否则点击文件入口没有系统选择器。
     * 这里打开 ACTION_GET_CONTENT，结果在 onActivityResult 用 prompt.confirm(uri[]) 回传。
     */
    private GeckoResult<GeckoSession.PromptDelegate.PromptResponse> openGeckoFilePrompt(
            GeckoSession.PromptDelegate.FilePrompt prompt) {
        releasePendingFilePrompt();
        final GeckoResult<GeckoSession.PromptDelegate.PromptResponse> result = new GeckoResult<>();
        try {
            Intent pick = new Intent(Intent.ACTION_GET_CONTENT);
            pick.addCategory(Intent.CATEGORY_OPENABLE);
            String[] mimes = prompt.mimeTypes;
            List<String> validMimes = new ArrayList<>();
            if (mimes != null) {
                for (String mime : mimes) if (mime != null && !mime.trim().isEmpty()) validMimes.add(mime.trim());
            }
            if (validMimes.size() == 1) {
                pick.setType(validMimes.get(0));
            } else {
                pick.setType("*/*");
                if (!validMimes.isEmpty()) pick.putExtra(Intent.EXTRA_MIME_TYPES, validMimes.toArray(new String[0]));
            }
            if (prompt.type == GECKO_FILE_PROMPT_MULTIPLE) pick.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            pendingFilePrompt = prompt;
            pendingFileResult = result;
            String title = prompt.title == null || prompt.title.trim().isEmpty() ? "选择文件" : prompt.title;
            Log.i(TAG, "[gecko] onFilePrompt type=" + prompt.type + " mimes=" + validMimes + " → ACTION_GET_CONTENT");
            startActivityForResult(Intent.createChooser(pick, title), REQ_GECKO_FILE);
            return result;
        } catch (Throwable t) {
            pendingFilePrompt = null;
            pendingFileResult = null;
            Log.e(TAG, "[gecko] onFilePrompt chooser exception: " + Log.getStackTraceString(t));
            return GeckoResult.fromValue(prompt.dismiss());
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_GECKO_FILE) return;
        GeckoSession.PromptDelegate.FilePrompt prompt = pendingFilePrompt;
        GeckoResult<GeckoSession.PromptDelegate.PromptResponse> result = pendingFileResult;
        pendingFilePrompt = null;
        pendingFileResult = null;
        if (prompt == null || result == null) return;
        try {
            if (resultCode != RESULT_OK || data == null) {
                Log.i(TAG, "[gecko] file chooser cancelled resultCode=" + resultCode);
                result.complete(prompt.dismiss());
                return;
            }
            List<Uri> uris = new ArrayList<>();
            ClipData clip = data.getClipData();
            if (clip != null) {
                for (int i = 0; i < clip.getItemCount(); i++) {
                    Uri u = clip.getItemAt(i).getUri();
                    if (u != null) uris.add(u);
                }
            }
            if (uris.isEmpty() && data.getData() != null) uris.add(data.getData());
            if (uris.isEmpty()) {
                Log.w(TAG, "[gecko] file chooser OK but no uri");
                result.complete(prompt.dismiss());
                return;
            }
            boolean multi = uris.size() > 1 || prompt.type == GECKO_FILE_PROMPT_MULTIPLE;
            GeckoSession.PromptDelegate.PromptResponse response = multi
                    ? prompt.confirm(this, uris.toArray(new Uri[0]))
                    : prompt.confirm(this, uris.get(0));
            Log.i(TAG, "[gecko] file chosen n=" + uris.size() + " multi=" + multi + " → prompt.confirm");
            result.complete(response);
        } catch (Throwable t) {
            Log.e(TAG, "[gecko] file chooser result exception: " + Log.getStackTraceString(t));
            try { result.complete(prompt.dismiss()); } catch (Throwable ignored) {}
        }
    }

    private void releasePendingFilePrompt() {
        try {
            if (pendingFilePrompt != null && pendingFileResult != null) {
                pendingFileResult.complete(pendingFilePrompt.dismiss());
            }
        } catch (Throwable ignored) {}
        pendingFilePrompt = null;
        pendingFileResult = null;
    }

    /** v0.90：GeckoView 没有 evaluateJS；用内置 WebExtension content script 读 localStorage.clawsgo_token 并回传。 */
    private void installTokenExtension(GeckoRuntime rt) {
        try {
            rt.getWebExtensionController()
                    .ensureBuiltIn("resource://android/assets/extensions/claws_token/", "claws-token@clouddsh.local")
                    .accept(ext -> {
                        Log.i(TAG, "[gecko] webext installed id=" + ext.id);
                        WebExtension.MessageDelegate md = new WebExtension.MessageDelegate() {
                            @Override public GeckoResult<Object> onMessage(String nativeApp, Object message, WebExtension.MessageSender sender) {
                                Log.i(TAG, "[gecko] ext message nativeApp=" + nativeApp + " msgLen=" + String.valueOf(message).length());
                                try {
                                    String tv = "";
                                    String href = "";
                                    String type = "";
                                    Log.i(TAG, "[gecko] ext msg class=" + (message == null ? "null" : message.getClass().getName()));
                                    if (message instanceof org.json.JSONObject) {
                                        org.json.JSONObject jo = (org.json.JSONObject) message;
                                        tv = jo.optString("token", "");
                                        href = jo.optString("href", "");
                                        type = jo.optString("type", "");
                                    } else if (message instanceof java.util.Map) {
                                        java.util.Map<?, ?> mm = (java.util.Map<?, ?>) message;
                                        Object v = mm.get("token");
                                        tv = v instanceof String ? (String) v : "";
                                        href = String.valueOf(mm.get("href"));
                                        type = String.valueOf(mm.get("type"));
                                    }
                                    Log.i(TAG, "[gecko] ext diag type=" + type + " tokenLen=" + tv.length() + " href=" + href);
                                    if (!tv.isEmpty() && !tokenDelivered) {
                                        final String token = tv;
                                        tokenDelivered = true;
                                        if ("platform_token".equals(type)) {
                                            Log.i(TAG, "[gecko] got platform userToken len=" + token.length() + " → prefs platform_token + sink");
                                            getSharedPreferences("clawsgo", MODE_PRIVATE).edit().putString("platform_token", token).apply();
                                            runOnUiThread(() -> {
                                                if (MainActivity.geckoPlatformTokenSink != null) MainActivity.geckoPlatformTokenSink.accept(token);
                                                setResult(RESULT_OK);
                                                finish();
                                            });
                                        } else {
                                            Log.i(TAG, "[gecko] got clawsgo_token len=" + token.length() + " → prefs + sink");
                                            getSharedPreferences("clawsgo", MODE_PRIVATE).edit().putString("clawsgo_token", token).apply();
                                            runOnUiThread(() -> {
                                                if (MainActivity.geckoTokenSink != null) MainActivity.geckoTokenSink.accept(token);
                                                setResult(RESULT_OK);
                                                finish();
                                            });
                                        }
                                    }
                                } catch (Throwable t) {
                                    Log.e(TAG, "[gecko] ext msg error: " + t);
                                }
                                return GeckoResult.fromValue(null);
                            }
                        };
                        // content script 的消息要用 SessionController.setMessageDelegate（不是 extension.setMessageDelegate）。
                        session.getWebExtensionController().setMessageDelegate(ext, md, "browser");
                        try { if (session != null) session.reload(); } catch (Throwable ignored) {}
                    }, err -> {
                        Log.e(TAG, "[gecko] webext ensureBuiltIn error: " + err);
                    });
        } catch (Throwable t) {
            Log.e(TAG, "[gecko] webext install exception " + Log.getStackTraceString(t));
        }
    }
}
