package com.claws.term;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputType;
import android.util.Base64;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

/**
 * CloudDSH 新版界面（连接逻辑沿用旧版）：
 *   主界面：顶部虚拟机 Token 输入框 → 中间三步进度（拉起云主机 / 拉起 DSH / 打开 DSH 连接）→ 底部按钮。
 *   第三步就绪后按钮文字变「打开Chrome浏览器」，点击切到「Token 分配显示界面」；
 *   Token 分配界面：上面已分配 Token 列表（掩码 / 删除原因），底部同一个按钮「打开网页端」。
 *   旧逻辑保留：token → getTeams → getHosts → openHostView → createTerminalTicket
 *   → okhttp WebSocket /terminal/ws → 发 bash ~/up.sh → 轮询 /tmp/dsh_token.txt → 解析 URL
 *   → 选择打开方式（选浏览器并记住 browser_pkg / 复制链接 / 内置 LocalProxy）与 WebView 登录取 clawsgo_token。
 */
public class MainActivity extends Activity implements LocalProxy.AssetSource {
    private static final String API = "https://api.clawsgo.cn";
    private static final String TAG = "ClawsTerm";
    /** v0.90：GeckoView 内置 WebExtension 回传 clawsgo_token 的桥。 */
    public static volatile java.util.function.Consumer<String> geckoTokenSink;
    /** v0.93：GeckoView 内置 WebExtension 回传 platform userToken 的桥。 */
    public static volatile java.util.function.Consumer<String> geckoPlatformTokenSink;
    /** 直开那条路保留给新版 WebView 手机（如红米K20）：改 true 即走 ACTION_VIEW；默认 false 走 LocalProxy 降级。 */
    private static final boolean USE_DIRECT = false;

    private static final String PREFS = "clawsgo";
    private static final String KEY_TOKEN = "clawsgo_token";
    private static final String KEY_BROWSER = "browser_pkg";
    /** 日志上报小站：POST 纯文本 → 追加到 phone-logs.txt；可改，留空回落这里。 */
    private static final String KEY_LOG_URL = "log_url";
    private static final String DEFAULT_LOG_URL = "http://192.168.8.67:8123/log";
    private static final String KEY_PLATFORM_TOKEN = "platform_token";
    private static final String KEY_LOGIN_PHONE = "login_phone";
    private static final String KEY_OPEN_MODE = "open_mode";       // builtin | chrome | system
    private static final String KEY_LOCAL_MODE = "p35_local_mode"; // false=云DSH, true=本地DSH
    private static final String CHROME_PKG = "org.chromium.chrome";

    // ── 配色 ──
    private static final int C_BG = 0xFFF5F7FB;
    private static final int C_CARD = 0xFFFFFFFF;
    private static final int C_CARD_STROKE = 0xFFE2E8F0;
    private static final int C_FIELD = 0xFFF1F5F9;
    private static final int C_TEXT = 0xFF111827;
    private static final int C_MUTED = 0xFF6B7280;
    private static final int C_DIM = 0xFF9CA3AF;
    private static final int C_ACCENT = 0xFF0284C7;
    private static final int C_PRIMARY = 0xFF2563EB;
    private static final int C_GREEN = 0xFF16A34A;
    private static final int C_RED = 0xFFDC2626;

    // ── 三步 ──
    private static final int ST_COUNT = 3;
    private static final int ST_PENDING = 0, ST_RUNNING = 1, ST_DONE = 2, ST_FAILED = 3;
    private static final String[] STEP_TITLES = {"拉起云主机", "拉起 DSH", "打开 DSH 连接"};
    private static final String[] ST_TEXT = {"未开始", "进行中", "完成", "失败"};
    private final int[] stepState = {ST_PENDING, ST_PENDING, ST_PENDING};
    private final TextView[] stepBadge = new TextView[ST_COUNT];
    private final TextView[] stepTitle = new TextView[ST_COUNT];
    private final TextView[] stepDetail = new TextView[ST_COUNT];
    private final TextView[] stepStatus = new TextView[ST_COUNT];

    // ── 视图 ──
    private FrameLayout appRoot;
    private View mainRoot;
    private LinearLayout tokenRoot, tokenList;
    private TextView go, tokenCount;
    private ScrollView logScroll;
    private TextView logToggle;
    private boolean logExpanded = false;
    private boolean onTokenScreen = false;
    private static final class TokenRowView { String id; long issuedAt; double spentCny; TextView countdown; }
    private final List<TokenRowView> tokenRows = new ArrayList<>();
    private boolean receiverOn = false;

    // v0.93 四级导航：主页面 → ① ClawsGO 登录 ② DeepSeek 登录 ③ 云主机连接 ④ key 分配
    private static final int SCR_HOME = 0, SCR_CONNECT = 1, SCR_CLAWSGO = 2, SCR_DEEPSEEK = 3, SCR_KEYS = 4, SCR_SETTINGS = 5;
    private int currentScreen = SCR_HOME;
    private View homeRoot, clawsgoRoot, deepseekRoot;
    private View p35SettingsRoot;
    private ScrollView p35Scroll;
    private TextView p35ModeCloud, p35ModeLocal;
    private TextView p35HostState, p35DshState, p35HomeState;
    private TextView p35PullHint, p35ConnectLabel, p35OpenText;
    private LinearLayout p35ConnectBtn;
    private ProgressBar p35Spinner;
    private TextView p35HostIdText, p35OpenModeText;
    private EditText p35LogUrlEdit;
    // v0.4.6 OTA：3600 只返回家中 LAN 站点 URL；私有地址 + SHA-256 + 包名校验，不静默安装。
    private static final String OTA_DISCOVERY_URL = "https://3600-0fac9b35-57fc-4db6-85af-402bb29bb491.sandbox.dormice.clawsgo.cn/";
    private static final String OTA_MIME = "application/vnd.android.package-archive";
    private static final String KEY_OTA_PENDING_APK = "ota_pending_apk_path";
    private TextView p35OtaStatus;
    private volatile boolean otaBusy = false;
    private volatile String otaPendingApkPath = null;
    private volatile boolean otaLaunchPending = false;
    private volatile ProgressDialog otaProgressDialog = null;
    private boolean p35LocalMode = false;
    // v0.3.2：本地DSH（家中 PC 经 3500 PC 中转，门禁/取码与云 DSH 同一套滚动码）。
    private static final String LOCAL_DSH_ORIGIN = "https://3500-0fac9b35-57fc-4db6-85af-402bb29bb491.sandbox.dormice.clawsgo.cn";
    private static final String LOCAL_AGENT_BASE = "https://3400-0fac9b35-57fc-4db6-85af-402bb29bb491.sandbox.dormice.clawsgo.cn";
    private static final String KEY_AGENT_SECRET = "token_agent_secret_for_local_dsh";
    private volatile boolean localConnecting = false;
    private volatile boolean localReady = false;
    private volatile int localConnectGen = 0;
    private AlertDialog p35ModeSwitchDialog;
    // v0.4.4 连接计时：elapsedRealtime 毫秒，纯日志诊断，不影响状态机。
    private volatile long p35ConnectT0 = 0L;
    private volatile long p35ConnectLastT = 0L;
    private volatile long p35OpenT0 = 0L;
    private volatile long p35OpenLastT = 0L;
    private float p35PullStartY;
    private boolean p35PullArmed;
    private long lastP35PullMs = 0L;
    private boolean p35AutoStarted = false;
    private boolean p35DeepseekPromptBusy = false;
    private boolean p35DeepseekDeclined = false;
    private String p35LastUiSig = "";
    private static final int REQ_GECKO_CLAWSGO = 2101;
    private static final int REQ_GECKO_DEEPSEEK = 2102;
    /** P35 防御：每 500ms 从权威字段重画主页；即使某个后台回调晚到/漏了一次 update，状态也会自己追上。 */
    private final Runnable p35UiTicker = new Runnable() {
        @Override public void run() {
            p35UpdateUi();
            ui.postDelayed(this, 500);
        }
    };
    private TextView clawsgoStateText, deepseekStateText;
    // v0.94：key 分配页下拉刷新（不引 AndroidX：ScrollView 顶部下拉手势 + 提示行）。
    private ScrollView keyScroll;
    private TextView keyRefreshHint;
    private float keyPullStartY;
    private boolean keyPullArmed;
    private long lastKeyPullRefreshMs = 0L;
    private final Object agentHandleLock = new Object();
    private final java.util.Set<String> manualDeleting = new java.util.HashSet<>();

    private EditText tokenBox;
    private EditText logBox;
    /** v0.89：platform.deepseek.com 的 localStorage.userToken 值（只存 prefs、不打印）。 */
    private EditText platformTokenBox;
    /** v0.89：ClawsGO 用户名（手机号）/密码登录，换新的 clawsgo_token。 */
    private EditText loginPhoneBox;
    private EditText loginPasswordBox;
    /** v0.89：token-agent 控制面状态（secret 只在内存，不打印不落盘）。 */
    private volatile String tokenAgentSecret = "";
    private volatile String tokenAgentBase = "";
    private volatile boolean awaitingAgentSecret = false;
    private volatile int tokenAgentGen = 0;
    private volatile String lastAgentState = "";
    private volatile long lastAgentEpoch = -1;
    private volatile int agentStatusFails = 0;
    private volatile boolean platformBusy = false;
    private volatile long lastUsageAuditMs = 0;
    private volatile String lastPlatformErr = "";
    private TextView out;
    /** 主界面「将要打开的 URL」展示与复制按钮（随解析/刷新更新；只显示实际会交给 ACTION_VIEW 的 target）。 */
    private TextView urlView;
    private volatile String displayedUrl = "";
    /** 日志上报：后台线程队列 + 当前流程转录（自动打开后整份快照再 POST 一次）。 */
    private final Object uploadLock = new Object();
    private final StringBuilder uploadQueue = new StringBuilder();
    private boolean uploadWorkerOn = false;
    private final Object flowLock = new Object();
    private final StringBuilder flowTranscript = new StringBuilder();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final OkHttpClient http = new OkHttpClient();
    private volatile WebSocket ws;
    /** ws 是否仍处于打开状态：刷新最新 token URL 必须走还开着的终端。 */
    private volatile boolean wsConnected = false;
    private final StringBuilder outBuf = new StringBuilder();
    private volatile boolean opened = false;
    private volatile boolean upSent = false;
    private boolean upRetried = false;
    private volatile boolean polling = false;
    private int pollCount = 0;

    // v0.2.1：up.sh 跑完 patch-samesite 并重启 token_agent/dsh_door/dsh_gate、DSH 可响应、
    // /tmp/dsh_token.txt 更新后，才会 echo __UP_READY__。之前 App 在 up.sh 还没完成就读旧
    // URL 并 ACTION_VIEW，撞上 3300/404。看到 marker 前禁止把 terminal 输出当 URL 用。
    private volatile boolean awaitingUpReady = false;
    private volatile boolean upReady = false;
    private long upStartedAt = 0L;
    private int upWaitTicks = 0;

    /** 点「打开网页端」→ 先重读 /tmp/dsh_token.txt 拿当前最新 URL 再打开。 */
    private volatile boolean refreshing = false;
    private static final int REFRESH_MAX_POLLS = 10; // 约 5s + 9×2s ≈ 23s 超时
    /** 最近一次「②复制链接」写进剪贴板的字符串（用于和 ACTION_VIEW 的 data 逐字节对比）。 */
    private volatile String lastCopiedUrl = null;

    private volatile String activeToken = "";
    private volatile boolean connecting = false;
    private volatile boolean urlReady = false;
    /** 每次点「连接」自增，旧连接的 OkHttp 回调/延时任务一律忽略。 */
    private int connSeq = 0;
    /** 每次点「连接」自增，旧的轮询 Runnable 到期后直接作废。 */
    private int pollGen = 0;

    // v0.2.0：云主机 48h 硬死后的自动自愈。一次连接尝试最多自动 rebuild 一次；
    // 成功拿到 DSH URL（onDshUrlReady）后清零，之后还能再自愈。
    private volatile boolean selfHealing = false;
    private volatile int selfHealAttempts = 0;
    /** 只有 getHosts 明确返回过 kind=cloud 的 host 才允许 rebuildHost，避免把 local host 当 cloud 去重建。 */
    private volatile boolean hostHealEligible = false;

    private SharedPreferences prefs() {
        return getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    // ══════════════════════════════════════════════════════════════════
    // 一、界面搭建
    // ══════════════════════════════════════════════════════════════════

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private TextView text(String s, float sp, int color, int style) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setTypeface(Typeface.DEFAULT, style);
        return t;
    }

    private LinearLayout.LayoutParams lp(int w, int h, float weight) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.weight = weight;
        return p;
    }

    private GradientDrawable round(int fill, int stroke, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        if (stroke != Color.TRANSPARENT) g.setStroke(dp(1), stroke);
        return g;
    }

    private GradientDrawable circle(int fill, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(fill);
        if (stroke != Color.TRANSPARENT) g.setStroke(dp(1), stroke);
        return g;
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        try {
            getWindow().setStatusBarColor(C_BG);
            getWindow().setNavigationBarColor(C_BG);
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
            getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        } catch (Throwable ignored) {}

        // v0.3.0 P35：保留旧 builder 只为初始化连接逻辑依赖的 tokenBox/logBox/out/step* 字段，
        // 但这些旧视图不再挂到窗口上；真正显示的是新的轻量文本主页 + 设置页 + 设置里的 Token 分配页。
        mainRoot = buildMainScreen();
        mainRoot.setVisibility(View.GONE);
        tokenRoot = buildTokenScreen();
        tokenRoot.setVisibility(View.GONE);
        homeRoot = buildP35Home();
        p35SettingsRoot = buildP35SettingsScreen();
        p35SettingsRoot.setVisibility(View.GONE);

        appRoot = new FrameLayout(this);
        appRoot.setBackgroundColor(C_BG);
        appRoot.addView(homeRoot, new FrameLayout.LayoutParams(MATCH, MATCH));
        appRoot.addView(tokenRoot, new FrameLayout.LayoutParams(MATCH, MATCH));
        appRoot.addView(p35SettingsRoot, new FrameLayout.LayoutParams(MATCH, MATCH));

        setContentView(appRoot);
        for (int i = 0; i < ST_COUNT; i++) refreshStepStyle(i);
        updateGoButton();
        applyLogVisibility();
        showScreen(SCR_HOME);
        // P35：启动自动尝试连接（等视图接管、prefs 读取完成）。
        ui.postDelayed(() -> { if (!p35AutoStarted) { p35AutoStarted = true; p35OnLaunchAutoConnect(); } }, 450);
        // OTA：启动后异步检查一次，不阻塞连接流程、不改连接状态；无新版静默。
        try {
            String op = prefs().getString(KEY_OTA_PENDING_APK, "");
            if (otaPendingApkPath == null || otaPendingApkPath.isEmpty()) otaPendingApkPath = op;
        } catch (Throwable ignored) {}
        ui.postDelayed(() -> {
            if (!isFinishing() && !otaBusy && (otaPendingApkPath == null || otaPendingApkPath.isEmpty())) p35OtaCheck(false);
        }, 1800);
    }

    @Override protected void onResume() {
        super.onResume();
        ui.removeCallbacks(p35UiTicker);
        ui.post(p35UiTicker);
        if (otaLaunchPending) {
            otaLaunchPending = false;
            otaBusy = false;
        }
        if (otaPendingApkPath == null || otaPendingApkPath.isEmpty()) {
            try { otaPendingApkPath = prefs().getString(KEY_OTA_PENDING_APK, ""); } catch (Throwable ignored) {}
        }
        if (otaPendingApkPath != null && !otaPendingApkPath.isEmpty() && Build.VERSION.SDK_INT >= 26
                && getPackageManager().canRequestPackageInstalls()) {
            final String pending = otaPendingApkPath;
            otaPendingApkPath = null;
            try { prefs().edit().remove(KEY_OTA_PENDING_APK).apply(); } catch (Throwable ignored) {}
            final File f = new File(pending);
            if (f.exists()) {
                otaBusy = true;
                otaLaunchPending = true;
                ui.postDelayed(() -> p35OtaStartInstaller(f), 350L);
            }
        }
    }

    @Override protected void onPause() {
        ui.removeCallbacks(p35UiTicker);
        super.onPause();
    }

    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;

    // ══════════════════════════════════════════════════════════════════
    // P35 CloudDSH 界面重构（v0.3.0）：文本为主、浅色、主页只显示 3 个状态
    // ══════════════════════════════════════════════════════════════════

    private View buildP35Home() {
        p35LocalMode = prefs().getBoolean(KEY_LOCAL_MODE, false);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(C_BG);
        root.setPadding(dp(22), dp(18), dp(22), dp(32));

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView brand = text("CloudDSH", 26, C_TEXT, Typeface.BOLD);
        top.addView(brand, lp(0, WRAP, 1f));
        TextView gear = text("⚙", 24, C_TEXT, Typeface.NORMAL);
        gear.setGravity(Gravity.CENTER);
        gear.setContentDescription("设置");
        gear.setPadding(dp(16), dp(2), dp(2), dp(2));
        gear.setClickable(true);
        gear.setOnClickListener(v -> showScreen(SCR_SETTINGS));
        top.addView(gear, new LinearLayout.LayoutParams(WRAP, WRAP));
        root.addView(top, new LinearLayout.LayoutParams(MATCH, WRAP));

        TextView section = text("连接状态", 12, C_MUTED, Typeface.BOLD);
        section.setLetterSpacing(0.08f);
        LinearLayout.LayoutParams sectionLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        sectionLp.topMargin = dp(24);
        root.addView(section, sectionLp);

        p35PullHint = text("↓ 下拉刷新状态", 12, C_DIM, Typeface.NORMAL);
        p35PullHint.setGravity(Gravity.RIGHT);
        LinearLayout.LayoutParams phLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        phLp.topMargin = dp(4);
        root.addView(p35PullHint, phLp);

        LinearLayout modeBox = new LinearLayout(this);
        modeBox.setOrientation(LinearLayout.HORIZONTAL);
        modeBox.setBackground(round(C_CARD, C_CARD_STROKE, 14f));
        modeBox.setPadding(dp(4), dp(4), dp(4), dp(4));
        LinearLayout.LayoutParams modeLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        modeLp.topMargin = dp(14);
        root.addView(modeBox, modeLp);

        p35ModeCloud = text("云DSH", 15, C_TEXT, Typeface.BOLD);
        p35ModeCloud.setGravity(Gravity.CENTER);
        p35ModeCloud.setPadding(0, dp(11), 0, dp(11));
        p35ModeCloud.setOnClickListener(v -> p35SetLocalMode(false));
        modeBox.addView(p35ModeCloud, lp(0, WRAP, 1f));
        p35ModeLocal = text("本地DSH", 15, C_TEXT, Typeface.BOLD);
        p35ModeLocal.setGravity(Gravity.CENTER);
        p35ModeLocal.setPadding(0, dp(11), 0, dp(11));
        p35ModeLocal.setOnClickListener(v -> p35SetLocalMode(true));
        modeBox.addView(p35ModeLocal, lp(0, WRAP, 1f));

        LinearLayout statusBox = new LinearLayout(this);
        statusBox.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        sbLp.topMargin = dp(12);
        root.addView(statusBox, sbLp);
        p35HostState = p35StatusRow(statusBox, "云主机是否连接", false);
        p35DshState = p35StatusRow(statusBox, "云主机 DSH 是否连上", false);
        p35HomeState = p35StatusRow(statusBox, "家中 DSH 是否连接", true);

        View gap = new View(this);
        LinearLayout.LayoutParams gapLp = new LinearLayout.LayoutParams(MATCH, dp(28));
        root.addView(gap, gapLp);

        p35ConnectBtn = new LinearLayout(this);
        p35ConnectBtn.setOrientation(LinearLayout.HORIZONTAL);
        p35ConnectBtn.setGravity(Gravity.CENTER);
        p35ConnectBtn.setPadding(dp(12), dp(13), dp(12), dp(13));
        p35ConnectBtn.setBackground(round(C_PRIMARY, Color.TRANSPARENT, 14f));
        p35ConnectBtn.setClickable(true);
        p35ConnectBtn.setOnClickListener(v -> p35RequestConnect("点连接"));
        p35Spinner = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        p35Spinner.setIndeterminate(true);
        try { p35Spinner.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(Color.WHITE)); } catch (Throwable ignored) {}
        p35Spinner.setVisibility(View.GONE);
        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(dp(20), dp(20));
        spLp.rightMargin = dp(8);
        p35ConnectBtn.addView(p35Spinner, spLp);
        p35ConnectLabel = text("连接", 17, Color.WHITE, Typeface.BOLD);
        p35ConnectLabel.setGravity(Gravity.CENTER);
        p35ConnectBtn.addView(p35ConnectLabel, new LinearLayout.LayoutParams(WRAP, WRAP));
        root.addView(p35ConnectBtn, new LinearLayout.LayoutParams(MATCH, WRAP));

        p35OpenText = text("打开网页", 16, C_TEXT, Typeface.BOLD);
        p35OpenText.setGravity(Gravity.CENTER);
        p35OpenText.setPadding(dp(12), dp(13), dp(12), dp(13));
        p35OpenText.setBackground(round(C_CARD, C_CARD_STROKE, 14f));
        p35OpenText.setClickable(true);
        p35OpenText.setOnClickListener(v -> p35OnOpenWebClick());
        LinearLayout.LayoutParams openLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        openLp.topMargin = dp(10);
        root.addView(p35OpenText, openLp);

        p35Scroll = new ScrollView(this);
        p35Scroll.setBackgroundColor(C_BG);
        p35Scroll.setFillViewport(true);
        p35Scroll.addView(root, new ScrollView.LayoutParams(MATCH, WRAP));
        p35Scroll.setOnTouchListener((v, ev) -> {
            switch (ev.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    p35PullStartY = ev.getY();
                    p35PullArmed = p35Scroll.getScrollY() == 0;
                    break;
                case android.view.MotionEvent.ACTION_MOVE:
                    if (p35PullArmed && p35Scroll.getScrollY() == 0) {
                        float dy = ev.getY() - p35PullStartY;
                        if (dy > dp(24)) p35PullHint.setText(dy > dp(70) ? "松手刷新 ↻" : "下拉刷新 ↻");
                    }
                    break;
                case android.view.MotionEvent.ACTION_UP: {
                    float dy = ev.getY() - p35PullStartY;
                    if (p35PullArmed && p35Scroll.getScrollY() == 0 && dy > dp(70)) {
                        long now = System.currentTimeMillis();
                        if (now - lastP35PullMs > 1200L) { lastP35PullMs = now; p35PullRefresh(); }
                    }
                    p35PullArmed = false;
                    p35PullHint.setText("↓ 下拉刷新状态");
                    break;
                }
                case android.view.MotionEvent.ACTION_CANCEL:
                    p35PullArmed = false;
                    p35PullHint.setText("↓ 下拉刷新状态");
                    break;
                default: break;
            }
            return false;
        });
        p35UpdateUi();
        return p35Scroll;
    }

    private TextView p35StatusRow(LinearLayout parent, String label, boolean last) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(15), 0, dp(15));
        TextView l = text(label, 16, C_TEXT, Typeface.NORMAL);
        row.addView(l, lp(0, WRAP, 1f));
        TextView value = text("未连接", 15, C_MUTED, Typeface.BOLD);
        row.addView(value, new LinearLayout.LayoutParams(WRAP, WRAP));
        parent.addView(row, new LinearLayout.LayoutParams(MATCH, WRAP));
        if (!last) {
            View div = new View(this);
            div.setBackgroundColor(C_CARD_STROKE);
            parent.addView(div, new LinearLayout.LayoutParams(MATCH, dp(1)));
        }
        return value;
    }

    private View buildP35SettingsScreen() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(C_BG);
        root.setPadding(dp(22), dp(16), dp(22), dp(40));

        TextView back = text("‹ 返回", 14, C_ACCENT, Typeface.NORMAL);
        back.setPadding(0, dp(6), dp(12), dp(6));
        back.setOnClickListener(v -> showHomeScreen());
        root.addView(back, new LinearLayout.LayoutParams(WRAP, WRAP));
        TextView title = text("设置", 28, C_TEXT, Typeface.BOLD);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        tlp.topMargin = dp(10);
        root.addView(title, tlp);

        TextView sec1 = text("账号与连接", 12, C_MUTED, Typeface.BOLD);
        LinearLayout.LayoutParams s1lp = new LinearLayout.LayoutParams(MATCH, WRAP);
        s1lp.topMargin = dp(22);
        root.addView(sec1, s1lp);
        p35SettingRow(root, "Token 分配", "查看与轮换", () -> showScreen(SCR_KEYS));
        p35SettingRow(root, "版本号", versionLabel(), null);
        p35OtaStatus = p35SettingRow(root, "检查更新", "点此检查", () -> p35OtaCheck(true));
        p35HostIdText = p35SettingRow(root, "云主机号", hostId == null || hostId.isEmpty() ? "未连接" : hostId, null);
        p35OpenModeText = p35SettingRow(root, "打开网页方式", p35OpenModeLabel(), () -> p35ChooseOpenMode());

        TextView logLabel = text("调试日志上传网址", 13, C_TEXT, Typeface.BOLD);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(MATCH, WRAP);
        llp.topMargin = dp(22);
        root.addView(logLabel, llp);
        p35LogUrlEdit = new EditText(this);
        p35LogUrlEdit.setHint(DEFAULT_LOG_URL);
        p35LogUrlEdit.setHintTextColor(C_DIM);
        p35LogUrlEdit.setTextColor(C_TEXT);
        p35LogUrlEdit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        p35LogUrlEdit.setSingleLine(true);
        p35LogUrlEdit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        p35LogUrlEdit.setBackground(round(C_CARD, C_CARD_STROKE, 10f));
        p35LogUrlEdit.setPadding(dp(10), dp(9), dp(10), dp(9));
        try { p35LogUrlEdit.setText(prefs().getString(KEY_LOG_URL, DEFAULT_LOG_URL)); } catch (Throwable ignored) {}
        LinearLayout.LayoutParams lelp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lelp.topMargin = dp(6);
        root.addView(p35LogUrlEdit, lelp);
        TextView saveBtn = text("保存日志网址", 13, C_ACCENT, Typeface.BOLD);
        saveBtn.setPadding(0, dp(8), 0, dp(8));
        saveBtn.setClickable(true);
        saveBtn.setOnClickListener(v -> {
            String v2 = p35LogUrlEdit.getText().toString().trim();
            if (v2.isEmpty()) v2 = DEFAULT_LOG_URL;
            prefs().edit().putString(KEY_LOG_URL, v2).apply();
            if (logBox != null) logBox.setText(v2);
            log("[settings] 调试日志上传网址已保存");
            Toast.makeText(MainActivity.this, "已保存日志网址", Toast.LENGTH_SHORT).show();
        });
        root.addView(saveBtn, new LinearLayout.LayoutParams(WRAP, WRAP));

        TextView sec2 = text("登出", 12, C_MUTED, Typeface.BOLD);
        LinearLayout.LayoutParams s2lp = new LinearLayout.LayoutParams(MATCH, WRAP);
        s2lp.topMargin = dp(28);
        root.addView(sec2, s2lp);
        TextView logout1 = text("登出 ClawsGO", 16, C_RED, Typeface.BOLD);
        logout1.setPadding(0, dp(14), 0, dp(14));
        logout1.setClickable(true);
        logout1.setOnClickListener(v -> p35ConfirmLogout(true));
        root.addView(logout1, new LinearLayout.LayoutParams(MATCH, WRAP));
        View d1 = new View(this); d1.setBackgroundColor(C_CARD_STROKE);
        root.addView(d1, new LinearLayout.LayoutParams(MATCH, dp(1)));
        TextView logout2 = text("登出 DeepSeek", 16, C_RED, Typeface.BOLD);
        logout2.setPadding(0, dp(14), 0, dp(14));
        logout2.setClickable(true);
        logout2.setOnClickListener(v -> p35ConfirmLogout(false));
        root.addView(logout2, new LinearLayout.LayoutParams(MATCH, WRAP));

        return wrapScroll(root);
    }

    private TextView p35SettingRow(LinearLayout parent, String label, String value, Runnable onClick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(15), 0, dp(15));
        TextView l = text(label, 16, C_TEXT, Typeface.NORMAL);
        row.addView(l, lp(0, WRAP, 1f));
        TextView v = text(value, 14, C_MUTED, Typeface.NORMAL);
        row.addView(v, new LinearLayout.LayoutParams(WRAP, WRAP));
        if (onClick != null) {
            row.setClickable(true);
            row.setOnClickListener(click -> onClick.run());
        }
        parent.addView(row, new LinearLayout.LayoutParams(MATCH, WRAP));
        View div = new View(this);
        div.setBackgroundColor(C_CARD_STROKE);
        parent.addView(div, new LinearLayout.LayoutParams(MATCH, dp(1)));
        return v;
    }

    private String p35OpenModeLabel() {
        String m = "chrome";
        try { m = prefs().getString(KEY_OPEN_MODE, "chrome"); } catch (Throwable ignored) {}
        if ("builtin".equals(m)) return "内置";
        if ("system".equals(m)) return "系统自带";
        return "Chrome";
    }

    private void p35ChooseOpenMode() {
        final String[] keys = {"builtin", "chrome", "system"};
        final String[] labels = {"内置", "Chrome", "系统自带"};
        String cur = "chrome";
        try { cur = prefs().getString(KEY_OPEN_MODE, "chrome"); } catch (Throwable ignored) {}
        int checked = 1;
        for (int i = 0; i < keys.length; i++) if (keys[i].equals(cur)) checked = i;
        new AlertDialog.Builder(this)
                .setTitle("打开网页方式")
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    prefs().edit().putString(KEY_OPEN_MODE, keys[which]).apply();
                    if (p35OpenModeText != null) p35OpenModeText.setText(labels[which]);
                    d.dismiss();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void p35ConfirmLogout(final boolean clawsgo) {
        String provider = clawsgo ? "ClawsGO" : "DeepSeek";
        new AlertDialog.Builder(this)
                .setTitle("登出 " + provider)
                .setMessage("确认登出 " + provider + "？")
                .setPositiveButton("登出", (d, w) -> {
                    if (clawsgo) {
                        prefs().edit().remove(KEY_TOKEN).apply();
                        activeToken = "";
                        if (tokenBox != null) tokenBox.setText("");
                    } else {
                        prefs().edit().remove(KEY_PLATFORM_TOKEN).apply();
                        if (platformTokenBox != null) platformTokenBox.setText("");
                        lastPlatformErr = "";
                        p35DeepseekPromptBusy = false;
                    }
                    log("[settings] 已登出 " + provider);
                    Toast.makeText(MainActivity.this, "已登出 " + provider, Toast.LENGTH_SHORT).show();
                    p35UpdateUi();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void p35SetLocalMode(boolean local) {
        if (local == p35LocalMode) return;
        boolean inProgress = connecting || selfHealing || localConnecting;
        if (!inProgress) {
            p35ApplyLocalMode(local);
            return;
        }
        if (p35ModeSwitchDialog != null && p35ModeSwitchDialog.isShowing()) return;
        final String current = localConnecting ? "家中DSH" : "云DSH";
        log("[p35] 切换连接方式前确认：当前正在连接 " + current + " → 目标 " + (local ? "本地DSH" : "云DSH"));
        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("是否打断当前连接？")
                .setMessage("当前正在连接" + current + "。切换到" + (local ? "本地DSH" : "云DSH") + "会停止当前连接。")
                .setPositiveButton("是", (d, w) -> {
                    p35ModeSwitchDialog = null;
                    p35CancelActiveConnection("切换连接方式→" + (local ? "本地DSH" : "云DSH"));
                    p35ApplyLocalMode(local);
                    Toast.makeText(MainActivity.this, "已打断当前连接", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("否", null)
                .setOnDismissListener(d -> p35ModeSwitchDialog = null)
                .create();
        p35ModeSwitchDialog = dlg;
        dlg.show();
    }

    /** 真正落盘/刷新模式：仅在无进行中的连接、或用户已确认打断并完成取消后调用。 */
    private void p35ApplyLocalMode(boolean local) {
        if (local == p35LocalMode) return;
        p35LocalMode = local;
        prefs().edit().putBoolean(KEY_LOCAL_MODE, local).apply();
        log("[p35] 连接方式选择=" + (local ? "本地DSH" : "云DSH"));
        p35UpdateUi();
    }

    /**
     * 用户确认「是否打断当前连接？」= 是：立刻让进行中的那一路失效并停转圈。
     * - 本地连接：localConnectGen++，后台线程回来也忽略；cloud 的 urlReady（如果之前已连好）保留。
     * - 云连接/自愈：connSeq/pollGen/tokenAgentGen++，关 WS、清步骤与 urlReady，旧回调全部被 seq 检查拦掉。
     */
    private void p35CancelActiveConnection(String reason) {
        boolean did = false;
        if (localConnecting) {
            localConnectGen++;
            localConnecting = false;
            localReady = false;
            did = true;
            log("[timing] CANCEL local connect (" + reason + ")");
        }
        if (connecting || selfHealing) {
            did = true;
            connSeq++;
            pollGen++;
            tokenAgentGen++;
            connecting = false;
            selfHealing = false;
            polling = false;
            refreshing = false;
            awaitingAgentSecret = false;
            awaitingUpReady = false;
            upReady = false;
            upSent = false;
            upRetried = false;
            opened = false;
            wsConnected = false;
            pollCount = 0;
            localReady = false; // 云主机连接已打断，家中DSH也必须重新先连云主机
            selfHealAttempts = 0;
            hostHealEligible = false;
            WebSocket old = ws;
            ws = null;
            if (old != null) { try { old.close(1000, "switch-cancel"); } catch (Throwable ignored) {} }
            urlReady = false;
            url = null;
            hostId = null;
            ticket = null;
            directUrl = null;
            direct = false;
            for (int i = 0; i < ST_COUNT; i++) setStep(i, ST_PENDING, "");
            setDisplayedUrl(null);
            log("[timing] CANCEL cloud connect (" + reason + ") seq=" + connSeq);
        }
        if (!did) return;
        updateGoButton();
        p35UpdateUi();
    }

    private void p35RequestConnect(String source) {
        if (connecting || selfHealing || localConnecting) return;
        if (p35LocalMode) {
            // 家中DSH 走云主机 3500 中转：必须先有云主机连接；不能拿本地缓存 secret 跳过云主机。
            if (stepState[0] != ST_DONE) {
                log("[p35] " + source + "：家中DSH 需先连接云主机（3500 中转），先启动云主机连接");
                Toast.makeText(this, "家中DSH要先连接云主机，正在连接…", Toast.LENGTH_SHORT).show();
                if (urlReady) urlReady = false;
                beginConnect();
                return;
            }
            log("[p35] " + source + "：开始连接 本地DSH");
            p35LocalConnect(false);
            return;
        }
        log("[p35] " + source + "：开始连接");
        if (urlReady) urlReady = false;
        beginConnect();
    }

    private void p35OnLaunchAutoConnect() {
        log("[p35] 启动自动尝试连接");
        p35RequestConnect("启动自动连接");
    }

    private void p35PullRefresh() {
        if (connecting || selfHealing || localConnecting) return;
        log("[p35] 下拉刷新");
        p35RequestConnect("下拉刷新");
    }

    private void p35OnOpenWebClick() {
        if (connecting || selfHealing || localConnecting) { Toast.makeText(this, "还在连接中…", Toast.LENGTH_SHORT).show(); return; }
        if (p35LocalMode) {
            if (!localReady) { Toast.makeText(this, "还没有连接本地 DSH，请先点连接", Toast.LENGTH_SHORT).show(); return; }
            // 每次打开都重新取新码；本次打开后直接 ACTION_VIEW（不提前访问 3500，避免把网关切到 DSH-direct 后 code 失效）。
            p35OpenTimingStart("点打开网页（本地DSH 重新取码）");
            p35LocalConnect(true);
            return;
        }
        if (!urlReady) { Toast.makeText(this, "还没有连接 DSH，请先点连接", Toast.LENGTH_SHORT).show(); return; }
        openWeb();
    }

    /**
     * v0.3.2 本地 DSH（家中 PC 经云 3500 中转）：与云 3300 相同滚动码门禁，
     * 但不需要云主机/DSH token，也不用 DSH 的 token= 链接。3500 前门验 code 后 302 + cookie，
     * next=/ 直接给 DSH HTML。先用 token_agent（3400，同一 secret）取 client=phone code，再打开；
     * 若 3500 已是 DSH-direct（/ 无码→401 Connect to this Host，网关在成功认证后切模式），直接开 /。
     * 注意不要用 /__pc/health 预检：拿 cookie 去 health 成功本身会让网关切 direct，原 code 再 /__door/enter 会404。
     */
    private void p35LocalConnect(final boolean openAfter) {
        if (localConnecting || connecting || selfHealing) return;
        if (stepState[0] != ST_DONE) {
            log("[local] 拒绝：云主机尚未连接（家中DSH 经云主机 3500 中转，必须先连云主机）");
            Toast.makeText(this, "家中DSH要先连接云主机", Toast.LENGTH_SHORT).show();
            return;
        }
        String sec = tokenAgentSecret == null ? "" : tokenAgentSecret.trim();
        if (sec.isEmpty()) {
            try { sec = prefs().getString(KEY_AGENT_SECRET, ""); } catch (Throwable ignored) {}
            sec = sec == null ? "" : sec.trim();
        }
        if (sec.isEmpty()) {
            log("[local] 尚无 token-agent secret；请先切云DSH连接一次（成功后自动保存供本地DSH取码）");
            Toast.makeText(this, "本地 DSH 需要先连接一次云DSH以获取取码密钥", Toast.LENGTH_LONG).show();
            return;
        }
        final String fallbackSecret = sec;
        final boolean refreshAtStart = ws != null && wsConnected;
        if (refreshAtStart) p35RequestFreshAgentSecret("本地DSH连接前刷新");
        final int myGen = ++localConnectGen;
        p35TimingStart("localDSH connect openAfter=" + openAfter);
        localConnecting = true;
        localReady = false;
        p35UpdateUi();
        new Thread(() -> {
            String enter = null;
            String err = null;
            boolean ok = false;
            try {
                String secret = fallbackSecret;
                if (refreshAtStart) {
                    String fresh = p35AwaitFreshAgentSecret(myGen, 5000L);
                    if (myGen != localConnectGen) return;
                    if (fresh != null && !fresh.isEmpty()) {
                        secret = fresh;
                        log("[local] 已从云终端重读 token_agent.secret（长度 " + secret.length() + "）");
                    } else {
                        log("[local] 重读 token_agent.secret 超时，先用缓存值试");
                    }
                }
                if (myGen != localConnectGen) return;
                long pt0 = SystemClock.elapsedRealtime();
                int front = probeFrontMode(LOCAL_DSH_ORIGIN + "/");
                p35Timing("local probeFrontMode mode=" + front + " took=" + (SystemClock.elapsedRealtime() - pt0) + "ms");
                if (myGen != localConnectGen) return;
                if (front == P35_FRONT_DIRECT_DSH) {
                    // 网关已直连 DSH：Chrome 上次登录的 dsh cookie 可直开 /；没有 token 可用，不能再走 door。
                    enter = LOCAL_DSH_ORIGIN + "/";
                    ok = true;
                    log("[local] 3500 当前 DSH-direct（/→401 Connect to this Host），直接打开 /（用 Chrome 已有 cookie）");
                } else if (front == P35_FRONT_DOOR) {
                    if (myGen != localConnectGen) return;
                    JSONObject r = null;
                    for (int attempt = 0; attempt < 3; attempt++) {
                        if (myGen != localConnectGen) return;
                        try {
                            long codeT0 = SystemClock.elapsedRealtime();
                            JSONObject rr = DshTokenAgent.doorCode(LOCAL_AGENT_BASE, secret);
                            p35Timing("local DshTokenAgent.doorCode done counter=" + rr.optInt("counter", -1) + " attempt=" + (attempt + 1) + " took=" + (SystemClock.elapsedRealtime() - codeT0) + "ms");
                            r = rr;
                            break;
                        } catch (Throwable te) {
                            if (attempt < 2 && looksLikeTokenAgentAuthError(te)) {
                                log("[local] 取码 401/未授权 → 重读云终端 /tmp/token_agent.secret 后重试（第" + (attempt + 1) + "次）: " + te.getMessage());
                                if (!p35RequestFreshAgentSecret("本地DSH取码401重试")) throw te;
                                String ns = p35AwaitFreshAgentSecret(myGen, 5000L);
                                if (myGen != localConnectGen) return;
                                if (ns == null || ns.isEmpty()) throw te;
                                secret = ns;
                                continue;
                            }
                            throw te;
                        }
                    }
                    if (r == null) throw new Exception("door code 重试后仍失败");
                    if (myGen != localConnectGen) return;
                    String code = r.optString("code", "");
                    if (code.isEmpty()) throw new Exception("door code 为空");
                    long cb = System.currentTimeMillis();
                    enter = LOCAL_DSH_ORIGIN + "/__door/enter?client=phone&code=" + Uri.encode(code) + "&next=%2F&_cb=" + cb;
                    ok = true;
                    log("[local] 3500 door 模式，取码 counter=" + r.optInt("counter", -1) + "，准备开门");
                } else {
                    err = "3500 入口不可达或正在重启";
                }
            } catch (Throwable t) {
                err = String.valueOf(t.getMessage());
            }
            final String fEnter = enter;
            final String fErr = err;
            final boolean fOk = ok;
            if (myGen != localConnectGen) return;
            ui.post(() -> {
                if (myGen != localConnectGen) return; // 已被「打断当前连接」取消
                localConnecting = false;
                if (fOk) {
                    localReady = true;
                    log("[local] 本地 DSH 准备就绪" + (openAfter ? " → 按设置方式打开" : ""));
                    p35Timing("local DSH ready (localReady=true)" + (openAfter ? " → open" : ""));
                    p35UpdateUi();
                    if (openAfter && fEnter != null) p35OpenUrl(fEnter, "本地DSH");
                } else {
                    localReady = false;
                    log("[local] 本地 DSH 连接失败: " + fErr);
                    Toast.makeText(MainActivity.this, "本地 DSH 连接失败: " + fErr, Toast.LENGTH_LONG).show();
                    p35UpdateUi();
                }
            });
        }, "claws-local-dsh").start();
    }

    private void p35UpdateUi() {
        if (p35HostState == null) return;
        // 权威状态：只要已经拿到 DSH URL，连接流程即完成。避免任何遗留的 connecting 标志让按钮继续转圈。
        if (urlReady) { connecting = false; selfHealing = false; }
        boolean cloudBusy = connecting || selfHealing;
        boolean busy = cloudBusy || localConnecting;
        String host;
        int hostColor;
        if (stepState[0] == ST_DONE) { host = "已连接"; hostColor = C_GREEN; }
        else if (stepState[0] == ST_FAILED) { host = "连接失败"; hostColor = C_RED; }
        else if (cloudBusy) { host = "连接中…"; hostColor = C_ACCENT; }
        else { host = "未连接"; hostColor = C_MUTED; }
        String dsh;
        int dshColor;
        if (urlReady) { dsh = "已连接"; dshColor = C_GREEN; }
        else if (stepState[2] == ST_FAILED) { dsh = "连接失败"; dshColor = C_RED; }
        else if (cloudBusy) { dsh = "连接中…"; dshColor = C_ACCENT; }
        else if (stepState[2] == ST_RUNNING || stepState[1] == ST_DONE) { dsh = "启动中…"; dshColor = C_ACCENT; }
        else { dsh = "未连接"; dshColor = C_MUTED; }
        boolean canOpen = p35LocalMode ? (localReady && !localConnecting) : (urlReady && wsConnected && !refreshing);
        String home = localConnecting ? "连接中…" : (localReady ? "已连接" : "未连接");
        int homeColor = localConnecting ? C_ACCENT : (localReady ? C_GREEN : C_MUTED);
        // 500ms ticker 只做权威状态对账；签名没变就不碰 View，避免无意义 invalidate（也保证 uiautomator 能 idle）。
        String sig = host + "|" + dsh + "|" + busy + "|" + canOpen + "|" + home + "|" + p35LocalMode + "|" + hostId + "|" + p35OpenModeLabel();
        if (sig.equals(p35LastUiSig)) return;
        p35LastUiSig = sig;
        log("[ui] host=" + host + " dsh=" + dsh + " home=" + home + " busy=" + busy + " canOpen=" + canOpen + " mode=" + (p35LocalMode ? "本地DSH" : "云DSH"));
        p35HostState.setText(host); p35HostState.setTextColor(hostColor);
        p35DshState.setText(dsh); p35DshState.setTextColor(dshColor);
        p35HomeState.setText(home); p35HomeState.setTextColor(homeColor);
        boolean showSpin = busy;
        p35Spinner.setVisibility(showSpin ? View.VISIBLE : View.GONE);
        p35ConnectLabel.setText(showSpin ? "连接中…" : "连接");
        p35ConnectBtn.setEnabled(!showSpin);
        p35ConnectBtn.setAlpha(showSpin ? 0.62f : 1f);
        p35OpenText.setEnabled(canOpen);
        p35OpenText.setAlpha(canOpen ? 1f : 0.42f);
        p35ModeCloud.setTextColor(p35LocalMode ? C_MUTED : Color.WHITE);
        p35ModeLocal.setTextColor(p35LocalMode ? Color.WHITE : C_MUTED);
        p35ModeCloud.setTypeface(Typeface.DEFAULT, p35LocalMode ? Typeface.NORMAL : Typeface.BOLD);
        p35ModeLocal.setTypeface(Typeface.DEFAULT, p35LocalMode ? Typeface.BOLD : Typeface.NORMAL);
        p35ModeCloud.setBackground(round(p35LocalMode ? Color.TRANSPARENT : C_PRIMARY, Color.TRANSPARENT, 10f));
        p35ModeLocal.setBackground(round(p35LocalMode ? C_PRIMARY : Color.TRANSPARENT, Color.TRANSPARENT, 10f));
        if (p35HostIdText != null) p35HostIdText.setText(hostId == null || hostId.isEmpty() ? "未连接" : hostId);
        if (p35OpenModeText != null) p35OpenModeText.setText(p35OpenModeLabel());
    }

    /** v0.4.4 计时日志：连接从 beginConnect 算起，用 elapsedRealtime 避免墙钟调整。日志同时进 UI/上传。 */
    private void p35TimingStart(String what) {
        long now = SystemClock.elapsedRealtime();
        p35ConnectT0 = now;
        p35ConnectLastT = now;
        log("[timing] START " + what);
    }

    private void p35Timing(String what) {
        long now = SystemClock.elapsedRealtime();
        long total = p35ConnectT0 <= 0 ? 0 : now - p35ConnectT0;
        long delta = p35ConnectLastT <= 0 ? total : now - p35ConnectLastT;
        p35ConnectLastT = now;
        log("[timing] +" + total + "ms (dt=+" + delta + "ms) " + what);
    }

    /** 打开网页计时：从点「打开网页」起，分开于连接计时。 */
    private void p35OpenTimingStart(String what) {
        long now = SystemClock.elapsedRealtime();
        p35OpenT0 = now;
        p35OpenLastT = now;
        log("[timing-open] START " + what);
    }

    private void p35OpenTiming(String what) {
        long now = SystemClock.elapsedRealtime();
        long total = p35OpenT0 <= 0 ? 0 : now - p35OpenT0;
        long delta = p35OpenLastT <= 0 ? total : now - p35OpenLastT;
        p35OpenLastT = now;
        log("[timing-open] +" + total + "ms (dt=+" + delta + "ms) " + what);
    }

    /** 主界面：顶部 Token 输入框 + 中间三步卡片 + 运行日志（可折叠）+ 底部共用按钮（悬浮在 appRoot）。 */
    private View buildMainScreen() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(C_BG);
        int padH = dp(20);
        root.setPadding(padH, dp(16), padH, dp(100));

        TextView brand = text("CloudDSH", 28, C_TEXT, Typeface.BOLD);
        brand.setLetterSpacing(0.01f);
        root.addView(brand);
        TextView sub = text("云端 DSH · 三步连接", 13, C_MUTED, Typeface.NORMAL);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(MATCH, WRAP);
        slp.topMargin = dp(2);
        root.addView(sub, slp);
        LinearLayout.LayoutParams mblp = new LinearLayout.LayoutParams(WRAP, WRAP);
        mblp.topMargin = dp(8);
        root.addView(backLink(), mblp);

        // ── 顶部：虚拟机 Token（就是原来的 clawsgo_token）──
        LinearLayout tokenCard = new LinearLayout(this);
        tokenCard.setOrientation(LinearLayout.VERTICAL);
        tokenCard.setBackground(round(C_CARD, C_CARD_STROKE, 18f));
        tokenCard.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(MATCH, WRAP);
        clp.topMargin = dp(20);
        root.addView(tokenCard, clp);

        TextView label = text("虚拟机 Token", 12, C_MUTED, Typeface.BOLD);
        label.setLetterSpacing(0.08f);
        tokenCard.addView(label);

        LinearLayout field = new LinearLayout(this);
        field.setOrientation(LinearLayout.VERTICAL);
        field.setBackground(round(C_FIELD, 0xFFE2E8F0, 12f));
        field.setPadding(dp(12), 0, dp(12), 0);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(MATCH, WRAP);
        flp.topMargin = dp(8);
        tokenCard.addView(field, flp);

        tokenBox = new EditText(this);
        tokenBox.setHint("输入 clawsgo_token（留空可网页登录）");
        tokenBox.setHintTextColor(C_DIM);
        tokenBox.setTextColor(C_TEXT);
        tokenBox.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        tokenBox.setSingleLine(true);
        tokenBox.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        tokenBox.setImeOptions(EditorInfo.IME_ACTION_DONE);
        tokenBox.setBackgroundColor(Color.TRANSPARENT);
        tokenBox.setPadding(0, dp(10), 0, dp(10));
        try { tokenBox.setText(prefs().getString(KEY_TOKEN, "")); } catch (Throwable ignored) {}
        field.addView(tokenBox, new LinearLayout.LayoutParams(MATCH, WRAP));

        // ── 日志上报地址（POST 纯文本到局域网小站；可改，留空回落内置默认）──
        LinearLayout upCard = new LinearLayout(this);
        upCard.setOrientation(LinearLayout.VERTICAL);
        upCard.setBackground(round(C_CARD, C_CARD_STROKE, 18f));
        upCard.setPadding(dp(16), dp(12), dp(16), dp(12));
        LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(MATCH, WRAP);
        ulp.topMargin = dp(12);
        root.addView(upCard, ulp);
        TextView upLabel = text("日志上报地址（POST 纯文本，可改）", 12, C_MUTED, Typeface.BOLD);
        upCard.addView(upLabel);
        logBox = new EditText(this);
        logBox.setHint(DEFAULT_LOG_URL);
        logBox.setHintTextColor(C_DIM);
        logBox.setTextColor(C_TEXT);
        logBox.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        logBox.setSingleLine(true);
        logBox.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        logBox.setImeOptions(EditorInfo.IME_ACTION_DONE);
        logBox.setBackgroundColor(Color.TRANSPARENT);
        logBox.setPadding(0, dp(6), 0, dp(6));
        try { logBox.setText(prefs().getString(KEY_LOG_URL, DEFAULT_LOG_URL)); } catch (Throwable ignored) {}
        upCard.addView(logBox, new LinearLayout.LayoutParams(MATCH, WRAP));

        // ── 中间：三步状态 ──
        LinearLayout prog = new LinearLayout(this);
        prog.setOrientation(LinearLayout.VERTICAL);
        prog.setBackground(round(C_CARD, C_CARD_STROKE, 20f));
        prog.setPadding(dp(18), dp(16), dp(18), dp(16));
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(MATCH, WRAP);
        plp.topMargin = dp(18);
        root.addView(prog, plp);

        TextView sec = text("连接进度", 12, C_MUTED, Typeface.BOLD);
        sec.setLetterSpacing(0.1f);
        prog.addView(sec);

        for (int i = 0; i < ST_COUNT; i++) {
            if (i > 0) {
                View div = new View(this);
                div.setBackgroundColor(C_CARD_STROKE);
                LinearLayout.LayoutParams dl = new LinearLayout.LayoutParams(MATCH, dp(1));
                dl.leftMargin = dp(44);
                dl.topMargin = dp(14);
                dl.bottomMargin = dp(2);
                prog.addView(div, dl);
            }
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(MATCH, WRAP);
            rlp.topMargin = dp(i == 0 ? 16 : 12);
            prog.addView(row, rlp);

            TextView badge = new TextView(this);
            badge.setGravity(Gravity.CENTER);
            badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            badge.setTypeface(Typeface.DEFAULT_BOLD);
            badge.setText(String.valueOf(i + 1));
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(dp(32), dp(32));
            row.addView(badge, blp);
            stepBadge[i] = badge;

            LinearLayout mid = new LinearLayout(this);
            mid.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(0, WRAP, 1f);
            mlp.leftMargin = dp(12);
            row.addView(mid, mlp);

            TextView title = text(STEP_TITLES[i], 16, C_TEXT, Typeface.BOLD);
            mid.addView(title, new LinearLayout.LayoutParams(MATCH, WRAP));
            stepTitle[i] = title;

            TextView detail = text("", 12, C_MUTED, Typeface.NORMAL);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(MATCH, WRAP);
            dlp.topMargin = dp(2);
            mid.addView(detail, dlp);
            detail.setVisibility(View.GONE);
            stepDetail[i] = detail;

            TextView status = new TextView(this);
            status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            status.setTypeface(Typeface.DEFAULT_BOLD);
            status.setGravity(Gravity.CENTER);
            status.setPadding(dp(10), dp(4), dp(10), dp(4));
            LinearLayout.LayoutParams slp2 = new LinearLayout.LayoutParams(WRAP, WRAP);
            slp2.leftMargin = dp(8);
            row.addView(status, slp2);
            stepStatus[i] = status;
        }

        // ── 将要打开的 URL（随解析/刷新更新；可长按选择复制，或点「复制地址」）──
        LinearLayout urlCard = new LinearLayout(this);
        urlCard.setOrientation(LinearLayout.VERTICAL);
        urlCard.setBackground(round(C_CARD, C_CARD_STROKE, 16f));
        urlCard.setPadding(dp(14), dp(10), dp(14), dp(10));
        LinearLayout.LayoutParams urlLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        urlLp.topMargin = dp(14);
        root.addView(urlCard, urlLp);
        LinearLayout urlHead = new LinearLayout(this);
        urlHead.setOrientation(LinearLayout.HORIZONTAL);
        urlHead.setGravity(Gravity.CENTER_VERTICAL);
        urlCard.addView(urlHead, new LinearLayout.LayoutParams(MATCH, WRAP));
        TextView urlTitle = text("将要打开的 URL", 12, C_MUTED, Typeface.BOLD);
        urlHead.addView(urlTitle, lp(0, WRAP, 1f));
        TextView copyBtn = text("复制地址", 12, C_ACCENT, Typeface.BOLD);
        copyBtn.setPadding(dp(10), dp(4), dp(2), dp(4));
        copyBtn.setOnClickListener(v -> copyDisplayedUrl());
        urlHead.addView(copyBtn, new LinearLayout.LayoutParams(WRAP, WRAP));
        urlView = text("（尚未获取：连接后在此显示要打开的 URL）", 12, C_TEXT, Typeface.NORMAL);
        urlView.setTypeface(Typeface.MONOSPACE);
        urlView.setTextIsSelectable(true);
        urlView.setPadding(0, dp(6), 0, 0);
        urlCard.addView(urlView, new LinearLayout.LayoutParams(MATCH, WRAP));

        // ── v0.89：ClawsGO 手机号+短信验证码登录（内嵌网页登录页）+ DeepSeek platform token ──
        LinearLayout acctCard = new LinearLayout(this);
        acctCard.setOrientation(LinearLayout.VERTICAL);
        acctCard.setBackground(round(C_CARD, C_CARD_STROKE, 18f));
        acctCard.setPadding(dp(16), dp(12), dp(16), dp(12));
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(MATCH, WRAP);
        alp.topMargin = dp(14);
        root.addView(acctCard, alp);
        acctCard.addView(text("ClawsGO 登录（手机号 + 短信验证码） / Platform Token", 12, C_MUTED, Typeface.BOLD));

        TextView smsHint = text("打开 ClawsGO 登录页：输手机号 → 发送验证码 → 输验证码登录。成功后 App 自动读取 clawsgo_token 并回填。", 11, C_MUTED, Typeface.NORMAL);
        LinearLayout.LayoutParams smslp = new LinearLayout.LayoutParams(MATCH, WRAP);
        smslp.topMargin = dp(6);
        acctCard.addView(smsHint, smslp);

        TextView loginBtn = text("打开 ClawsGO 登录（手机号 → 验证码）", 14, C_TEXT, Typeface.BOLD);
        loginBtn.setGravity(Gravity.CENTER);
        loginBtn.setPadding(dp(12), dp(10), dp(12), dp(10));
        loginBtn.setBackground(round(C_PRIMARY, C_PRIMARY, 12f));
        loginBtn.setOnClickListener(v -> openGeckoLogin());
        LinearLayout.LayoutParams lbtnp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lbtnp.topMargin = dp(8);
        acctCard.addView(loginBtn, lbtnp);

        // v0.90：最新 GeckoView 内嵌页入口（先做登录页渲染验证）。
        TextView geckoBtn = text("用 GeckoView 打开登录页（测试）", 14, C_TEXT, Typeface.BOLD);
        geckoBtn.setGravity(Gravity.CENTER);
        geckoBtn.setPadding(dp(12), dp(10), dp(12), dp(10));
        geckoBtn.setBackground(round(0xFFE2E8F0, 0xFFE2E8F0, 12f));
        geckoBtn.setOnClickListener(v -> openGeckoLogin());
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(MATCH, WRAP);
        glp.topMargin = dp(8);
        acctCard.addView(geckoBtn, glp);

        TextView ptLabel = text("Platform Token（platform.deepseek.com 的 localStorage.userToken 值；只存本机）", 11, C_MUTED, Typeface.NORMAL);
        LinearLayout.LayoutParams ptlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        ptlp.topMargin = dp(12);
        acctCard.addView(ptLabel, ptlp);
        platformTokenBox = new EditText(this);
        platformTokenBox.setHint("粘贴 platform.deepseek.com 的 userToken");
        platformTokenBox.setHintTextColor(C_DIM);
        platformTokenBox.setTextColor(C_TEXT);
        platformTokenBox.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        platformTokenBox.setSingleLine(true);
        platformTokenBox.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        platformTokenBox.setBackgroundColor(Color.TRANSPARENT);
        platformTokenBox.setPadding(0, dp(8), 0, dp(8));
        try { platformTokenBox.setText(normalizePlatformToken(prefs().getString(KEY_PLATFORM_TOKEN, ""))); } catch (Throwable ignored) {}
        acctCard.addView(platformTokenBox, new LinearLayout.LayoutParams(MATCH, WRAP));
        // v0.93：登录入口已迁到「ClawsGO 登录」「DeepSeek 登录」两个子页，连接页不再堆账号信息。
        acctCard.setVisibility(View.GONE);

        // ── 运行日志（默认折叠；失败时自动展开）──
        LinearLayout logHead = new LinearLayout(this);
        logHead.setOrientation(LinearLayout.HORIZONTAL);
        logHead.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lhlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lhlp.topMargin = dp(20);
        root.addView(logHead, lhlp);

        TextView logTitle = text("运行日志", 12, C_MUTED, Typeface.BOLD);
        logTitle.setLetterSpacing(0.08f);
        logHead.addView(logTitle, lp(0, WRAP, 1f));
        logToggle = text("展开 ▾", 12, C_ACCENT, Typeface.NORMAL);
        logToggle.setPadding(dp(8), dp(4), 0, dp(4));
        logHead.addView(logToggle, new LinearLayout.LayoutParams(WRAP, WRAP));
        logToggle.setOnClickListener(v -> {
            logExpanded = !logExpanded;
            applyLogVisibility();
        });

        logScroll = new ScrollView(this);
        logScroll.setBackground(round(C_FIELD, C_CARD_STROKE, 14f));
        logScroll.setVisibility(View.GONE);
        LinearLayout.LayoutParams lslp = new LinearLayout.LayoutParams(MATCH, dp(150));
        lslp.topMargin = dp(8);
        root.addView(logScroll, lslp);

        out = new TextView(this);
        out.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        out.setTextColor(0xFF475569);
        out.setTypeface(Typeface.MONOSPACE);
        out.setPadding(dp(12), dp(10), dp(12), dp(10));
        out.setTextIsSelectable(true);
        out.setLineSpacing(0f, 1.15f);
        logScroll.addView(out, new ScrollView.LayoutParams(MATCH, WRAP));

        // 占位把内容顶到上方，底部按钮悬浮在 appRoot 上
        View spacer = new View(this);
        root.addView(spacer, new LinearLayout.LayoutParams(MATCH, 0, 1f));
        // v0.89：新增登录/platform token/URL 卡片后内容变长，整页可滚动（底部按钮仍悬浮）。
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(C_BG);
        sv.setFillViewport(true);
        sv.addView(root, new ScrollView.LayoutParams(MATCH, WRAP));
        return sv;
    }

    // ══════════════════════════════════════════════════════════════════
    // v0.93：主页面（4 个入口）+ ClawsGO 登录页 + DeepSeek 登录页
    // ══════════════════════════════════════════════════════════════════

    private View navCard(String title, String desc, Runnable onClick) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(round(C_CARD, C_CARD_STROKE, 18f));
        c.setPadding(dp(18), dp(16), dp(18), dp(16));
        c.setClickable(true);
        c.setOnClickListener(v -> onClick.run());
        c.addView(text(title, 17, C_TEXT, Typeface.BOLD));
        TextView d = text(desc, 12, C_MUTED, Typeface.NORMAL);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        dlp.topMargin = dp(4);
        c.addView(d, dlp);
        return c;
    }

    private View buildHomeScreen() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(C_BG);
        root.setPadding(dp(20), dp(24), dp(20), dp(40));
        root.addView(text("CloudDSH", 28, C_TEXT, Typeface.BOLD));
        TextView sub = text("云端 DSH · 控制台", 13, C_MUTED, Typeface.NORMAL);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(MATCH, WRAP);
        slp.topMargin = dp(2);
        root.addView(sub, slp);

        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        nlp.topMargin = dp(22);
        root.addView(navCard("① ClawsGO 登录", "手机号 + 短信验证码 · 自动回填 clawsgo Token", () -> showScreen(SCR_CLAWSGO)), nlp);
        LinearLayout.LayoutParams nlp2 = new LinearLayout.LayoutParams(MATCH, WRAP);
        nlp2.topMargin = dp(10);
        root.addView(navCard("② DeepSeek 登录", "platform userToken · 自动创建/轮换 API key", () -> showScreen(SCR_DEEPSEEK)), nlp2);
        LinearLayout.LayoutParams nlp3 = new LinearLayout.LayoutParams(MATCH, WRAP);
        nlp3.topMargin = dp(10);
        root.addView(navCard("③ 云主机连接", "三步连接 · 打开网页端", () -> showScreen(SCR_CONNECT)), nlp3);
        LinearLayout.LayoutParams nlp4 = new LinearLayout.LayoutParams(MATCH, WRAP);
        nlp4.topMargin = dp(10);
        root.addView(navCard("④ key 分配", "已分配 Token 台账 / 用量 / 删除原因", () -> showScreen(SCR_KEYS)), nlp4);
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(C_BG);
        sv.addView(root, new ScrollView.LayoutParams(MATCH, WRAP));
        return sv;
    }

    private TextView backLink() {
        TextView back = text("‹ 主页面", 14, C_ACCENT, Typeface.NORMAL);
        back.setPadding(0, dp(6), dp(12), dp(6));
        back.setOnClickListener(v -> showHomeScreen());
        return back;
    }

    private View buildClawsgoScreen() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(C_BG);
        root.setPadding(dp(20), dp(16), dp(20), dp(40));
        root.addView(backLink(), new LinearLayout.LayoutParams(WRAP, WRAP));
        TextView title = text("ClawsGO 登录", 28, C_TEXT, Typeface.BOLD);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        tlp.topMargin = dp(10);
        root.addView(title, tlp);
        TextView hint = text("用内嵌 GeckoView 打开 ClawsGO 登录页：输手机号 → 发送验证码 → 输验证码登录。成功后自动读 clawsgo Token、回填并开始连接。", 13, C_MUTED, Typeface.NORMAL);
        hint.setLineSpacing(0f, 1.2f);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        hlp.topMargin = dp(6);
        root.addView(hint, hlp);
        TextView loginBtn = text("打开 ClawsGO 登录（手机号 → 验证码）", 15, Color.WHITE, Typeface.BOLD);
        loginBtn.setGravity(Gravity.CENTER);
        loginBtn.setPadding(dp(12), dp(14), dp(12), dp(14));
        loginBtn.setBackground(round(C_PRIMARY, Color.TRANSPARENT, 14f));
        loginBtn.setOnClickListener(v -> openGeckoLogin());
        LinearLayout.LayoutParams lbtnp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lbtnp.topMargin = dp(18);
        root.addView(loginBtn, lbtnp);
        clawsgoStateText = text("", 12, C_MUTED, Typeface.NORMAL);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(MATCH, WRAP);
        slp.topMargin = dp(12);
        root.addView(clawsgoStateText, slp);
        return wrapScroll(root);
    }

    private View buildDeepseekScreen() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(C_BG);
        root.setPadding(dp(20), dp(16), dp(20), dp(40));
        root.addView(backLink(), new LinearLayout.LayoutParams(WRAP, WRAP));
        TextView title = text("DeepSeek 登录", 28, C_TEXT, Typeface.BOLD);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        tlp.topMargin = dp(10);
        root.addView(title, tlp);
        TextView hint = text("用内嵌 GeckoView 登录 platform.deepseek.com，自动读取 userToken。App 用它创建 / 删除 API key：云主机 WAITING_KEY 或缺钥时自动创建并发给云端。", 13, C_MUTED, Typeface.NORMAL);
        hint.setLineSpacing(0f, 1.2f);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        hlp.topMargin = dp(6);
        root.addView(hint, hlp);
        TextView loginBtn = text("打开 DeepSeek 平台登录（GeckoView）", 15, Color.WHITE, Typeface.BOLD);
        loginBtn.setGravity(Gravity.CENTER);
        loginBtn.setPadding(dp(12), dp(14), dp(12), dp(14));
        loginBtn.setBackground(round(C_PRIMARY, Color.TRANSPARENT, 14f));
        loginBtn.setOnClickListener(v -> openGeckoPlatformLogin());
        LinearLayout.LayoutParams lbtnp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lbtnp.topMargin = dp(18);
        root.addView(loginBtn, lbtnp);
        deepseekStateText = text("", 12, C_MUTED, Typeface.NORMAL);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(MATCH, WRAP);
        slp.topMargin = dp(12);
        root.addView(deepseekStateText, slp);

        TextView ptLabel = text("或手动粘贴 platform userToken（只存本机）", 11, C_MUTED, Typeface.NORMAL);
        LinearLayout.LayoutParams ptlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        ptlp.topMargin = dp(16);
        root.addView(ptLabel, ptlp);
        platformTokenBox = new EditText(this);
        platformTokenBox.setHint("localStorage.userToken");
        platformTokenBox.setHintTextColor(C_DIM);
        platformTokenBox.setTextColor(C_TEXT);
        platformTokenBox.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        platformTokenBox.setSingleLine(true);
        platformTokenBox.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        platformTokenBox.setBackgroundColor(Color.TRANSPARENT);
        platformTokenBox.setPadding(0, dp(8), 0, dp(8));
        try { platformTokenBox.setText(normalizePlatformToken(prefs().getString(KEY_PLATFORM_TOKEN, ""))); } catch (Throwable ignored) {}
        root.addView(platformTokenBox, new LinearLayout.LayoutParams(MATCH, WRAP));
        return wrapScroll(root);
    }

    private View wrapScroll(LinearLayout root) {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(C_BG);
        sv.setFillViewport(true);
        sv.addView(root, new ScrollView.LayoutParams(MATCH, WRAP));
        return sv;
    }

    /** Token 分配显示界面：上面列表（现在可空），下面由共用底部按钮「打开网页端」承载。 */
    private LinearLayout buildTokenScreen() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(C_BG);
        int padH = dp(20);
        root.setPadding(padH, dp(16), padH, dp(100));

        // P35：Token 分配是从「设置」进入的二级页，返回必须回设置（不是主页）。
        TextView back = text("‹ 设置", 14, C_ACCENT, Typeface.NORMAL);
        back.setPadding(0, dp(6), dp(12), dp(6));
        back.setOnClickListener(v -> showScreen(SCR_SETTINGS));
        root.addView(back, new LinearLayout.LayoutParams(WRAP, WRAP));

        TextView title = text("Token 分配", 28, C_TEXT, Typeface.BOLD);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        tlp.topMargin = dp(10);
        root.addView(title, tlp);

        TextView caption = text("已分配的 Token：云端估算用到 ¥0.8~0.9 即回报并轮换新钥；平台用量 >¥1.1 自动删除。下方保留记录与原因。", 12, C_MUTED, Typeface.NORMAL);
        caption.setLineSpacing(0f, 1.2f);
        LinearLayout.LayoutParams capLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        capLp.topMargin = dp(6);
        root.addView(caption, capLp);

        LinearLayout listHead = new LinearLayout(this);
        listHead.setOrientation(LinearLayout.HORIZONTAL);
        listHead.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lhlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lhlp.topMargin = dp(22);
        root.addView(listHead, lhlp);
        TextView listTitle = text("已分配列表", 13, C_TEXT, Typeface.BOLD);
        listHead.addView(listTitle, lp(0, WRAP, 1f));
        tokenCount = text("共 0 条", 12, C_MUTED, Typeface.NORMAL);
        listHead.addView(tokenCount, new LinearLayout.LayoutParams(WRAP, WRAP));

        keyRefreshHint = text("↓ 下拉刷新台账 · 用量 · 状态", 12, C_MUTED, Typeface.NORMAL);
        keyRefreshHint.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams krhp = new LinearLayout.LayoutParams(MATCH, WRAP);
        krhp.topMargin = dp(6);
        root.addView(keyRefreshHint, krhp);

        ScrollView scroll = new ScrollView(this);
        keyScroll = scroll;
        scroll.setFillViewport(true);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(MATCH, 0, 1f);
        slp.topMargin = dp(10);
        root.addView(scroll, slp);
        scroll.setOnTouchListener((v, ev) -> {
            switch (ev.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    keyPullStartY = ev.getY();
                    keyPullArmed = keyScroll.getScrollY() == 0;
                    break;
                case android.view.MotionEvent.ACTION_MOVE:
                    if (keyPullArmed && keyScroll.getScrollY() == 0) {
                        float dy = ev.getY() - keyPullStartY;
                        if (dy > dp(24) && keyRefreshHint != null) {
                            keyRefreshHint.setText(dy > dp(70) ? "松手刷新 ↻" : "下拉刷新 ↻");
                        }
                    }
                    break;
                case android.view.MotionEvent.ACTION_UP: {
                    float dy = ev.getY() - keyPullStartY;
                    if (keyPullArmed && keyScroll.getScrollY() == 0 && dy > dp(70)) {
                        long now = System.currentTimeMillis();
                        if (now - lastKeyPullRefreshMs > 1200L) {
                            lastKeyPullRefreshMs = now;
                            refreshKeyPageByPull();
                        }
                    } else if (keyRefreshHint != null) {
                        keyRefreshHint.setText("↓ 下拉刷新台账 · 用量 · 状态");
                    }
                    keyPullArmed = false;
                    break;
                }
                case android.view.MotionEvent.ACTION_CANCEL:
                    keyPullArmed = false;
                    if (keyRefreshHint != null) keyRefreshHint.setText("↓ 下拉刷新台账 · 用量 · 状态");
                    break;
                default:
                    break;
            }
            return false;
        });

        tokenList = new LinearLayout(this);
        tokenList.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(tokenList, new ScrollView.LayoutParams(MATCH, WRAP));
        return root;
    }

    /** v0.94：下拉刷新 —— 重读台账 snapshot + 立即 platform usage 巡检 + 立即查 /__token/status。 */
    private void refreshKeyPageByPull() {
        if (keyRefreshHint != null) keyRefreshHint.setText("刷新中…");
        log("[keys] 下拉刷新：重读台账 + 触发 platform usage 巡检 + 立即查 /__token/status");
        try { renderTokens(); } catch (Throwable ignored) {}
        try { lastUsageAuditMs = 0; maybePlatformAudit(); } catch (Throwable t) { log("[keys] 刷新 usage 异常: " + t); }
        final String base = tokenAgentBase;
        final String secret = tokenAgentSecret;
        final int gen = tokenAgentGen;
        if (secret != null && !secret.isEmpty() && base != null && !base.isEmpty()) {
            new Thread(() -> {
                try {
                    JSONObject st = DshTokenAgent.status(base, secret);
                    synchronized (agentHandleLock) {
                        if (gen == tokenAgentGen) handleAgentStatus(gen, st);
                    }
                } catch (Throwable e) {
                    log("[keys] 下拉刷新 status 失败: " + e.getMessage());
                } finally {
                    ui.post(() -> {
                        finishKeyPullRefreshUi();
                    });
                }
            }, "claws-key-refresh").start();
        } else {
            ui.postDelayed(() -> {
                finishKeyPullRefreshUi();
            }, 700);
        }
    }

    private void finishKeyPullRefreshUi() {
        if (keyRefreshHint != null) keyRefreshHint.setText("已刷新 ✓");
        try { renderTokens(); } catch (Throwable ignored) {}
        ui.postDelayed(() -> {
            if (keyRefreshHint != null) keyRefreshHint.setText("↓ 下拉刷新台账 · 用量 · 状态");
        }, 1500);
    }

    /** v0.94：已轮换条目的「删除」→ DeepSeekPlatform.deleteApiKey(...) → 台账 deleted 原因「用户手动删除」。 */
    private void manualDeleteRetired(final TokenKeeper.Record r) {
        if (r == null || !"retired".equals(r.state)) return;
        if (manualDeleting.contains(r.id)) return;
        String pt = normalizePlatformToken(prefs().getString(KEY_PLATFORM_TOKEN, ""));
        if (pt.isEmpty()) {
            Toast.makeText(this, "请先登录 DeepSeek 平台", Toast.LENGTH_SHORT).show();
            return;
        }
        if (r.trackingId.isEmpty() || r.sensitiveId.isEmpty()) {
            Toast.makeText(this, "缺少 tracking_id / sensitive_id，无法删除", Toast.LENGTH_SHORT).show();
            return;
        }
        manualDeleting.add(r.id);
        log("[keys] 用户手动删除：调 platform edit_api_keys delete masked=" + r.masked);
        Toast.makeText(this, "正在删除…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                DeepSeekPlatform.deleteApiKey(pt, r.sensitiveId, r.createdAtSec, r.trackingId);
                TokenKeeper.get(MainActivity.this).markDeleted(r.id, "用户手动删除");
                log("[keys] 用户手动删除成功 masked=" + r.masked + " → deleted 原因=用户手动删除");
                ui.post(() -> {
                    manualDeleting.remove(r.id);
                    renderTokens();
                    Toast.makeText(MainActivity.this, "已删除", Toast.LENGTH_SHORT).show();
                });
            } catch (Throwable e) {
                log("[keys] 用户手动删除失败 masked=" + r.masked + ": " + e.getMessage());
                ui.post(() -> {
                    manualDeleting.remove(r.id);
                    Toast.makeText(MainActivity.this, "删除失败: " + e.getMessage(), Toast.LENGTH_LONG).show();
                });
            }
        }, "claws-key-delete").start();
    }

    private void applyLogVisibility() {
        if (logScroll == null || logToggle == null) return;
        if (logExpanded) {
            logScroll.setVisibility(View.VISIBLE);
            logToggle.setText("收起 ▴");
            logScroll.post(() -> {
                try { logScroll.fullScroll(View.FOCUS_DOWN); } catch (Throwable ignored) {}
            });
        } else {
            logScroll.setVisibility(View.GONE);
            logToggle.setText("展开 ▾");
        }
    }

    private void refreshStepStyle(int i) {
        int st = stepState[i];
        int color, badgeFill, badgeStroke, chipFill, chipStroke, titleColor, detailColor;
        switch (st) {
            case ST_RUNNING:
                color = 0xFF2563EB;
                badgeFill = Color.argb(0x33, 0x3B, 0x82, 0xF6);
                badgeStroke = C_ACCENT;
                chipFill = Color.argb(0x26, 0x3B, 0x82, 0xF6);
                chipStroke = Color.argb(0x66, 0x3B, 0x82, 0xF6);
                titleColor = C_TEXT;
                detailColor = 0xFF475569;
                break;
            case ST_DONE:
                color = 0xFF15803D;
                badgeFill = Color.argb(0x33, 0x22, 0xC5, 0x5E);
                badgeStroke = C_GREEN;
                chipFill = Color.argb(0x26, 0x22, 0xC5, 0x5E);
                chipStroke = Color.argb(0x66, 0x22, 0xC5, 0x5E);
                titleColor = C_TEXT;
                detailColor = C_MUTED;
                break;
            case ST_FAILED:
                color = 0xFFDC2626;
                badgeFill = Color.argb(0x33, 0xEF, 0x44, 0x44);
                badgeStroke = C_RED;
                chipFill = Color.argb(0x26, 0xEF, 0x44, 0x44);
                chipStroke = Color.argb(0x66, 0xEF, 0x44, 0x44);
                titleColor = C_TEXT;
                detailColor = 0xFFB91C1C;
                break;
            default:
                color = C_MUTED;
                badgeFill = 0xFFF1F5F9;
                badgeStroke = 0xFFCBD5E1;
                chipFill = Color.TRANSPARENT;
                chipStroke = C_CARD_STROKE;
                titleColor = 0xFF475569;
                detailColor = C_MUTED;
                break;
        }
        if (stepBadge[i] != null) {
            stepBadge[i].setTextColor(color);
            stepBadge[i].setBackground(circle(badgeFill, badgeStroke));
        }
        if (stepStatus[i] != null) {
            stepStatus[i].setText(ST_TEXT[st]);
            stepStatus[i].setTextColor(color);
            stepStatus[i].setBackground(round(chipFill, chipStroke, 20f));
        }
        if (stepTitle[i] != null) stepTitle[i].setTextColor(titleColor);
        if (stepDetail[i] != null) stepDetail[i].setTextColor(detailColor);
    }

    /** 仅 UI 线程调用。state: ST_PENDING/ST_RUNNING/ST_DONE/ST_FAILED；detail 为空则隐藏副标题。 */
    private void setStep(int i, int state, String detail) {
        if (i < 0 || i >= ST_COUNT) return;
        stepState[i] = state;
        if (detail != null) {
            stepDetail[i].setText(detail);
            stepDetail[i].setVisibility(detail.isEmpty() ? View.GONE : View.VISIBLE);
        }
        refreshStepStyle(i);
        if (state == ST_FAILED && !logExpanded) {
            logExpanded = true;
            applyLogVisibility();
        }
        p35UpdateUi();
    }

    private void setStepDetail(int i, String detail) {
        if (i < 0 || i >= ST_COUNT) return;
        if (stepState[i] != ST_RUNNING) return;
        stepDetail[i].setText(detail);
        stepDetail[i].setVisibility(detail == null || detail.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void updateGoButton() {
        p35UpdateUi();
        if (go == null) return;
        if (currentScreen != SCR_CONNECT && currentScreen != SCR_KEYS) {
            go.setVisibility(View.GONE);
            return;
        }
        go.setVisibility(View.VISIBLE);
        if (refreshing) {
            go.setText("刷新链接中…");
            go.setEnabled(false);
            go.setAlpha(0.55f);
            return;
        }
        if (currentScreen == SCR_KEYS) {
            go.setText("打开网页端");
            go.setEnabled(true);
            go.setAlpha(1f);
        } else if (urlReady) {
            if (!wsConnected) {
                // 终端会话已断：无法刷新 token URL，这一颗按钮恢复为「连接」用于整链重连。
                go.setText("连接");
                go.setEnabled(true);
                go.setAlpha(1f);
            } else {
                go.setText("打开Chrome浏览器");
                go.setEnabled(true);
                go.setAlpha(1f);
            }
        } else if (connecting) {
            go.setText("连接");
            go.setEnabled(false);
            go.setAlpha(0.55f);
        } else {
            go.setText("连接");
            go.setEnabled(true);
            go.setAlpha(1f);
        }
    }

    /** P35：页面只剩新的主页、设置页、设置里的 Token 分配页（旧登录/三步连接页不再挂窗口）。 */
    private void showScreen(int screen) {
        if (screen == SCR_CONNECT) screen = SCR_HOME;
        currentScreen = screen;
        onTokenScreen = (screen == SCR_KEYS);
        if (homeRoot != null) homeRoot.setVisibility(screen == SCR_HOME ? View.VISIBLE : View.GONE);
        if (mainRoot != null) mainRoot.setVisibility(View.GONE);
        if (tokenRoot != null) tokenRoot.setVisibility(screen == SCR_KEYS ? View.VISIBLE : View.GONE);
        if (p35SettingsRoot != null) p35SettingsRoot.setVisibility(screen == SCR_SETTINGS ? View.VISIBLE : View.GONE);
        if (clawsgoRoot != null) clawsgoRoot.setVisibility(View.GONE);
        if (deepseekRoot != null) deepseekRoot.setVisibility(View.GONE);
        if (appRoot != null && appRoot.getParent() == null) setContentView(appRoot);
        if (screen == SCR_KEYS) {
            startKeepAlive();
            renderTokens();
            ui.removeCallbacks(countdownTicker);
            ui.postDelayed(countdownTicker, 1000);
        } else {
            ui.removeCallbacks(countdownTicker);
        }
        if (clawsgoStateText != null) {
            String t = prefs().getString(KEY_TOKEN, "");
            clawsgoStateText.setText(t == null || t.isEmpty() ? "当前：未保存 clawsgo Token" : ("当前：已保存 clawsgo Token（" + t.length() + " 位）"));
        }
        if (deepseekStateText != null) {
            String pt = normalizePlatformToken(prefs().getString(KEY_PLATFORM_TOKEN, ""));
            deepseekStateText.setText(pt.isEmpty() ? "当前：未保存 platform userToken" : ("当前：已保存 platform userToken（" + pt.length() + " 位）"));
        }
        updateGoButton();
    }

    private void showHomeScreen() { showScreen(SCR_HOME); }

    /** 兼容旧调用：连接状态现在就在 P35 主页上。 */
    private void showMainScreen() { showScreen(SCR_HOME); }

    /** 仅 UI 线程调用：切到设置里的 Token 分配页。 */
    private void showTokenScreen() { showScreen(SCR_KEYS); }

    private void showSettingsScreen() { showScreen(SCR_SETTINGS); }

    private void onPrimaryClicked() {
        if (currentScreen == SCR_KEYS) {
            // Token 分配界面底部按钮「打开网页端」：走原有选择打开方式（记住的浏览器 / 弹窗三选一）。
            openWeb();
            return;
        }
        if (currentScreen != SCR_CONNECT) return;
        if (urlReady) {
            if (!wsConnected) {
                // 终端会话已断：整链重连（beginConnect 会重置步骤与状态）。
                urlReady = false;
                beginConnect();
                return;
            }
            // 第三步就绪：按钮此刻是「打开Chrome浏览器」。先切到 Token 分配页（整个界面切换），
            // 再走与 Token 分配页「打开网页端」完全相同的 openWeb() 路径：先刷新最新 token URL 再打开。
            showTokenScreen();
            openWeb();
            return;
        }
        if (!connecting) beginConnect();
    }

    private void openWeb() {
        if (refreshing) return;
        final String old = url;
        if (old == null || old.isEmpty() || !urlReady) {
            Toast.makeText(this, "DSH 还没有就绪，请先连接", Toast.LENGTH_SHORT).show();
            return;
        }
        if (ws == null || !wsConnected) {
            // 不用旧 URL 硬开：它会显示 Token 过期。返回主界面重新「连接」即可恢复终端。
            Toast.makeText(this, "终端连接已断开，请返回主界面重新连接", Toast.LENGTH_SHORT).show();
            return;
        }
        startRefreshAndOpen(old);
    }

    /**
     * 点「打开网页端」/「打开Chrome浏览器」的真实路径（仅 UI 线程）：
     * 上一次「重跑 up.sh 并等一个与旧 URL 不同的新 URL」在 up.sh 没有换 token 时会白等约 37s，
     * 这很可能就是「按钮没反应」的来源。现在改为直接重读 /tmp/dsh_token.txt：
     * 文件里就是 DSH 当前有效的最新 URL，和旧 URL 相同也照常打开（token 没换说明它仍然有效），
     * 换了新 token 则拿新值。读完（feed → onRefreshUrlReady）再走 chooseOpen。
     */
    private void startRefreshAndOpen(final String old) {
        if (refreshing) return;
        p35OpenTimingStart("点打开网页 → startRefreshAndOpen（cat /tmp/dsh_token.txt）");
        refreshing = true;
        opened = false;   // 重新允许 feed 解析接下来的终端输出
        upSent = true;    // 阻止 maybeStartUpOnPrompt/旧 startUp 再发第二次 up.sh
        upRetried = false;
        polling = true;
        pollCount = 0;
        synchronized (outBuf) { outBuf.setLength(0); }
        pollGen++;        // 旧的轮询定时器全部作废
        log("[refresh] 读取 /tmp/dsh_token.txt 获取最新 token URL");
        updateGoButton();
        sendInput("cat /tmp/dsh_token.txt\n");
        schedulePoll(5000);
    }

    /** 刷新成功（仅 UI 线程）：换成本次新拿到的 URL，再走原有 chooseOpen。 */
    private void onRefreshUrlReady(final String fresh) {
        if (!refreshing) return; // 已被返回键取消
        urlReady = true;
        refreshing = false;
        opened = true;
        polling = false;
        connecting = false;
        String cleanFresh = canonicalDshUrl(fresh);
        if (!isCompleteDshUrl(cleanFresh)) cleanFresh = fresh;
        url = cleanFresh;
        log("[data] onRefreshUrlReady raw url: " + describeBytes(fresh));
        log("[data] onRefreshUrlReady clean url: " + describeBytes(cleanFresh) + " changed=" + !cleanFresh.equals(fresh));
        log("[data] rawUrl原文=" + fresh);
        log("[data] cleanUrl原文=" + cleanFresh);
        setDisplayedUrl(Variant.NOTOKEN ? bareDshUrl(cleanFresh) : cleanFresh);
        log("[refresh] 已拿到最新链接，立即打开");
        p35OpenTiming("onRefreshUrlReady（刷新拿到最新链接）→ chooseOpen");
        if (stepState[2] != ST_DONE) setStep(2, ST_RUNNING, "已获取最新链接，正在打开 DSH…");
        updateGoButton();
        chooseOpen(cleanFresh);
    }

    /** 刷新失败/超时（仅 UI 线程）：不打开旧 URL，按钮恢复可重试。 */
    private void refreshFailed(String msg) {
        refreshing = false;
        polling = false;
        opened = true;    // 丢弃迟到的输出，避免误用
        pollGen++;
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
        log("[refresh] " + msg);
        if (startHostSelfHeal("刷新最新链接失败: " + msg)) return;
        if (stepState[2] != ST_DONE) setStep(2, ST_FAILED, msg);
        updateGoButton();
    }

    /** 返回键取消刷新（仅 UI 线程）：停止轮询、保持旧状态，下次点击会重新刷新。 */
    private void cancelRefreshIfAny() {
        if (!refreshing) return;
        refreshing = false;
        polling = false;
        opened = true;
        pollGen++;
        log("[refresh] 已取消刷新");
        updateGoButton();
    }

    private void startKeepAlive() {
        try {
            Intent i = new Intent(this, TokenKeeperService.class);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
        } catch (Throwable e) {
            log("前台保活服务启动失败: " + e);
        }
    }

    /** Android 13+ 通知权限：仅用于让前台服务的常驻通知可见（拒绝也不影响连接与保活）。 */
    private void ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                if (checkSelfPermission("android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1001);
                }
            } catch (Throwable ignored) {}
        }
    }

    private void markOpened(String detail) {
        if (stepState[2] == ST_DONE) {
            setStepDetail(2, detail);
        } else {
            setStep(2, ST_DONE, detail);
        }
    }

    private void markOpenFailed() {
        if (stepState[2] != ST_DONE) setStep(2, ST_FAILED, "打开失败，可点击「打开网页端」重试");
    }

    private void log(final String s) {
        try { android.util.Log.i(TAG, s); } catch (Throwable ignored) {} // 真机可 adb logcat -s ClawsTerm 核对 OPEN / [auto] data=
        appendFlowTranscript(s);
        enqueueUpload(s);
        ui.post(() -> {
            if (out == null) return;
            out.append(s + "\n");
            if (out.length() > 30000) {
                CharSequence tail = out.getText().subSequence(out.length() - 20000, out.length());
                out.setText(tail);
            }
            if (logExpanded && logScroll != null) {
                logScroll.post(() -> {
                    try { logScroll.fullScroll(View.FOCUS_DOWN); } catch (Throwable ignored) {}
                });
            }
        });
    }

    /** 更新主界面「将要打开的 URL」并记住（「复制地址」按钮直接复制这一串）。只在 UI 线程调用。 */
    private void setDisplayedUrl(final String target) {
        displayedUrl = target == null ? "" : target;
        if (urlView != null) {
            urlView.setText(displayedUrl.isEmpty() ? "（尚未获取：连接后在此显示要打开的 URL）" : displayedUrl);
        }
    }

    /** 「复制地址」按钮：把当前将打开的 URL 写进剪贴板（长按 URL 文本也能选择复制）。 */
    private void copyDisplayedUrl() {
        final String t = displayedUrl;
        if (t == null || t.isEmpty()) {
            Toast.makeText(this, "还没有要打开的 URL", Toast.LENGTH_SHORT).show();
            return;
        }
        copyLink(t);
        Toast.makeText(this, "地址已复制", Toast.LENGTH_SHORT).show();
    }

    // ══════════════════════════════════════════════════════════════════
    // v0.89：ClawsGO 手机号/密码登录 → 新的 clawsgo_token 自动填回顶部输入框
    // ══════════════════════════════════════════════════════════════════

    /** v0.90：内嵌 GeckoView 打开 ClawsGO 登录页；token 由内置 WebExtension 从 localStorage 回传。 */
    private void openGeckoLogin() {
        log("[login] 打开内嵌 GeckoView 登录页 https://app.clawsgo.cn/login（手机号 → 短信验证码）");
        geckoTokenSink = tok -> ui.post(() -> {
            if (tok == null || tok.isEmpty()) return;
            prefs().edit().putString(KEY_TOKEN, tok).apply();
            if (tokenBox != null) tokenBox.setText(tok);
            log("[login] 已从 GeckoView WebExtension 收到 clawsgo_token，回填/存 prefs（len=" + tok.length() + "），自动 beginConnect");
            beginConnect();
        });
        try {
            Intent gi = new Intent(this, GeckoActivity.class);
            gi.putExtra("url", "https://app.clawsgo.cn/login");
            startActivityForResult(gi, REQ_GECKO_CLAWSGO);
        } catch (Throwable e) {
            log("[login] 启动 GeckoActivity 失败: " + e);
            showLoginFailedDialog("ClawsGo", REQ_GECKO_CLAWSGO);
        }
    }

    /** v0.93：内嵌 GeckoView 打开 platform.deepseek.com 登录页；userToken 由 WebExtension 回传。 */
    private void openGeckoPlatformLogin() {
        log("[login] 打开内嵌 GeckoView 的 DeepSeek 平台登录页 https://platform.deepseek.com/sign_in");
        geckoPlatformTokenSink = tok -> ui.post(() -> {
            String pt = normalizePlatformToken(tok);
            if (pt == null || pt.isEmpty()) return;
            prefs().edit().putString(KEY_PLATFORM_TOKEN, pt).apply();
            if (platformTokenBox != null) platformTokenBox.setText(pt);
            p35DeepseekPromptBusy = false;
            lastPlatformErr = "";
            log("[login] 已从 GeckoView WebExtension 收到 platform userToken（len=" + pt.length() + "），存 prefs；自动进入 token 流程");
            if (deepseekStateText != null) deepseekStateText.setText("当前：已保存 platform userToken（" + pt.length() + " 位）");
            showMainScreen();
            if (tokenAgentSecret == null || tokenAgentSecret.isEmpty() || !urlReady) {
                beginConnect();
            } else {
                log("[login] 当前已连接：下一轮 /__token/status 将自动 create platform key → POST /__token/key");
            }
        });
        try {
            Intent gi = new Intent(this, GeckoActivity.class);
            gi.putExtra("url", "https://platform.deepseek.com/sign_in");
            startActivityForResult(gi, REQ_GECKO_DEEPSEEK);
        } catch (Throwable e) {
            log("[login] 启动 DeepSeek 平台登录页失败: " + e);
            showLoginFailedDialog("DeepSeek", REQ_GECKO_DEEPSEEK);
        }
    }

    /** P35：ClawsGO 登录失效/未登录 → 「请登录 ClawsGo」；取消=连接失败，确认=内置网页登录。 */
    private void promptClawsgoLogin(String message) {
        if (isFinishing()) return;
        new AlertDialog.Builder(this)
                .setTitle("请登录 ClawsGo")
                .setMessage(message == null || message.isEmpty() ? "需要登录 ClawsGo 后才能连接。" : message)
                .setPositiveButton("确认", (d, w) -> openGeckoLogin())
                .setNegativeButton("取消", (d, w) -> markLoginCancelled("ClawsGo"))
                .setCancelable(false)
                .show();
    }

    /** P35：DeepSeek 未登录/失效（云主机 WAITING_KEY 且建 key 失败）→ 「请登录 DeepSeek」。 */
    private void promptDeepseekLoginIfNeeded() {
        if (p35DeepseekPromptBusy || p35DeepseekDeclined) return;
        p35DeepseekPromptBusy = true;
        ui.post(() -> {
            if (isFinishing()) { p35DeepseekPromptBusy = false; return; }
            new AlertDialog.Builder(this)
                    .setTitle("请登录 DeepSeek")
                    .setMessage("云主机正在等 DeepSeek API Key，需要登录 DeepSeek 平台后才能继续。")
                    .setPositiveButton("确认", (d, w) -> openGeckoPlatformLogin())
                    .setNegativeButton("取消", (d, w) -> {
                        p35DeepseekDeclined = true;
                        p35DeepseekPromptBusy = false;
                        markLoginCancelled("DeepSeek");
                    })
                    .setCancelable(false)
                    .show();
        });
    }

    /** P35：登录页没带回 token（返回/崩溃）→ 「登录失败，是否重试？」。 */
    private void showLoginFailedDialog(final String provider, final int requestCode) {
        if (isFinishing()) return;
        new AlertDialog.Builder(this)
                .setTitle("登录失败，是否重试？")
                .setMessage("没有拿到 " + provider + " 登录凭据。")
                .setPositiveButton("重试", (d, w) -> {
                    if (requestCode == REQ_GECKO_CLAWSGO) openGeckoLogin(); else openGeckoPlatformLogin();
                })
                .setNegativeButton("取消", (d, w) -> {
                    if (requestCode == REQ_GECKO_DEEPSEEK) {
                        p35DeepseekDeclined = true;
                        p35DeepseekPromptBusy = false;
                    }
                    markLoginCancelled(provider);
                })
                .setCancelable(false)
                .show();
    }

    /** 登录取消/失败：连接判失败，不触发云主机自愈。 */
    private void markLoginCancelled(String provider) {
        connecting = false;
        polling = false;
        selfHealing = false;
        if ("DeepSeek".equals(provider)) {
            setStep(2, ST_FAILED, "未登录 DeepSeek");
        } else {
            setStep(0, ST_FAILED, "未登录 ClawsGo");
        }
        log("[auth] " + provider + " 登录被取消 → 连接失败");
        Toast.makeText(this, "连接失败", Toast.LENGTH_SHORT).show();
        updateGoButton();
        p35UpdateUi();
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_GECKO_CLAWSGO) {
            if (resultCode != RESULT_OK) showLoginFailedDialog("ClawsGo", REQ_GECKO_CLAWSGO);
        } else if (requestCode == REQ_GECKO_DEEPSEEK) {
            if (resultCode == RESULT_OK) { p35DeepseekPromptBusy = false; return; }
            showLoginFailedDialog("DeepSeek", REQ_GECKO_DEEPSEEK);
        }
    }

    private void doLogin() {
        String phone = loginPhoneBox == null ? "" : loginPhoneBox.getText().toString().trim().replace(" ", "").replace("-", "");
        final String pwd = loginPasswordBox == null ? "" : loginPasswordBox.getText().toString();
        if (phone.isEmpty() || pwd.isEmpty()) {
            Toast.makeText(this, "请填手机号和密码", Toast.LENGTH_SHORT).show();
            return;
        }
        if (phone.startsWith("+86")) { /* ok */ }
        else if (phone.startsWith("+")) { Toast.makeText(this, "目前只支持 +86 手机号", Toast.LENGTH_SHORT).show(); return; }
        else phone = "+86" + phone;
        final String phoneArg = phone;
        try { prefs().edit().putString(KEY_LOGIN_PHONE, phoneArg).apply(); } catch (Throwable ignored) {}
        log("[login] 开始 ClawsGO 手机号密码登录（号码 " + phoneArg.length() + " 位，号码/密码均不打印）");
        new Thread(() -> {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL("https://api.clawsgo.cn/api/auth/sign-in/phone-number").openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(15000);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                c.setRequestProperty("Origin", "https://app.clawsgo.cn");
                c.setRequestProperty("Referer", "https://app.clawsgo.cn/");
                c.setRequestProperty("User-Agent", "Mozilla/5.0");
                JSONObject body = new JSONObject();
                body.put("phoneNumber", phoneArg);
                body.put("password", pwd);
                byte[] data = body.toString().getBytes(StandardCharsets.UTF_8);
                OutputStream os = c.getOutputStream();
                try { os.write(data); } finally { try { os.close(); } catch (Throwable ignored) {} }
                int code = c.getResponseCode();
                String newToken = c.getHeaderField("set-auth-token");
                InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
                StringBuilder sb = new StringBuilder();
                if (in != null) {
                    BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                    br.close();
                }
                JSONObject jo = null;
                try { jo = new JSONObject(sb.toString()); } catch (Throwable ignored) {}
                if (newToken == null || newToken.trim().isEmpty()) {
                    if (jo != null) newToken = jo.optString("token", "");
                }
                newToken = newToken == null ? "" : newToken.trim();
                String msg = jo == null ? sb.toString() : jo.optString("message", jo.optString("msg", ""));
                log("[login] HTTP " + code + " tokenLen=" + newToken.length() + (msg.isEmpty() ? "" : (" msg=" + msg)));
                if (code == 200 && !newToken.isEmpty()) {
                    final String tok = newToken;
                    prefs().edit().putString(KEY_TOKEN, tok).apply();
                    ui.post(() -> {
                        if (tokenBox != null) tokenBox.setText(tok);
                        Toast.makeText(MainActivity.this, "登录成功，已填入 clawsgo Token", Toast.LENGTH_SHORT).show();
                    });
                    log("[login] 成功：新 clawsgo Token 已存入并自动填回顶部输入框（len=" + tok.length() + "）");
                } else {
                    final String emsg = msg.isEmpty() ? ("HTTP " + code) : msg;
                    ui.post(() -> Toast.makeText(MainActivity.this, "登录失败：" + emsg, Toast.LENGTH_LONG).show());
                }
            } catch (Throwable e) {
                log("[login] 异常: " + e);
                ui.post(() -> Toast.makeText(MainActivity.this, "登录异常: " + e, Toast.LENGTH_LONG).show());
            } finally {
                if (c != null) { try { c.disconnect(); } catch (Throwable ignored) {} }
            }
        }, "claws-login").start();
    }

    // ══════════════════════════════════════════════════════════════════
    // v0.89：token-agent /__token/* 轮询 + 本地 Token 生命周期
    //   云端 /status.spentCny 到 0.8/0.9 → REPORTED → 建新 key → POST /__token/key
    //   platform usage 巡检 > ¥1.1 → edit_api_keys delete
    // ══════════════════════════════════════════════════════════════════

    private static String fmt2(double v) { return String.format(Locale.ROOT, "%.4f", v); }

    private static String normalizePlatformToken(String s) {
        if (s == null) return "";
        s = s.trim();
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) s = s.substring(1, s.length() - 1).trim();
        if (s.startsWith("{")) {
            try {
                JSONObject j = new JSONObject(s);
                String v = j.optString("value", j.optString("token", ""));
                if (!v.isEmpty()) return v.trim();
            } catch (Throwable ignored) {}
        }
        return s;
    }

    /** 连接/拿到 DSH URL 之后：从终端读 /tmp/token_agent.secret，随后每 2s 轮询 /__token/status。 */
    private void startTokenAgentAfterLink() {
        try {
            String u = url;
            if (u == null || u.isEmpty()) return;
            String b = u.replace("://3300-", "://3400-");
            int scheme = b.indexOf("://");
            if (scheme < 0) return;
            int slash = b.indexOf('/', scheme + 3);
            if (slash > 0) b = b.substring(0, slash);
            tokenAgentGen++;
            tokenAgentBase = b;
            tokenAgentSecret = "";
            awaitingAgentSecret = true;
            lastAgentState = "";
            lastAgentEpoch = -1;
            agentStatusFails = 0;
            final int gen = tokenAgentGen;
            log("[token] 读取 /tmp/token_agent.secret 并准备 /__token/status 轮询 base=" + b);
            p35Timing("token_agent: send cat secret");
            sendInput("cat /tmp/token_agent.secret\n");
            scheduleSecretRetry(gen, 1);
        } catch (Throwable t) {
            log("[token] 启动 token-agent 轮询失败: " + t);
        }
    }

    private void scheduleSecretRetry(final int gen, final int attempt) {
        ui.postDelayed(() -> {
            if (gen != tokenAgentGen || !awaitingAgentSecret || attempt > 3) return;
            log("[token] 尚未拿到 secret，重试 cat（第 " + attempt + " 次）");
            sendInput("cat /tmp/token_agent.secret\n");
            scheduleSecretRetry(gen, attempt + 1);
        }, 4000L);
    }

    /**
     * v0.4.5：rebuildHost 会重新生成 /tmp/token_agent.secret。缓存里的旧 secret 会让
     * 3500 的取码请求报 `token-agent HTTP 401 unauthorized: bad or missing X-Token-Agent-Secret`。
     * 从现有云终端 WS 重新 cat 该文件，让 captureAgentSecret() 更新内存+prefs。
     */
    private boolean p35RequestFreshAgentSecret(String why) {
        if (ws == null || !wsConnected) {
            log("[token] 无法重读 token_agent.secret（云终端 WS 未连接）: " + why);
            return false;
        }
        tokenAgentGen++;
        tokenAgentSecret = "";
        awaitingAgentSecret = true;
        lastAgentState = "";
        lastAgentEpoch = -1;
        agentStatusFails = 0;
        final int gen = tokenAgentGen;
        log("[token] 重读 /tmp/token_agent.secret（" + why + "）");
        p35Timing("token_agent: re-cat secret (" + why + ")");
        sendInput("cat /tmp/token_agent.secret\n");
        scheduleSecretRetry(gen, 1);
        return true;
    }

    /** 等 captureAgentSecret() 拿到新值；被切换取消则立即返回 null。 */
    private String p35AwaitFreshAgentSecret(final int myLocalGen, long timeoutMs) {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (myLocalGen != localConnectGen) return null;
            String s = tokenAgentSecret;
            if (s != null && !s.trim().isEmpty()) return s.trim();
            try { Thread.sleep(100L); } catch (InterruptedException ie) { return null; }
        }
        return null;
    }

    private static boolean looksLikeTokenAgentAuthError(Throwable t) {
        String m = t == null || t.getMessage() == null ? "" : t.getMessage().toLowerCase(Locale.ROOT);
        return m.contains("401") || m.contains("unauthorized") || m.contains("x-token-agent-secret") || m.contains("bad or missing");
    }

    /** 从终端输出里抓 token_agent.secret（只在 awaiting 时）；返回 true 表示这条输出不要原样写日志。 */
    private boolean captureAgentSecret(String s) {
        if (!awaitingAgentSecret || s == null) return false;
        try {
            for (String line : s.split("[\\r\\n]+")) {
                String t = line.trim();
                // 终端回显没有换行时：secret 会和后面的 shell 提示符粘在同一行，
                // 例如 "4367...548dc3user@host:~$ "。token_agent secret 固定为 48 位 hex，
                // 此时取行首 48 位，避免整行 matches() 失败后干等 4s 重试。
                if (!t.matches("[A-Za-z0-9_\\-]+") && t.length() > 48
                        && t.substring(0, 48).matches("[0-9a-fA-F]{48}")) {
                    t = t.substring(0, 48);
                }
                if (t.length() >= 16 && t.length() <= 200 && t.matches("[A-Za-z0-9_\\-]+")) {
                    tokenAgentSecret = t;
                    // 本地DSH tab 需要在没有云连接时也能向 token_agent 取码；仅存本机 prefs，不打印。
                    try { prefs().edit().putString(KEY_AGENT_SECRET, t).apply(); } catch (Throwable ignored) {}
                    awaitingAgentSecret = false;
                    log("[token] token_agent.secret 已读取（长度 " + t.length() + "，内容不打印）");
                    p35Timing("token_agent secret received (len=" + t.length() + ")");
                    final int gen = tokenAgentGen;
                    ui.post(() -> beginAgentPolling(gen));
                    return true;
                }
            }
            return s.contains("cat /tmp/token_agent.secret") || s.contains("token_agent.secret");
        } catch (Throwable t) {
            return false;
        }
    }

    private void beginAgentPolling(final int gen) {
        if (gen != tokenAgentGen) return;
        log("[token] 开始轮询 /__token/status（每 2s）");
        p35Timing("token_agent: start status polling");
        ui.postDelayed(() -> tokenAgentPoll(gen), 300L);
        // P35：连接完成后不再抢弹浏览器；等用户点主页「打开网页」（openWeb → chooseOpen → performDoorOpen）。
    }

    /** v0.90：secret 到手后为当前 DSH URL 取一次 phone 滚动码并由 Chrome 打开 /__door/enter。 */
    private void requestDoorOpening(final int gen) {
        if (gen != tokenAgentGen) return;
        final String u = url;
        if (u == null || !isCompleteDshUrl(u)) return;
        // 注意：feed() 在解析到 URL 时已把 opened 置 true（表示 URL 已就绪），不能用它判断是否已打开。
        performDoorOpen(u, "自动路径");
    }

    /**
     * v0.2.1 首开门公开链路探针：从 App/手机同一网络访问 3300 的公网入口，
     * 无码 GET / 正常应返回 403 且 body 含 DOOR_DENIED（dsh_door 活着）。
     * rebuildHost 后 up.sh 只测了沙箱内 127.0.0.1:3300；公网入口刚重建的瞬间可能还不可用，
     * 若此时马上 ACTION_VIEW 会得到 404 页。等公网也答 DOOR_DENIED 再取码/开门。
     */
    private static final int P35_FRONT_UNKNOWN = 0, P35_FRONT_DOOR = 1, P35_FRONT_DIRECT_DSH = 2;

    /**
     * 公网 3300 的当前模式（从 App/手机同网络）：
     * - 403 + DOOR_DENIED：dsh_door 在前门，需要取码走 /__door/enter；
     * - 401（DSH 的 "Connect to this Host" 登录页）或 200（bypass/Authenticated）：
     *   dsh_door 的原始 TCP pipe 被 Caddy 复用成已认证的上游 keepalive 连接，后续请求被绕过门禁
     *   直通 DSH/relay，才出现无码 / 401/200、/__door/enter 404 且 dsh_door 无日志。
     *   云侧根治：两个 dsh_door 实例都带 DSH_DOOR_FORCE_CLOSE_HTTP=1；App 的兜底是此时不取门码，
     *   直接打开目标 URL（云 DSH 用带 token 的 URL，本地 DSH 用 / 依赖 Chrome 已有 cookie）。
     */
    private static int probeFrontMode(String targetUrl) {
        HttpURLConnection c = null;
        try {
            Uri tu = Uri.parse(targetUrl);
            String probe = tu.getScheme() + "://" + tu.getEncodedAuthority() + "/";
            c = (HttpURLConnection) new URL(probe).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setUseCaches(false);
            c.setConnectTimeout(3000);
            c.setReadTimeout(4000);
            c.setRequestMethod("GET");
            c.setRequestProperty("Cache-Control", "no-cache");
            c.setRequestProperty("Connection", "close");
            int code = c.getResponseCode();
            if (code == 401 || code == 200) return P35_FRONT_DIRECT_DSH;
            if (code != 403) return P35_FRONT_UNKNOWN;
            InputStream es = c.getErrorStream();
            if (es == null) return P35_FRONT_UNKNOWN;
            BufferedReader br = new BufferedReader(new InputStreamReader(es, StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null && sb.length() < 800) sb.append(line);
            br.close();
            return sb.indexOf("DOOR_DENIED") >= 0 ? P35_FRONT_DOOR : P35_FRONT_UNKNOWN;
        } catch (Throwable ignored) {
            return P35_FRONT_UNKNOWN;
        } finally {
            if (c != null) { try { c.disconnect(); } catch (Throwable ignored) {} }
        }
    }

    /**
     * v0.90：GET 3400 /__token/door/code?client=phone（带 X-Token-Agent-Secret）→
     * ACTION_VIEW https://3300-.../__door/enter?client=phone&code=<>&next=<urlenc(/?token=...)> 
     * door 验码 → 302 + Set-Cookie dsh_door=phone:<code>，之后浏览器自动带 cookie。
     */
    private void performDoorOpen(final String targetUrl, final String why) {
        final String secret = tokenAgentSecret;
        final String base = tokenAgentBase;
        if (secret == null || secret.isEmpty() || base == null || base.isEmpty()) {
            log("[door] 还没有 token-agent secret，无法取码；等待 secret 后再开");
            return;
        }
        final int gen = tokenAgentGen;
        new Thread(() -> {
            try {
                p35OpenTiming("performDoorOpen thread start（probeFrontMode 前）");
                // v0.2.1 首开门：up.sh 的 __UP_READY__ 只代表沙箱内部 127.0.0.1:3300 就绪；
                // rebuildHost 后公网 3300 入口可能还要一会儿才路由到新沙箱。以手机同网络的
                // 公网探针（无码 GET / → 403 且 DOOR_DENIED）通过后才取码，避免首开 404。
                long readyStart = System.currentTimeMillis();
                int probes = 0;
                boolean publicReady = false;
                boolean directDshMode = false;
                long probeT0 = SystemClock.elapsedRealtime();
                while (System.currentTimeMillis() - readyStart < 90000L) {
                    if (gen != tokenAgentGen) return;
                    probes++;
                    int frontMode = probeFrontMode(targetUrl);
                    if (frontMode == P35_FRONT_DOOR) { publicReady = true; break; }
                    if (frontMode == P35_FRONT_DIRECT_DSH) { directDshMode = true; break; }
                    if (probes == 1 || probes % 10 == 0) log("[door] 等公网 3300 就绪（无码应 403 DOOR_DENIED）probe=" + probes + " waited=" + (System.currentTimeMillis() - readyStart) + "ms");
                    try { Thread.sleep(700L); } catch (InterruptedException ie) { return; }
                }
                p35OpenTiming("probeFrontMode 结束 probes=" + probes + " mode=" + (publicReady ? "DOOR" : (directDshMode ? "DIRECT_DSH" : "UNKNOWN")) + " took=" + (SystemClock.elapsedRealtime() - probeT0) + "ms");
                if (gen != tokenAgentGen) return;
                if (directDshMode) {
                    // 平台把 3300 直连到 DSH 时，/__door/enter 是 DSH 的 404（空 body），不是门禁拒绝。
                    // 此时不要再取 door code；直接用带 token 的 DSH URL，由 DSH 自己换 auth cookie。
                    log("[door] 公网 3300 为 DSH direct 模式（/ →401 Connect to this Host），跳过 door，直接打开带 token 的 DSH URL");
                    p35OpenTiming("direct 兜底：直接打开带 token URL → p35OpenUrl");
                    ui.post(() -> {
                        if (gen != tokenAgentGen) return;
                        setDisplayedUrl(targetUrl);
                        p35OpenUrl(targetUrl, why + "-direct");
                    });
                    return;
                }
                if (!publicReady) throw new Exception("公网 3300 门禁未就绪（90s 超时）");
                if (probes > 1) log("[door] 公网 3300 门禁已就绪 probes=" + probes + " waited=" + (System.currentTimeMillis() - readyStart) + "ms → 取码");
                long codeT0 = SystemClock.elapsedRealtime();
                JSONObject r = DshTokenAgent.doorCode(base, secret);
                p35OpenTiming("DshTokenAgent.doorCode 返回 counter=" + r.optInt("counter", -1) + " took=" + (SystemClock.elapsedRealtime() - codeT0) + "ms");
                final String code = r.optString("code", "");
                final int counter = r.optInt("counter", -1);
                if (code.isEmpty()) throw new Exception("door code 为空");
                Uri tu = Uri.parse(targetUrl);
                long cb = System.currentTimeMillis();
                String nextPath = Variant.NOTOKEN ? "/" : (tu.getEncodedPath() == null || tu.getEncodedPath().isEmpty() ? "/" : tu.getEncodedPath());
                if (!Variant.NOTOKEN && tu.getEncodedQuery() != null) nextPath += "?" + tu.getEncodedQuery();
                nextPath += (nextPath.contains("?") ? "&" : "?") + "_cb=" + cb;
                String origin = tu.getScheme() + "://" + tu.getEncodedAuthority();
                final String enter = origin + "/__door/enter?client=phone&code=" + Uri.encode(code) + "&next=" + Uri.encode(nextPath) + "&_cb=" + cb;
                log("[door] 取码成功 counter=" + counter + " codeLen=" + code.length() + " → /__door/enter（client=phone）");
                p35OpenTiming("door enter URL 已拼好 → p35OpenUrl（将 ACTION_VIEW）");
                ui.post(() -> {
                    if (gen != tokenAgentGen) return;
                    log("[door] 前门链接已取到（" + why + "），按设置打开方式打开 DSH");
                    setDisplayedUrl(enter);
                    p35OpenUrl(enter, why);
                });
            } catch (Throwable e) {
                log("[door] 取码/打开失败: " + e.getMessage());
                ui.post(() -> Toast.makeText(MainActivity.this, "前门取码失败: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }, "claws-door").start();
    }

    private void tokenAgentPoll(final int gen) {
        if (gen != tokenAgentGen) return;
        final String base = tokenAgentBase;
        final String secret = tokenAgentSecret;
        if (base.isEmpty() || secret.isEmpty()) return;
        new Thread(() -> {
            Throwable err = null;
            JSONObject st = null;
            try { st = DshTokenAgent.status(base, secret); }
            catch (Throwable t) { err = t; }
            final Throwable ferr = err;
            final JSONObject fst = st;
            if (gen == tokenAgentGen) {
                if (ferr != null) {
                    agentStatusFails++;
                    if (agentStatusFails == 1 || agentStatusFails % 10 == 0) log("[token] /__token/status 失败: " + ferr.getMessage());
                } else {
                    agentStatusFails = 0;
                    try { synchronized (agentHandleLock) { handleAgentStatus(gen, fst); } } catch (Throwable t) { log("[token] handle status error: " + t); }
                }
            }
            ui.postDelayed(() -> tokenAgentPoll(gen), 2000L);
        }, "claws-token-status").start();
    }

    /** 云端 /status 的处理（后台线程；TokenKeeper 线程安全，log() 自己 post 到 UI）。 */
    private void handleAgentStatus(int gen, JSONObject st) {
        if (gen != tokenAgentGen || st == null) return;
        String state = st.optString("state", "");
        boolean hasKey = st.optBoolean("hasKey", false);
        String keyFp = st.optString("keyFp", "");
        long epoch = st.optLong("reportEpoch", 0);
        double spent = st.optDouble("spentCny", 0d);
        double threshold = st.optDouble("reportThreshold", 0.8d);
        String reason = st.optString("reason", "");
        if (!state.equals(lastAgentState)) {
            log("[token] /__token/status state=" + state + " hasKey=" + hasKey + " keyFp=" + keyFp + " epoch=" + epoch
                    + " spentCny=" + fmt2(spent) + " threshold=" + threshold + " reason=" + reason);
            lastAgentState = state;
        }
        if (epoch != lastAgentEpoch) {
            log("[token] reportEpoch " + lastAgentEpoch + " → " + epoch + "（state=" + state + " reason=" + reason + "）");
            lastAgentEpoch = epoch;
        }
        TokenKeeper tk = TokenKeeper.get(this);
        List<TokenKeeper.Record> snap = tk.snapshot();
        for (TokenKeeper.Record r : snap) {
            if (!r.isDeleted() && !keyFp.isEmpty() && keyFp.equals(r.keyFp) && Math.abs(r.spentCny - spent) > 0.0005) {
                tk.reportSpend(r.id, spent);
            }
        }
        if ("ACTIVE".equals(state)) {
            maybePlatformAudit();
            return;
        }
        if ("REPORTED".equals(state) || "WAITING_KEY".equals(state)) {
            if ("REPORTED".equals(state) && !keyFp.isEmpty()) {
                snap = tk.snapshot();
                for (TokenKeeper.Record r : snap) {
                    if (r.isActive() && keyFp.equals(r.keyFp)) {
                        tk.markRetired(r.id, "云端回报 " + reason + "（¥" + fmt2(spent) + "/阈值 " + threshold + "），已换新钥；等平台用量 >¥1.1 删除");
                        log("[token] 云端回报 " + fmt2(spent) + "（阈值 " + threshold + "）：收下旧钥 masked=" + r.masked + " fp=" + keyFp);
                    }
                }
            }
            snap = tk.snapshot();
            TokenKeeper.Record cand = null;
            for (TokenKeeper.Record r : snap) {
                if (r.isActive() && !r.rawKey.isEmpty() && !r.keyFp.equals(keyFp)) { cand = r; break; }
            }
            if (cand == null) {
                cand = createPlatformKeyBlocking();
                if (cand == null) { maybePlatformAudit(); promptDeepseekLoginIfNeeded(); return; }
            }
            try {
                JSONObject resp = DshTokenAgent.setKey(tokenAgentBase, tokenAgentSecret, cand.rawKey);
                log("[token] POST /__token/key → ok=" + resp.optBoolean("ok", false) + " state=" + resp.optString("state")
                        + " keyFp=" + resp.optString("keyFp") + " keySeq=" + resp.optInt("keySeq")
                        + " unchanged=" + resp.optBoolean("unchanged", false) + " newKeyMasked=" + cand.masked);
                lastAgentState = "";
                cleanupOldKeys(tk, cand.id);
            } catch (Throwable e) {
                String msg = String.valueOf(e.getMessage());
                log("[token] POST /__token/key 失败: " + msg);
                if (msg.contains("409") || msg.contains("stale_key")) {
                    tk.markRetired(cand.id, "云端拒绝：stale_key（此 key 已被云端用过）");
                }
            }
        }
        maybePlatformAudit();
    }

    /**
     * 用户新规则（2026-12-19）：每次成功发新 key 后，未删的旧 key 只保留最新 3 把（含新 key），
     * 其余按 issuedAt 从旧到新逐个 platform delete；成功后台账标 deleted 并保留原因。
     */
    private void cleanupOldKeys(TokenKeeper tk, String newestId) {
        try {
            String pt = normalizePlatformToken(prefs().getString(KEY_PLATFORM_TOKEN, ""));
            if (pt.isEmpty()) return;
            List<TokenKeeper.Record> snap = tk.snapshot();
            List<TokenKeeper.Record> alive = new ArrayList<>();
            for (TokenKeeper.Record r : snap) if (!r.isDeleted()) alive.add(r);
            if (alive.size() <= 3) return;
            java.util.Collections.sort(alive, (a, b) -> Long.compare(b.issuedAt, a.issuedAt));
            for (int i = 3; i < alive.size(); i++) {
                TokenKeeper.Record r = alive.get(i);
                if (r.id.equals(newestId)) continue;
                if (r.trackingId.isEmpty() || r.sensitiveId.isEmpty()) continue;
                try {
                    DeepSeekPlatform.deleteApiKey(pt, r.sensitiveId, r.createdAtSec, r.trackingId);
                    tk.markDeleted(r.id, TokenKeeper.REASON_CLEANUP);
                    log("[token] 旧钥清理：活跃>3 → 已 delete masked=" + r.masked + " name=" + r.name);
                } catch (Throwable e) {
                    log("[token] 旧钥清理 delete 失败 masked=" + r.masked + ": " + e.getMessage());
                }
            }
        } catch (Throwable t) {
            log("[token] 旧钥清理异常: " + t);
        }
    }

    /** 建一把新的 platform API key 并登记台账；没有 platform token / 失败返回 null（下轮再试）。 */
    private TokenKeeper.Record createPlatformKeyBlocking() {
        String pt = prefs().getString(KEY_PLATFORM_TOKEN, "");
        pt = normalizePlatformToken(pt);
        if (pt.isEmpty()) {
            if (!"no_platform_token".equals(lastPlatformErr))
                log("[token] 需要新 key，但没有填 platform token（在主界面粘贴 platform.deepseek.com 的 userToken 后重新连接）");
            lastPlatformErr = "no_platform_token";
            return null;
        }
        try {
            String name = "cdsh-" + Long.toString(System.currentTimeMillis(), 36);
            String projectId = null;
            try { projectId = DeepSeekPlatform.getDefaultProjectId(pt); }
            catch (Throwable t) { log("[token] project/list 失败（继续不带 project_id 试）: " + t.getMessage()); }
            JSONObject ak = DeepSeekPlatform.createApiKey(pt, name, projectId);
            String raw = ak.optString("sensitive_id", "");
            if (raw.isEmpty()) raw = ak.optString("key", "");
            if (raw.isEmpty()) throw new Exception("create api_key 响应没有 sensitive_id");
            long createdAt = ak.optLong("created_at", System.currentTimeMillis() / 1000);
            String tid = ak.optString("tracking_id", "");
            String fp = DshTokenAgent.fingerprint(raw);
            TokenKeeper.Record rec = TokenKeeper.get(this).allocateKey(raw, name, fp, tid, raw, createdAt);
            log("[token] 已创建新 platform key name=" + name + " masked=" + rec.masked + " fp=" + fp + " createdAt=" + createdAt);
            lastPlatformErr = "";
            return rec;
        } catch (Throwable e) {
            String msg = String.valueOf(e.getMessage());
            if (!msg.equals(lastPlatformErr)) log("[token] 创建 platform key 失败: " + msg);
            lastPlatformErr = msg;
            return null;
        }
    }

    /** 本地硬闸：每 ~15s 用 platform token 查每把未删 key 的 CNY 用量，>¥1.1 → edit_api_keys delete → 台账 deleted。 */
    private void maybePlatformAudit() {
        long now = System.currentTimeMillis();
        if (platformBusy) return;
        if (now - lastUsageAuditMs < 15000L) return;
        String pt = normalizePlatformToken(prefs().getString(KEY_PLATFORM_TOKEN, ""));
        if (pt.isEmpty()) return;
        platformBusy = true;
        lastUsageAuditMs = now;
        final String token = pt;
        final long nowSec = now / 1000L;
        new Thread(() -> {
            try {
                List<TokenKeeper.Record> snap = TokenKeeper.get(this).snapshot();
                for (TokenKeeper.Record r : snap) {
                    if (r.isDeleted() || r.trackingId.isEmpty()) continue;
                    try {
                        long start = r.createdAtSec > 0 ? r.createdAtSec - 2 : (r.issuedAt / 1000 - 5);
                        double spent = DeepSeekPlatform.usageCostCny(token, r.trackingId, start, nowSec);
                        if (spent > TokenKeeper.COST_LIMIT_CNY) {
                            try {
                                DeepSeekPlatform.deleteApiKey(token, r.sensitiveId, r.createdAtSec, r.trackingId);
                                log("[token] platform usage ¥" + fmt2(spent) + " > ¥1.1 → 已 delete masked=" + r.masked);
                                TokenKeeper.get(this).reportSpend(r.id, spent);
                            } catch (Throwable e) {
                                log("[token] 删除超限 key 失败 masked=" + r.masked + ": " + e.getMessage());
                            }
                        } else if (spent > 0) {
                            boolean ch = TokenKeeper.get(this).reportSpend(r.id, spent);
                            if (ch) log("[token] platform usage masked=" + r.masked + " ¥" + fmt2(spent) + " / ¥1.1");
                        }
                    } catch (Throwable e) {
                        String msg = String.valueOf(e.getMessage());
                        if (!msg.equals(lastPlatformErr)) log("[token] usage 查询失败 masked=" + r.masked + ": " + msg);
                        lastPlatformErr = msg;
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                platformBusy = false;
            }
        }, "claws-usage-audit").start();
    }

    // ══════════════════════════════════════════════════════════════════
    // 日志上报（v0.83）：关键步骤 + [data]/[auto] 整行 POST 到局域网小站
    // ══════════════════════════════════════════════════════════════════

    /** 每次 POST 的 body 头都带版本号。 */
    private String versionLabel() {
        try {
            android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            return "CloudDSH v" + pi.versionName + " (" + pi.versionCode + ")";
        } catch (Throwable t) {
            return "CloudDSH v?";
        }
    }

    private String logEndpoint() {
        try {
            String v = prefs().getString(KEY_LOG_URL, "");
            if (v != null && !v.trim().isEmpty()) return v.trim();
        } catch (Throwable ignored) {}
        return DEFAULT_LOG_URL;
    }

    /** 每次 beginConnect 清空当前流程转录（自动打开后整份快照与流式队列都从这里来）。 */
    private void startFlowTranscript() {
        synchronized (flowLock) {
            flowTranscript.setLength(0);
            flowTranscript.append("=== flow start ").append(versionLabel()).append(" t=").append(System.currentTimeMillis()).append(" ===\n");
        }
    }

    private void appendFlowTranscript(String s) {
        try {
            synchronized (flowLock) {
                flowTranscript.append(s).append('\n');
                if (flowTranscript.length() > 200000) flowTranscript.delete(0, flowTranscript.length() - 120000);
            }
        } catch (Throwable ignored) {}
    }

    /** 一行日志排进上传队列；队列非空且没有上传线程时起一条后台线程。失败全吞，不影响主流程。 */
    private void enqueueUpload(String line) {
        try {
            synchronized (uploadLock) {
                uploadQueue.append(line).append('\n');
                if (uploadWorkerOn) return;
                uploadWorkerOn = true;
            }
            Thread t = new Thread(this::uploadLoop, "claws-log-up");
            t.setDaemon(true);
            t.start();
        } catch (Throwable ignored) {}
    }

    private void uploadLoop() {
        while (true) {
            try { Thread.sleep(600L); } catch (InterruptedException e) { synchronized (uploadLock) { uploadWorkerOn = false; } return; }
            String batch;
            synchronized (uploadLock) {
                if (uploadQueue.length() == 0) { uploadWorkerOn = false; return; }
                batch = uploadQueue.toString();
                uploadQueue.setLength(0);
            }
            String head = "=== " + versionLabel() + " t=" + System.currentTimeMillis() + " ===\n";
            postPlainText(logEndpoint(), head + batch);
        }
    }

    /** 自动打开后单独整份 POST 一次本流程转录（关键步骤、[data]/[auto] 整行、raw/clean URL 原文都在里面）。 */
    private void uploadFlowSnapshot(final String stage) {
        final String snapshot;
        synchronized (flowLock) { snapshot = flowTranscript.toString(); }
        if (snapshot.isEmpty()) return;
        Thread t = new Thread(() -> postPlainText(logEndpoint(),
                "=== " + versionLabel() + " snapshot(" + stage + ") t=" + System.currentTimeMillis() + " ===\n" + snapshot),
                "claws-log-snap");
        t.setDaemon(true);
        t.start();
    }

    /** 纯文本 POST 到日志小站；超时短、全 catch（后台线程调用）。 */
    private int postPlainText(String endpoint, String body) {
        HttpURLConnection c = null;
        int code = -1;
        try {
            byte[] data = body.getBytes(StandardCharsets.UTF_8);
            c = (HttpURLConnection) new URL(endpoint).openConnection();
            c.setConnectTimeout(3000);
            c.setReadTimeout(4000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "text/plain; charset=utf-8");
            c.setFixedLengthStreamingMode(data.length);
            OutputStream os = c.getOutputStream();
            try { os.write(data); } finally { try { os.close(); } catch (Throwable ignored) {} }
            code = c.getResponseCode();
            if (code < 200 || code >= 300) android.util.Log.w(TAG, "[upload] HTTP " + code + " bytes=" + data.length + " endpoint=" + endpoint);
        } catch (Throwable t) {
            try { android.util.Log.w(TAG, "[upload] 失败（不影响主流程）: " + t); } catch (Throwable ignored) {}
        } finally {
            if (c != null) { try { c.disconnect(); } catch (Throwable ignored) {} }
        }
        return code;
    }

    // ══════════════════════════════════════════════════════════════════
    // 二、Token 分配列表渲染 + 倒计时
    // ══════════════════════════════════════════════════════════════════

    private final BroadcastReceiver tokenReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (onTokenScreen) renderTokens();
        }
    };

    private final Runnable countdownTicker = new Runnable() {
        @Override public void run() {
            if (!onTokenScreen) return;
            updateCountdowns();
            ui.postDelayed(this, 1000);
        }
    };

    private void renderTokens() {
        if (tokenList == null) return;
        List<TokenKeeper.Record> list;
        try { list = TokenKeeper.get(this).snapshot(); } catch (Throwable t) { list = new ArrayList<>(); }
        tokenRows.clear();
        tokenList.removeAllViews();
        tokenCount.setText("共 " + list.size() + " 条");
        if (list.isEmpty()) {
            LinearLayout empty = new LinearLayout(this);
            empty.setOrientation(LinearLayout.VERTICAL);
            empty.setGravity(Gravity.CENTER_HORIZONTAL);
            empty.setBackground(round(C_CARD, C_CARD_STROKE, 18f));
            empty.setPadding(dp(20), dp(56), dp(20), dp(56));
            TextView icon = text("◇", 30, C_DIM, Typeface.NORMAL);
            icon.setGravity(Gravity.CENTER);
            empty.addView(icon, new LinearLayout.LayoutParams(MATCH, WRAP));
            TextView t1 = text("暂无已分配的 Token", 15, 0xFF64748B, Typeface.BOLD);
            t1.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams l1 = new LinearLayout.LayoutParams(MATCH, WRAP);
            l1.topMargin = dp(10);
            empty.addView(t1, l1);
            TextView t2 = text("连接成功后，新分配的 Token 会显示在这里", 12, C_DIM, Typeface.NORMAL);
            t2.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams l2 = new LinearLayout.LayoutParams(MATCH, WRAP);
            l2.topMargin = dp(6);
            empty.addView(t2, l2);
            tokenList.addView(empty, new LinearLayout.LayoutParams(MATCH, WRAP));
            return;
        }
        long now = System.currentTimeMillis();
        for (TokenKeeper.Record r : list) tokenList.addView(buildTokenRow(r, now));
    }

    private View buildTokenRow(final TokenKeeper.Record r, long now) {
        boolean active = r.isActive();
        boolean retired = "retired".equals(r.state);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(round(C_CARD, active ? 0xFF93C5FD : C_CARD_STROKE, 16f));
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(MATCH, WRAP);
        clp.bottomMargin = dp(10);
        card.setLayoutParams(clp);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        card.addView(top, new LinearLayout.LayoutParams(MATCH, WRAP));

        // 「已分配Token SK-…****」：尾部一律星号隐藏
        TextView main = text("已分配Token " + r.masked, 15, (active || retired) ? C_TEXT : 0xFF94A3B8, Typeface.BOLD);
        if (!active && !retired) main.setPaintFlags(main.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
        top.addView(main, lp(0, WRAP, 1f));

        if (active || retired) {
            TextView pill = text(active ? "有效" : "已轮换", 11, active ? C_GREEN : C_MUTED, Typeface.BOLD);
            pill.setPadding(dp(8), dp(3), dp(8), dp(3));
            pill.setBackground(round(active ? Color.argb(0x22, 0x22, 0xC5, 0x5E) : 0xFFF1F5F9,
                    active ? Color.argb(0x55, 0x22, 0xC5, 0x5E) : 0xFFCBD5E1, 20f));
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(WRAP, WRAP);
            plp.leftMargin = dp(8);
            top.addView(pill, plp);
            // v0.94 修正：删除按钮放在原来「已轮换」标签的位置（同一行，标签因此左移）。
            if (retired) {
                TextView delBtn = text("删除", 12, C_RED, Typeface.BOLD);
                delBtn.setGravity(Gravity.CENTER);
                delBtn.setPadding(dp(10), dp(5), dp(10), dp(5));
                delBtn.setBackground(round(0xFFFFF1F2, 0xFFFECACA, 12f));
                LinearLayout.LayoutParams delLp = new LinearLayout.LayoutParams(WRAP, WRAP);
                delLp.leftMargin = dp(6);
                top.addView(delBtn, delLp);
                delBtn.setOnClickListener(v -> manualDeleteRetired(r));
            }

            TextView countdown = text("", 12, C_MUTED, Typeface.NORMAL);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(MATCH, WRAP);
            dlp.topMargin = dp(6);
            card.addView(countdown, dlp);
            TokenRowView rv = new TokenRowView();
            rv.id = r.id;
            rv.issuedAt = r.issuedAt;
            rv.spentCny = r.spentCny;
            rv.countdown = countdown;
            tokenRows.add(rv);
            countdown.setText("已用 ¥" + fmt2(r.spentCny) + "（> ¥1.1 删除）");
        } else {
            LinearLayout sec = new LinearLayout(this);
            sec.setOrientation(LinearLayout.HORIZONTAL);
            sec.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(MATCH, WRAP);
            slp.topMargin = dp(8);
            card.addView(sec, slp);

            TextView del = text("删除", 12, C_RED, Typeface.BOLD);
            del.setPadding(dp(8), dp(3), dp(8), dp(3));
            del.setBackground(round(Color.argb(0x26, 0xEF, 0x44, 0x44), Color.argb(0x66, 0xEF, 0x44, 0x44), 20f));
            sec.addView(del, new LinearLayout.LayoutParams(WRAP, WRAP));

            TextView reason = text("原因：" + (r.reason == null ? "" : r.reason), 12, 0xFFB91C1C, Typeface.NORMAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(WRAP, WRAP);
            rlp.leftMargin = dp(8);
            sec.addView(reason, rlp);
        }
        return card;
    }

    private static String formatRemain(long ms) {
        long sec = Math.max(0L, (ms + 999L) / 1000L);
        return String.format(Locale.ROOT, "%02d:%02d", sec / 60L, sec % 60L);
    }

    private void updateCountdowns() {
        long now = System.currentTimeMillis();
        for (TokenRowView rv : tokenRows) {
            if (rv.countdown == null) continue;
            rv.countdown.setText("已用 ¥" + fmt2(rv.spentCny) + "（> ¥1.1 删除）");
        }
    }

    @Override protected void onStart() {
        super.onStart();
        if (!receiverOn) {
            try {
                registerReceiver(tokenReceiver, new IntentFilter(TokenKeeper.ACTION_CHANGED));
                receiverOn = true;
            } catch (Throwable ignored) {}
        }
        if (onTokenScreen) {
            ui.removeCallbacks(countdownTicker);
            ui.postDelayed(countdownTicker, 1000);
        }
    }

    @Override protected void onStop() {
        ui.removeCallbacks(countdownTicker);
        if (receiverOn) {
            try { unregisterReceiver(tokenReceiver); } catch (Throwable ignored) {}
            receiverOn = false;
        }
        super.onStop();
    }

    @Override public void onBackPressed() {
        if (currentScreen != SCR_HOME) {
            if (onTokenScreen) cancelRefreshIfAny();
            // P35：设置的两级导航——Token 分配返回到设置，其余子页（设置本身）回主页。
            if (currentScreen == SCR_KEYS) showScreen(SCR_SETTINGS); else showHomeScreen();
            return;
        }
        if (loginWeb != null) {
            android.webkit.WebView w = loginWeb;
            loginWeb = null;
            try { w.destroy(); } catch (Throwable ignored) {}
            showHomeScreen();
            return;
        }
        super.onBackPressed();
    }

    // ══════════════════════════════════════════════════════════════════
    // 三、原有连接逻辑（尽量原样保留，只加步骤状态、重连代次与保活）
    // ══════════════════════════════════════════════════════════════════

    /** 点「连接」：仅 UI 线程调用。重置流程 → 前台保活 → 后台线程 connect()。 */
    private void beginConnect() { beginConnect(false); }

    /** @param fromSelfHeal true=rebuild 成功后的自动续连，清空 selfHealAttempts 会无限 rebuild，所以保留上一轮的尝试计数。 */
    private void beginConnect(boolean fromSelfHeal) {
        if (connecting || urlReady) return;
        if (p35CloudFreeze()) log("[safety] 云主机保护窗口(12/24-25)：允许连接/读/查；禁 rebuildHost，connect 将跳过 up.sh 只读 token");
        long p35tn = SystemClock.elapsedRealtime();
        if (!fromSelfHeal || p35ConnectT0 <= 0L) p35ConnectT0 = p35tn;
        p35ConnectLastT = p35tn;
        log("[timing] START beginConnect fromSelfHeal=" + fromSelfHeal + " version=" + versionLabel());
        if (!fromSelfHeal) { selfHealing = false; selfHealAttempts = 0; hostHealEligible = false; }
        p35DeepseekPromptBusy = false;
        p35DeepseekDeclined = false;
        String tk = tokenBox.getText().toString().trim();
        prefs().edit().putString(KEY_TOKEN, tk).apply();
        try {
            if (logBox != null) {
                String ep = logBox.getText().toString().trim();
                prefs().edit().putString(KEY_LOG_URL, ep.isEmpty() ? DEFAULT_LOG_URL : ep).apply();
            }
            if (platformTokenBox != null) {
                prefs().edit().putString(KEY_PLATFORM_TOKEN, platformTokenBox.getText().toString().trim()).apply();
            }
            if (loginPhoneBox != null) {
                String ph = loginPhoneBox.getText().toString().trim();
                if (!ph.isEmpty()) prefs().edit().putString(KEY_LOGIN_PHONE, ph).apply();
            }
        } catch (Throwable ignored) {}
        startFlowTranscript();
        log("[flow] beginConnect " + versionLabel() + " endpoint=" + logEndpoint());
        setDisplayedUrl(null);
        if (tk.isEmpty()) {
            log("[auth] 没有 clawsgo_token → 请登录 ClawsGo");
            promptClawsgoLogin("尚未登录或登录已失效，请先登录 ClawsGo。");
            return;
        }
        activeToken = tk;

        connSeq++;
        pollGen++;
        tokenAgentGen++;
        awaitingAgentSecret = false;
        tokenAgentSecret = "";
        lastAgentState = "";
        lastAgentEpoch = -1;
        agentStatusFails = 0;
        connecting = true;
        urlReady = false;
        opened = false;
        wsConnected = false;
        refreshing = false;
        upSent = false;
        upRetried = false;
        polling = false;
        pollCount = 0;
        awaitingUpReady = false;
        upReady = false;
        upStartedAt = 0L;
        upWaitTicks = 0;
        synchronized (outBuf) { outBuf.setLength(0); }
        url = null;
        hostId = null;
        ticket = null;
        directUrl = null;
        direct = false;
        WebSocket old = ws;
        ws = null;
        if (old != null) { try { old.close(1000, "reconnect"); } catch (Throwable ignored) {} }

        ensureNotificationPermission();
        startKeepAlive();
        showMainScreen();
        for (int i = 0; i < ST_COUNT; i++) setStep(i, ST_PENDING, "");
        setStep(0, ST_RUNNING, "正在获取团队与主机信息…");
        updateGoButton();
        new Thread(this::connect, "claws-connect").start();
        p35Timing("beginConnect → connect thread launched");
    }

    /**
     * 2026-12-24/25 用户令：云主机保护窗口。绝对不许重启云主机 / 调 rebuildHost、createHost、deleteHost、admin*；
     * 可以连接、读、查。窗口内 App 禁用 48h 自愈 rebuildHost，并跳过会重启云侧服务的 `bash ~/up.sh`（只读 token）。
     */
    private static boolean p35CloudFreeze() {
        try {
            Calendar c = Calendar.getInstance();
            return c.get(Calendar.YEAR) == 2026 && c.get(Calendar.MONTH) == Calendar.DECEMBER
                    && (c.get(Calendar.DAY_OF_MONTH) == 24 || c.get(Calendar.DAY_OF_MONTH) == 25);
        } catch (Throwable t) { return false; }
    }

    /** 失败收尾（仅 UI 线程）：当前进行中的那一步标失败，按钮恢复为「连接」。 */
    private void failFlow(String detail) {
        log("[fail] " + detail);
        if (selfHealing) return;
        if (startHostSelfHeal(detail)) return;
        connecting = false;
        polling = false;
        for (int i = 0; i < ST_COUNT; i++) {
            if (stepState[i] == ST_RUNNING) {
                setStep(i, ST_FAILED, detail);
                break;
            }
        }
        updateGoButton();
    }

    /**
     * v0.2.0：连接失败（502/超时/终端连不上/up.sh 超时）时自动自愈：
     * ClawsGO rebuildHost → 等 getHostStatus.engine.state=active → 重新走完整 connect
     * （connect 会自动 createTerminalTicket → terminal WS → bash ~/up.sh → 取新 door code → 打开 DSH）。
     * 一次连接尝试最多自动 rebuild 一次；成功打开 DSH 后 onDshUrlReady 清零计数。
     */
    private boolean startHostSelfHeal(String why) {
        if (p35CloudFreeze()) {
            log("[safety] 云主机保护窗口(12/24-25)：禁止 rebuildHost 自愈，已拦截（" + why + "）");
            return false;
        }
        if (selfHealing || selfHealAttempts >= 1) return false;
        if (!hostHealEligible) return false;
        final String hid = hostId;
        if (hid == null || hid.isEmpty()) return false;
        selfHealAttempts++;
        selfHealing = true;
        connecting = false;
        polling = false;
        urlReady = false;
        opened = false;
        if (refreshing) { refreshing = false; pollGen++; }
        final int mySeq = connSeq;
        log("[heal] 云主机不可达（" + why + "）→ 调 ClawsGO rebuildHost hostId=" + hid);
        setStep(0, ST_RUNNING, "云主机不可达，正在自愈：重建云主机…");
        setStep(1, ST_PENDING, "");
        setStep(2, ST_PENDING, "");
        updateGoButton();
        new Thread(() -> runHostSelfHeal(mySeq, hid, why), "claws-host-heal").start();
        return true;
    }

    private void runHostSelfHeal(final int seq, final String hid, final String why) {
        try {
            if (p35CloudFreeze()) {
                log("[safety] 云主机保护窗口(12/24-25)：runHostSelfHeal 拒绝调用 rebuildHost");
                return;
            }
            log("[heal] 调用 rebuildHost（最长等 5 分钟）…");
            JSONObject rb = rpc("rebuildHost", new JSONObject().put("hostId", hid), 300000);
            data(rb);
            log("[heal] rebuildHost 已返回 ok；开始轮询 getHostStatus 等 engine active");
            ui.post(() -> { if (seq == connSeq) setStepDetail(0, "已调用 rebuildHost，等待引擎 active…"); });
            boolean active = false;
            String lastEngine = "";
            long started = System.currentTimeMillis();
            while (seq == connSeq && System.currentTimeMillis() - started < 240000L) {
                try {
                    JSONObject st = data(rpc("getHostStatus", new JSONObject().put("hostId", hid)));
                    JSONObject eng = st.optJSONObject("engine");
                    lastEngine = eng == null ? "(null)" : eng.optString("state", "");
                    if ("active".equals(lastEngine)) { active = true; break; }
                } catch (Throwable e) {
                    log("[heal] getHostStatus 轮询异常: " + e.getMessage());
                }
                Thread.sleep(2000);
            }
            if (seq != connSeq) { log("[heal] 期间已有新连接操作，放弃本次自愈"); return; }
            if (!active) {
                final String le = lastEngine;
                log("[heal] 等待 engine active 超时（last=" + le + "）");
                ui.post(() -> { if (seq == connSeq) { selfHealing = false; failFlow("云主机自愈超时（engine=" + le + "）"); } });
                return;
            }
            log("[heal] engine=active → 自动重新连接（terminal WS → ~/up.sh → 新 door code → 打开 DSH）");
            ui.post(() -> {
                if (seq != connSeq) return;
                selfHealing = false;
                beginConnect(true);
            });
        } catch (Throwable t) {
            log("[heal] rebuildHost/等待失败: " + t);
            if (seq == connSeq) ui.post(() -> { selfHealing = false; failFlow("云主机自愈失败: " + t.getMessage()); });
        }
    }

    /** 发 `bash ~/up.sh`；看到终端输出 __UP_READY__ 前不读 /tmp/dsh_token.txt（v0.2.1 首开门）。 */
    private synchronized void startUp() {
        if (opened || upSent) return;
        upSent = true; upRetried = false; polling = true; pollCount = 0;
        if (p35CloudFreeze()) {
            // 用户令 12/24-25：不许重启云侧/调 rebuildHost。up.sh 会重启 token_agent/dsh_door/dsh 等，跳过它，只读已有 token。
            upRetried = true;
            awaitingUpReady = false; upReady = true; upStartedAt = 0L; upWaitTicks = 0;
            synchronized (outBuf) { outBuf.setLength(0); }
            log("[safety] 云主机保护窗口(12/24-25)：跳过 bash ~/up.sh（会重启云侧服务），改为只读 cat /tmp/dsh_token.txt");
            p35Timing("startUp: FROZEN → 只读 cat /tmp/dsh_token.txt（未执行 up.sh）");
            sendInput("cat /tmp/dsh_token.txt\n");
            schedulePoll(2000);
            return;
        }
        awaitingUpReady = true; upReady = false; upStartedAt = System.currentTimeMillis(); upWaitTicks = 0;
        log("[up] send bash ~/up.sh（等 __UP_READY__ 后才读 token）");
        p35Timing("startUp → send bash up.sh");
        sendInput("bash ~/up.sh\n");
        schedulePoll(700);
    }

    /** 收到输出时若还没起 up.sh 且看到 shell 提示符（$ / # 结尾）就立刻发。 */
    private void maybeStartUpOnPrompt(String s) {
        if (opened || upSent) return;
        String t = s.replace("\r", "").replace("\u001b", "");
        if (t.endsWith("$ ") || t.endsWith("# ") || t.endsWith("$") || t.endsWith("#") || t.contains("\n$ ") || t.contains("\n# ")) startUp();
    }

    private void schedulePoll(long delayMs) {
        final int gen = pollGen;
        ui.postDelayed(() -> { if (gen == pollGen) pollOnce(); }, delayMs);
    }

    /** 轮询 /tmp/dsh_token.txt：每 2s 一次，上限 60 次；60 次没出就重发一次 up.sh 再 poll。日志压缩。 */
    private void pollOnce() {
        if (opened || ws == null) return;
        if (!connecting && !polling) return; // 已失败/已取消的流程不再发命令
        if (refreshing && pollCount >= REFRESH_MAX_POLLS) {
            // 重读 /tmp/dsh_token.txt 超时：不打开旧链接，按钮恢复可重试
            polling = false;
            log("[refresh] 读取最新 token URL 超时");
            refreshFailed("读取最新链接超时，请重试");
            return;
        }
        // v0.2.1 首开门：up.sh 要跑 patch-samesite 并重启 token_agent/dsh_door/dsh_gate（数十秒）。
        // 这段期间 /tmp/dsh_token.txt 已有旧 URL，读到也不能打开；必须等 up.sh 自己 echo 的 __UP_READY__。
        if (!refreshing && awaitingUpReady) {
            long waited = System.currentTimeMillis() - upStartedAt;
            if (waited > 150000L) {
                awaitingUpReady = false;
                polling = false;
                log("[up] 等待 __UP_READY__ 超时 " + waited + "ms");
                failFlow("up.sh 未就绪（__UP_READY__ 超时），请点击连接重试");
                return;
            }
            upWaitTicks++;
            if (upWaitTicks == 1 || upWaitTicks % 20 == 0) log("[up] waiting __UP_READY__ " + waited + "ms");
            schedulePoll(700);
            return;
        }
        if (pollCount >= 60) {
            if (p35CloudFreeze()) {
                polling = false;
                log("[safety] 保护窗口：只读读取 DSH 地址 60 次仍未得，不重发 up.sh、不自动自愈");
                failFlow("保护窗口：未获取到 DSH 地址（未执行 up.sh）");
                return;
            }
            if (!upRetried) {
                upRetried = true; pollCount = 0;
                awaitingUpReady = true; upReady = false; upStartedAt = System.currentTimeMillis(); upWaitTicks = 0;
                synchronized (outBuf) { outBuf.setLength(0); }
                log("[up] token 未出，重发 bash ~/up.sh（再次等 __UP_READY__）");
                sendInput("bash ~/up.sh\n");
                schedulePoll(700);
            } else {
                polling = false;
                log("[poll] 60 次仍无 token，停止");
                failFlow("未获取到 DSH 访问地址，请点击「连接」重试");
            }
            return;
        }
        pollCount++;
        if (pollCount == 1 || pollCount % 10 == 0) log("[poll] #" + pollCount);
        sendInput("cat /tmp/dsh_token.txt\n");
        schedulePoll(2000);
    }

    private void feed(String s) {
        final String found;
        final boolean asRefresh;
        synchronized (outBuf) {
            if (opened) return;
            outBuf.append(s);
            if (!refreshing && !upReady) {
                int mi = outBuf.indexOf("__UP_READY__");
                if (mi < 0) { if (outBuf.length() > 4000) outBuf.delete(0, outBuf.length() - 2000); return; }
                upReady = true;
                awaitingUpReady = false;
                // 丢掉 marker 之前的输出：里面可能有 up.sh 先打印的旧地址。只信 marker 之后的内容。
                outBuf.delete(0, mi + "__UP_READY__".length());
                log("[up] 看到 __UP_READY__ → 开始读取 /tmp/dsh_token.txt");
                p35Timing("saw __UP_READY__ (poll count=" + pollCount + ")");
            }
            String u = extractDshUrl(outBuf);
            if (u == null) { if (outBuf.length() > 4000) outBuf.delete(0, outBuf.length() - 2000); return; }
            // 刷新时读到什么就打开什么：文件里当前的值即使和旧 URL 相同，也是 DSH 当前有效的链接
            asRefresh = refreshing;
            opened = true;
            found = u;
            p35Timing("terminal found DSH URL (refreshing=" + asRefresh + ")");
        }
        final int gen = connSeq;
        if (asRefresh) {
            log("OPEN(fresh) " + found);
            ui.post(() -> { if (gen == connSeq && refreshing) onRefreshUrlReady(found); });
        } else {
            log("OPEN " + found);
            ui.post(() -> { if (gen == connSeq) onDshUrlReady(found); });
        }
    }

    /**
     * URL 到手（第一步、第二步完成，进入第三步）：拿到的是完整带 ?token=... 的最新 URL 后，
     * 立即自动打开浏览器（不再等用户点主界面按钮）；同时把界面切到 Token 分配页，
     * 浏览器返回后看到「打开网页端」，可再手动刷新最新 URL 重新打开。
     */
    private void onDshUrlReady(String found) {
        if (!isCompleteDshUrl(found)) {
            log("忽略不完整 URL（缺少 ?token=...），继续等待");
            return;
        }
        String cleanFound = canonicalDshUrl(found);
        if (!isCompleteDshUrl(cleanFound)) cleanFound = found;
        url = cleanFound;
        urlReady = true;
        connecting = false;
        p35Timing("onDshUrlReady: urlReady=true → UI 状态「已连接」");
        // 已成功拿到 DSH URL（第 3 步成功）→ 自愈算成功结束；下次再坏还能自动再来一轮。
        selfHealing = false;
        selfHealAttempts = 0;
        log("[data] onDshUrlReady raw url: " + describeBytes(found));
        log("[data] onDshUrlReady clean url: " + describeBytes(cleanFound) + " changed=" + !cleanFound.equals(found));
        log("[data] rawUrl原文=" + found);
        log("[data] cleanUrl原文=" + cleanFound);
        setDisplayedUrl(Variant.NOTOKEN ? bareDshUrl(cleanFound) : cleanFound);
        setStep(1, ST_DONE, "DSH 服务已启动");
        String tok = Uri.parse(cleanFound).getQueryParameter("token");
        setStep(2, ST_DONE, "DSH 已就绪，可点「打开网页」");
        log("[ready] 第 3 步就绪（token " + (tok == null ? 0 : tok.length()) + " 位），首页等待用户点「打开网页」");
        showHomeScreen();
        updateGoButton();
        if (p35LocalMode) {
            log("[p35] 云主机已连接（家中DSH 的 3500 中转前提已满足）；请再点一次「连接」进入家中DSH");
            Toast.makeText(this, "云主机已连接，请再点「连接」进入家中DSH", Toast.LENGTH_LONG).show();
        }
        // v0.90：先读 /tmp/token_agent.secret 取 3300 前门滚动码，再打开 /__door/enter（不再直接 ACTION_VIEW 裸 DSH URL → 403）。
        startTokenAgentAfterLink();
    }

    // ── 旧 APK 的路：LocalProxy(8099) + 降级 assets + pre-polyfill，在自家 WebView 里加载 ──
    private android.webkit.WebView web;
    private LocalProxy proxy;
    private static final int PROXY_PORT = 8099;

    /** 终端输出里的 URL 候选：从 https:// 到空白/引号/尖括号为止。 */
    private static final java.util.regex.Pattern URL_PATTERN = java.util.regex.Pattern.compile("https://[^\\s\"'<>]+");
    /** ANSI CSI 转义（颜色/光标控制）；防止 URL 尾部被粘上控制序列。 */
    private static final java.util.regex.Pattern ANSI_CSI_PATTERN = java.util.regex.Pattern.compile("\\x1B\\[[0-9;?]*[ -/]*[@-~]");

    /** 清掉终端转义与尾部装饰字符，保留完整 URL（含 ?token=... 查询串）。 */
    private static String cleanUrlCandidate(String raw) {
        if (raw == null) return null;
        String u = ANSI_CSI_PATTERN.matcher(raw).replaceAll("");
        u = u.replaceAll("[\\x00-\\x1F\\x7F]", "");
        while (u.length() > 0 && ").,;]}".indexOf(u.charAt(u.length() - 1)) >= 0) u = u.substring(0, u.length() - 1);
        return u;
    }

    /**
     * 只认「完整 DSH 链接」：https 开头、有主机名、查询串里同时带非空 ?token=<至少10位合法字符>。
     * 被终端换行/截断/转义弄坏、或只有 /? 没 token 的 URL 一律不算，宁可不打开也不打开坏链接。
     */
    private static boolean isCompleteDshUrl(String u) {
        if (u == null || u.isEmpty()) return false;
        try {
            Uri uri = Uri.parse(u);
            if (!"https".equalsIgnoreCase(uri.getScheme())) return false;
            String host = uri.getHost();
            if (host == null || host.isEmpty()) return false;
            // 不要求 token 必须是第一个查询参数（?a=1&token=... 也认）；getQueryParameter 找不到时为 null
            String tok = uri.getQueryParameter("token");
            if (tok == null || tok.length() < 10) return false;
            return tok.matches("[A-Za-z0-9_\\-]+");
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 用通过校验的 host + token 重新拼一个干净 URL（只留 https://host/?token=...），
     * 丢掉终端解析可能多带的其它 query / fragment / 尾部杂字符。拼不出时原样返回。
     */
    private static String canonicalDshUrl(String u) {
        try {
            Uri uri = Uri.parse(u);
            String host = uri.getHost();
            String tok = uri.getQueryParameter("token");
            if (host == null || host.isEmpty() || tok == null || tok.isEmpty()) return u;
            int port = uri.getPort();
            return "https://" + host + (port > 0 ? ":" + port : "") + "/?token=" + tok;
        } catch (Throwable t) {
            return u;
        }
    }

    /** notoken 特别版用：去掉 ?token=…，只留 https://host/ 裸地址（host/port 不变；普通版不调用）。 */
    private static String bareDshUrl(String u) {
        try {
            Uri uri = Uri.parse(u);
            String host = uri.getHost();
            if (host == null || host.isEmpty()) return u;
            int port = uri.getPort();
            return "https://" + host + (port > 0 ? ":" + port : "") + "/";
        } catch (Throwable t) {
            return u;
        }
    }

    /** 从终端输出缓冲里取最后一个完整的、带 token 的 DSH URL（输出可能同时含固定入口等无关 URL）。 */
    private static String extractDshUrl(CharSequence text) {
        if (text == null) return null;
        String best = null;
        java.util.regex.Matcher m = URL_PATTERN.matcher(text);
        while (m.find()) {
            String c = cleanUrlCandidate(m.group());
            if (isCompleteDshUrl(c)) best = c;
        }
        return best;
    }

    /**
     * 日志用：把一个字符串的精确字节摊开给人看 —— 字符数 / UTF-8 字节数 / 转义串 / 十六进制。
     * 控制字符（\x1b、\r、\n 等）和非 ASCII 都显示成 \xNN，方便判断 data 是否吃了终端垃圾。
     */
    private static String describeBytes(String s) {
        if (s == null) return "null";
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        StringBuilder esc = new StringBuilder();
        for (byte x : b) {
            int v = x & 0xFF;
            if (v >= 0x20 && v < 0x7F && v != '"' && v != '\\') esc.append((char) v);
            else esc.append(String.format(Locale.ROOT, "\\x%02X", v));
        }
        StringBuilder hex = new StringBuilder();
        for (byte x : b) hex.append(String.format(Locale.ROOT, "%02x", x & 0xFF));
        return "chars=" + s.length() + " utf8bytes=" + b.length + " escaped=\"" + esc + "\" hex=" + hex;
    }

    /** 日志用：看这个 Intent 会被解析到哪个 Activity（包/类）。 */
    private String describeResolved(Intent i) {
        try {
            ResolveInfo ri = getPackageManager().resolveActivity(i, 0);
            if (ri == null || ri.activityInfo == null) return "null";
            return ri.activityInfo.packageName + "/" + ri.activityInfo.name;
        } catch (Throwable t) {
            return "err:" + t;
        }
    }

    /**
     * 第 3 步就绪后的自动打开（不等用户点按钮）：
     * 记住的浏览器 → 直接 ACTION_VIEW；没记住 → 直接交给系统默认浏览器（或系统自己的选择器）；
     * 系统里连一个能处理 https 的浏览器都没有时，才退回「选浏览器 / 复制链接 / 内置打开」三选一。
     */
    private void autoOpenBrowser(final String url) {
        if (!isCompleteDshUrl(url)) {
            log("打开中止：URL 不完整或缺少 ?token=...（拒绝打开）");
            Toast.makeText(this, "链接不完整（缺少 token），已取消打开", Toast.LENGTH_SHORT).show();
            markOpenFailed();
            return;
        }
        Intent view = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
        String intentData = view.getDataString();
        log("[auto] autoOpenBrowser 开始（已通过完整 URL 校验）");
        log("[data] ACTION_VIEW data: " + describeBytes(intentData));
        log("[data] intentData.equals(lastCopiedUrl)=" + (lastCopiedUrl != null && intentData != null && intentData.equals(lastCopiedUrl))
                + " (lastCopiedUrl=" + (lastCopiedUrl == null ? "null" : "有，见上一条 [data] 剪贴板写入") + ")");
        if (Variant.NOTOKEN) {
            log("[open] NOTOKEN 特别版：打开用裸地址（去掉 ?token=…）= " + describeBytes(bareDshUrl(url)));
        }
        final String target = Variant.NOTOKEN ? bareDshUrl(url) : url;
        setDisplayedUrl(target);
        log("[open] 自动打开：直接 ACTION_VIEW 打开 " + (Variant.NOTOKEN ? "裸地址 https://host/" : "带 token 的完整 URL") + "（不走网关），固定 pkg=" + CHROME_PKG);
        openDirectChromium(target, "自动路径");
    }

    /**
     * 直接 ACTION_VIEW 打开给定 URL（不走网关）。
     * 普通版传带 token 的完整 URL；notoken 版传裸地址 https://host/。
     * 固定 setPackage("org.chromium.chrome")，绝不让系统默认浏览器接手。
     */
    private void openDirectChromium(final String target, final String why) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(target));
            i.setPackage(CHROME_PKG);
            log("[open] ACTION_VIEW 直开(" + why + ") pkg=" + CHROME_PKG + " data=" + describeBytes(i.getDataString()));
            log("[auto] resolveActivity(固定 Chromium) → " + describeResolved(i));
            long actT0 = SystemClock.elapsedRealtime();
            startActivity(i);
            p35OpenTiming("startActivity(Chrome ACTION_VIEW) 返回 " + (SystemClock.elapsedRealtime() - actT0) + "ms；Chrome 页面加载完成无回调");
            log("[auto] 已用 org.chromium.chrome 直接打开 " + target + "（" + why + "）");
            markOpened("已用 org.chromium.chrome 直接打开 DSH");
            uploadFlowSnapshot("auto-open-direct");
        } catch (Throwable e) {
            log("[open] 直开失败（不退回系统浏览器）: " + e);
            Toast.makeText(MainActivity.this, "org.chromium.chrome 打不开 " + target, Toast.LENGTH_SHORT).show();
            markOpenFailed();
        }
    }

    /** P35：设置里的「打开网页方式」= 内置(GeckoView) / Chrome / 系统自带；target 是带 door code 的 /__door/enter。 */
    private void p35OpenUrl(final String target, final String why) {
        String mode = "chrome";
        try { mode = prefs().getString(KEY_OPEN_MODE, "chrome"); } catch (Throwable ignored) {}
        if ("builtin".equals(mode)) {
            try {
                Intent i = new Intent(this, GeckoActivity.class);
                i.putExtra("url", target);
                log("[open] 内置 GeckoView 打开 " + target + "（" + why + "）");
                long actT0 = SystemClock.elapsedRealtime();
                startActivity(i);
                p35OpenTiming("startActivity(GeckoActivity) 返回 " + (SystemClock.elapsedRealtime() - actT0) + "ms");
                markOpened("已在内置浏览器打开 DSH");
                uploadFlowSnapshot("open-builtin");
            } catch (Throwable e) {
                log("[open] 内置浏览器失败: " + e);
                Toast.makeText(MainActivity.this, "内置浏览器打不开：" + e.getMessage(), Toast.LENGTH_SHORT).show();
                markOpenFailed();
            }
        } else if ("system".equals(mode)) {
            try {
                Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(target));
                log("[open] 系统自带浏览器 ACTION_VIEW data=" + describeBytes(i.getDataString()));
                long actT0 = SystemClock.elapsedRealtime();
                startActivity(i);
                p35OpenTiming("startActivity(系统浏览器) 返回 " + (SystemClock.elapsedRealtime() - actT0) + "ms");
                markOpened("已用系统自带浏览器打开 DSH");
                uploadFlowSnapshot("open-system");
            } catch (Throwable e) {
                log("[open] 系统自带浏览器失败: " + e);
                Toast.makeText(MainActivity.this, "系统自带浏览器打不开：" + e.getMessage(), Toast.LENGTH_SHORT).show();
                markOpenFailed();
            }
        } else {
            openDirectChromium(target, "door-" + why);
        }
    }

    /** 手动打开（「打开网页端」/主界面按钮）：按设置选择内置 / Chrome / 系统自带。 */
    private void chooseOpen(final String url) {
        if (!isCompleteDshUrl(url)) {
            log("打开中止：URL 不完整或缺少 ?token=...（拒绝打开）");
            Toast.makeText(this, "链接不完整（缺少 token），已取消打开", Toast.LENGTH_SHORT).show();
            markOpenFailed();
            return;
        }
        log("[open] 手动打开：经 3300 前门取码（client=phone），按设置打开方式=" + p35OpenModeLabel());
        p35OpenTiming("chooseOpen 校验通过 → performDoorOpen（前门取码）");
        performDoorOpen(url, "手动路径");
    }

    private void copyLink(String url) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("DSH URL", url));
            lastCopiedUrl = url;
            String readBack = null;
            try {
                ClipData rb = cm.getPrimaryClip();
                if (rb != null && rb.getItemCount() > 0 && rb.getItemAt(0).getText() != null) readBack = rb.getItemAt(0).getText().toString();
            } catch (Throwable ignored) {}
            log("[data] ②复制链接 写进剪贴板: " + describeBytes(url));
            log("[data] 剪贴板读回: " + describeBytes(readBack) + " 与写入相等=" + url.equals(readBack));
            log("链接已复制到剪贴板");
        } catch (Throwable e) { log("复制失败: " + e); }
    }

    private void pickBrowser(final String url) {
        try {
            Intent view = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            List<ResolveInfo> ris = getPackageManager().queryIntentActivities(view, 0);
            final List<String> labels = new ArrayList<>(); final List<String> pkgs = new ArrayList<>();
            for (ResolveInfo ri : ris) {
                String l = String.valueOf(ri.loadLabel(getPackageManager())); String p = ri.activityInfo.packageName;
                if (!pkgs.contains(p)) { labels.add(l); pkgs.add(p); }
            }
            // 候选包名：有些 Chromium 快照(org.chromium.chrome) 没注册 VIEW intent-filter，用 launchIntent 探测
            final String[] CAND = {"org.chromium.chrome", "com.android.chrome", "com.microsoft.emmx", "org.mozilla.firefox", "org.chromium.webview_shell"};
            for (String p : CAND) {
                if (pkgs.contains(p)) continue;
                try {
                    Intent li = getPackageManager().getLaunchIntentForPackage(p);
                    if (li == null) continue;
                    String l = String.valueOf(getPackageManager().getApplicationLabel(getPackageManager().getApplicationInfo(p, 0)));
                    labels.add(l); pkgs.add(p);
                } catch (Throwable ignored) {}
            }
            if (labels.isEmpty()) { log("没有可处理 https 的浏览器"); markOpenFailed(); return; }
            new AlertDialog.Builder(this).setTitle("选择浏览器").setItems(labels.toArray(new String[0]), (d, i) -> {
                String pkg = pkgs.get(i);
                String label = labels.get(i);
                Intent v;
                try { v = getPackageManager().getLaunchIntentForPackage(pkg); } catch (Throwable e) { v = null; }
                if (v != null) { v.setAction(Intent.ACTION_VIEW); v.setData(Uri.parse(url)); v.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); }
                else { v = new Intent(Intent.ACTION_VIEW, Uri.parse(url)); v.setPackage(pkg); }
                try {
                    log("[data] pickBrowser ACTION_VIEW data: " + describeBytes(v.getDataString()));
                    startActivity(v);
                    prefs().edit().putString(KEY_BROWSER, pkg).apply();
                    log("打开浏览器: " + pkg + " data=" + (v.getDataString() == null ? "" : v.getDataString()));
                    markOpened("已用 " + label + " 打开 DSH");
                } catch (Throwable e) { log("打开浏览器失败: " + e); markOpenFailed(); }
            }).show();
        } catch (Throwable e) { log("列浏览器失败: " + e); }
    }

    private void openViaProxy(String url) {
        try {
            URL u = new URL(url);
            String up = u.getProtocol() + "://" + u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : "");
            if (proxy != null) { try { proxy.stop(); } catch (Throwable ignored) {} }
            web = new android.webkit.WebView(this);
            web.getSettings().setJavaScriptEnabled(true);
            web.getSettings().setDomStorageEnabled(true);
            android.webkit.WebView.setWebContentsDebuggingEnabled(true);
            web.setWebViewClient(new android.webkit.WebViewClient());
            android.webkit.CookieManager.getInstance().setAcceptCookie(true);
            android.webkit.CookieManager.getInstance().removeAllCookies(null);
            android.webkit.CookieManager.getInstance().flush();
            proxy = new LocalProxy(up, this, PROXY_PORT);
            proxy.start();
            setContentView(web);
            String pq = u.getPath() == null || u.getPath().isEmpty() ? "/" : u.getPath();
            if (u.getQuery() != null && !u.getQuery().isEmpty()) pq = pq + "?" + u.getQuery();
            String localUrl = "http://127.0.0.1:" + PROXY_PORT + pq;
            log("[data] LocalProxy loadUrl: " + describeBytes(localUrl));
            web.loadUrl(localUrl);
            log("LocalProxy up → " + up + pq.substring(0, Math.min(pq.indexOf('?') < 0 ? pq.length() : pq.indexOf('?'), 60)));
            markOpened("已在内置页面打开 DSH");
        } catch (Throwable t) { log("LocalProxy 失败: " + t); markOpenFailed(); }
    }

    // LocalProxy.AssetSource
    public byte[] read(String name) {
        try { java.io.InputStream in = getAssets().open(name); java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(); byte[] b = new byte[16384]; int n; while ((n = in.read(b)) > 0) bo.write(b, 0, n); in.close(); return bo.toByteArray(); }
        catch (Exception e) { return null; }
    }
    public String fetchHome(String url) {
        try { return proxy == null ? null : proxy.fetchHome(url); } catch (Exception e) { return null; }
    }
    public String postProcess(String html) {
        try {
            if (html == null) return null;
            html = html.replace("(globalThis.__DSH_BOOT_READY__ ??= Promise.withResolvers())", "(globalThis.__DSH_BOOT_READY__ || (globalThis.__DSH_BOOT_READY__ = Promise.withResolvers()))"); html = java.util.regex.Pattern.compile("globalThis\\.__DSH_BOOT_READY__\\s*\\?\\?=\\s*Promise\\.withResolvers\\(\\)").matcher(html).replaceAll("(globalThis.__DSH_BOOT_READY__ || (globalThis.__DSH_BOOT_READY__ = Promise.withResolvers()))"); android.util.Log.i("ClawsTerm", "fetchHome rewritten, still ??= : " + html.contains("??="));
            byte[] pb = read("dsh/pre-polyfill.js");
            if (pb != null) {
                int at = html.indexOf("<script"); if (at < 0) at = html.indexOf("</head>");
                if (at >= 0) html = html.substring(0, at) + "<script>" + new String(pb, "UTF-8") + "</script>" + html.substring(at);
            }
            return html;
        } catch (Exception e) { return null; }
    }

    private String hostId, url, ticket, directUrl;
    private boolean direct = false;

    private static JSONObject data(JSONObject r) throws Exception {
        if (r.has("error") && !r.isNull("error")) throw new Exception("error: " + r.optJSONObject("error"));
        return r.optJSONObject("data") == null ? r : r.getJSONObject("data");
    }

    private JSONObject rpc(String name, JSONObject p) throws Exception { return rpc(name, p, 30000); }

    /** 可调读超时版本：rebuildHost 可能要等 sandbox 重建 10–150 秒，固定 30s 不够。 */
    private JSONObject rpc(String name, JSONObject p, int readTimeoutMs) throws Exception {
        String body = new JSONObject().put("data", p).toString();
        HttpURLConnection c = (HttpURLConnection) new URL(API + "/api/" + name).openConnection();
        c.setRequestMethod("POST"); c.setConnectTimeout(15000); c.setReadTimeout(readTimeoutMs); c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        String tk = activeToken == null ? "" : activeToken.trim();
        if (!tk.isEmpty()) c.setRequestProperty("Authorization", "Bearer " + tk);
        if (hostId != null && !hostId.isEmpty()) c.setRequestProperty("x-team-id", hostId);
        try (OutputStream o = c.getOutputStream()) { o.write(body.getBytes(StandardCharsets.UTF_8)); }
        StringBuilder sb = new StringBuilder(); int code = c.getResponseCode();
        try (BufferedReader rd = new BufferedReader(new InputStreamReader(code >= 400 ? c.getErrorStream() : c.getInputStream(), StandardCharsets.UTF_8))) {
            String l; while ((l = rd.readLine()) != null) sb.append(l);
        }
        String nt = c.getHeaderField("set-auth-token");
        if (nt != null && !nt.isEmpty()) {
            activeToken = nt;
            prefs().edit().putString(KEY_TOKEN, nt).apply();
            ui.post(() -> { if (tokenBox != null) tokenBox.setText(nt); });
        }
        return new JSONObject(sb.toString());
    }

    private static String teamId(JSONObject d) throws Exception {
        JSONArray a = d.optJSONArray("teams"); if (a == null) a = d.optJSONArray("items");
        JSONObject t = a.getJSONObject(0); return t.optString("id", t.optString("teamId", ""));
    }

    /** 原有连接链（后台线程）。步骤：0 拉起云主机 → 1 拉起 DSH → 2 打开 DSH 连接。 */
    private void connect() {
        final int mySeq = connSeq;
        try {
            String tk = activeToken == null ? "" : activeToken.trim();
            if (tk.isEmpty()) {
                ui.post(() -> { if (mySeq == connSeq) { connecting = false; startLoginWebView(); } });
                return;
            }
            String teamId = teamId(data(rpc("getTeams", new JSONObject())));
            if (mySeq != connSeq) return;
            p35Timing("getTeams ok");
            hostId = teamId;
            JSONObject hd = data(rpc("getHosts", new JSONObject().put("teamId", teamId)));
            if (mySeq != connSeq) return;
            p35Timing("getHosts ok hostId=" + hostId);
            JSONArray hosts = hd.optJSONArray("hosts"); if (hosts == null && hd.optJSONArray("items") != null) hosts = hd.optJSONArray("items");
            if (hosts == null && hd.has("id")) { hostId = hd.optString("id"); }
            else if (hosts != null && hosts.length() > 0) {
                JSONObject first = hosts.getJSONObject(0); hostId = first.optString("id", first.optString("hostId", ""));
                boolean picked = false;
                for (int i = 0; i < hosts.length(); i++) { JSONObject h = hosts.getJSONObject(i); boolean isCloud = "cloud".equals(h.optString("kind")); if (isCloud) hostHealEligible = true; if (h.optBoolean("online") && isCloud) { hostId = h.optString("id", hostId); picked = true; break; } }
                // 48h 死后 cloud host 可能 online=false；不能让 local host 顶替，否则 rebuildHost 会打错 hostId。
                if (!picked) for (int i = 0; i < hosts.length(); i++) { JSONObject h = hosts.getJSONObject(i); if ("cloud".equals(h.optString("kind"))) { hostId = h.optString("id", hostId); picked = true; break; } }
                if (!picked) for (int i = 0; i < hosts.length(); i++) { JSONObject h = hosts.getJSONObject(i); if (h.optBoolean("online")) { hostId = h.optString("id", hostId); break; } }
            }
            log("teamId=" + teamId + " hostId=" + hostId);
            // 冷启动唤醒：先 openHostView{hostId} 把停机/注销的 VM 叫起来，再取 terminal ticket
            try { JSONObject hv = data(rpc("openHostView", new JSONObject().put("hostId", hostId))); log("openHostView ok (url/password 已取)"); } catch (Throwable he) { log("openHostView 失败（继续取票）: " + he); }
            if (mySeq != connSeq) return;
            p35Timing("openHostView done");
            JSONObject td = data(rpc("createTerminalTicket", new JSONObject().put("hostId", hostId).put("direct", false)));
            if (mySeq != connSeq) return;
            p35Timing("createTerminalTicket ok");
            ticket = td.optString("ticket", "");
            JSONObject d = td.optJSONObject("direct");
            if (d != null && d.optString("ticket", "").length() > 0) directUrl = "ws://127.0.0.1:" + d.optInt("port") + "/terminal/ws?ticket=" + d.optString("ticket") + "&cols=80&rows=24"; else directUrl = "ws://127.0.0.1:" + td.optInt("port") + "/terminal/ws?ticket=" + ticket + "&cols=80&rows=24";
            url = "wss://api.clawsgo.cn/terminal/ws?ticket=" + ticket + "&cols=80&rows=24";
            log("ticket 到手 len=" + ticket.length());
            // 第一步完成、第二步开始（只在界面线程改步骤）
            ui.post(() -> {
                if (mySeq != connSeq) return;
                setStep(0, ST_DONE, "云主机已就绪");
                setStep(1, ST_RUNNING, "正在连接终端并拉起 DSH…");
            });
            Request req = new Request.Builder().url(direct ? directUrl : url).build();
            p35Timing("newWebSocket building (ticket=" + ticket.length() + ")");
            ws = http.newWebSocket(req, new WebSocketListener() {
                @Override public void onOpen(final WebSocket w, Response r) {
                    if (mySeq != connSeq) return;
                    wsConnected = true;
                    p35Timing("terminal WS onOpen");
                    log("ws connected"); sendInput("\n");
                    ui.post(() -> { if (mySeq == connSeq) setStepDetail(1, "终端已连接，正在拉起 DSH…"); });
                    // ① 先 '\n'；看到提示符（在 onMessage 里判）或至少 1s 后再起 up.sh
                    ui.postDelayed(() -> { if (mySeq == connSeq) startUp(); }, 1000);
                }
                @Override public void onMessage(WebSocket w, String text) {
                    if (mySeq != connSeq) return;
                    try { JSONObject j = new JSONObject(text); String t = j.optString("t");
                        if ("data".equals(t)) {
                            byte[] raw = Base64.decode(j.optString("d"), Base64.DEFAULT);
                            String s = new String(raw, StandardCharsets.UTF_8);
                            boolean secretOut = captureAgentSecret(s);
                            if (!secretOut && !(s.contains("No such file") || s.trim().equals("cat /tmp/dsh_token.txt"))) log(s);
                            maybeStartUpOnPrompt(s); feed(s);
                        } else if ("exit".equals(t) || "detached".equals(t)) log("[ws " + t + "]");
                    } catch (Throwable ignored) {}
                }
                @Override public void onFailure(WebSocket w, Throwable t, Response r) {
                    if (mySeq != connSeq) return;
                    wsConnected = false;
                    log("ws fail: " + t.getMessage());
                    ui.post(() -> {
                        if (mySeq != connSeq) return;
                        if (opened) { updateGoButton(); return; } // 已有 URL 后终端断了：主界面按钮恢复「连接」可重连
                        if (refreshing) refreshFailed("终端连接已断开，请返回主界面重新连接");
                        else failFlow("终端连接失败，请点击「连接」重试");
                    });
                }
                @Override public void onClosed(WebSocket w, int code, String reason) {
                    if (mySeq != connSeq) return;
                    wsConnected = false;
                    log("ws closed " + code);
                    ui.post(() -> {
                        if (mySeq != connSeq) return;
                        if (opened) { updateGoButton(); return; }
                        if (refreshing) refreshFailed("终端连接已断开，请返回主界面重新连接");
                        else failFlow("终端连接已关闭，请点击「连接」重试");
                    });
                }
            });
        } catch (Throwable t) {
            log("connect 失败: " + t);
            final String em = String.valueOf(t.getMessage());
            ui.post(() -> {
                if (mySeq != connSeq) return;
                if (looksLikeClawsgoAuthError(em)) {
                    connecting = false;
                    polling = false;
                    log("[auth] ClawsGO API 认证失败 → 请登录 ClawsGo");
                    updateGoButton();
                    promptClawsgoLogin("ClawsGo 登录已失效，请重新登录。");
                } else {
                    failFlow("连接失败，请检查网络后重试");
                }
            });
        }
    }

    private static boolean looksLikeClawsgoAuthError(String msg) {
        String s = msg == null ? "" : msg.toLowerCase(Locale.ROOT);
        return s.contains("401") || s.contains("403") || s.contains("unauth") || s.contains("unauthorized")
                || s.contains("token") || s.contains("expired") || s.contains("invalid") || s.contains("forbidden");
    }

    // ①-a 自动取 token：内嵌 WebView 打开 ClawsGO 登录页，每 1s 读 localStorage.clawsgo_token；拿到就存库并继续 connect（手输框仍在）
    private android.webkit.WebView loginWeb = null;
    private void startLoginWebView() {
        try {
            android.webkit.WebView.setWebContentsDebuggingEnabled(true);
            // 每次点「登录」都从新鲜登录页开始：清掉 WebView 旧的 clawsgo_token，才能看到手机号→验证码流程。
            try { android.webkit.WebStorage.getInstance().deleteAllData(); } catch (Throwable ignored) {}
            try { android.webkit.CookieManager.getInstance().removeAllCookies(null); } catch (Throwable ignored) {}
            loginWeb = new android.webkit.WebView(this);
            android.webkit.WebSettings ws = loginWeb.getSettings();
            ws.setJavaScriptEnabled(true); ws.setDomStorageEnabled(true); ws.setDatabaseEnabled(true);
            loginWeb.setWebViewClient(new android.webkit.WebViewClient());
            setContentView(loginWeb);
            log("[login] 打开内嵌 WebView 登录页 https://app.clawsgo.cn/login");
            loginWeb.loadUrl("https://app.clawsgo.cn/login");
            ui.postDelayed(this::pollLoginToken, 1000);
        } catch (Throwable e) { log("登录页失败: " + e); loginWeb = null; showMainScreen(); }
    }
    private void pollLoginToken() {
        if (loginWeb == null) return;
        loginWeb.evaluateJavascript("(function(){try{return localStorage.getItem('clawsgo_token')||''}catch(e){return ''}})()", value -> {
            if (loginWeb == null) return; // 登录页已被返回取消
            String v = "";
            try { if (value != null && !value.equals("null")) v = new JSONArray("[" + value + "]").optString(0, ""); } catch (Throwable ignored) {}
            v = v == null ? "" : v.trim();
            if (!v.isEmpty()) {
                prefs().edit().putString(KEY_TOKEN, v).apply();
                if (tokenBox != null) tokenBox.setText(v);
                log("[login] 拿到 clawsgo_token，继续 connect");
                loginWeb = null;
                beginConnect();
            } else { ui.postDelayed(this::pollLoginToken, 1000); }
        });
    }

    // ══════════════════════════════════════════════════════════════════
    // v0.4.6 OTA：3600 发现 → LAN /latest → 下载 → SHA-256/包名/版本校验 → 系统安装器
    // ══════════════════════════════════════════════════════════════════
    private long p35OtaCurrentVersionCode() {
        try {
            android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            return Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
        } catch (Throwable t) { return -1; }
    }

    private void p35OtaSetStatus(final String s) {
        ui.post(() -> { if (p35OtaStatus != null) p35OtaStatus.setText(s); });
    }

    /** 只认私网/链路本地地址（RFC1918 等）；公网 host、重定向一律不接受。 */
    private static boolean p35OtaIsLanUrl(String s) {
        try {
            Uri u = Uri.parse(s);
            String scheme = u.getScheme();
            if (scheme == null || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) return false;
            String host = u.getHost();
            if (host == null || host.isEmpty()) return false;
            InetAddress[] addrs = InetAddress.getAllByName(host);
            if (addrs == null || addrs.length == 0) return false;
            for (InetAddress a : addrs) {
                if (!(a.isSiteLocalAddress() || a.isLinkLocalAddress())) return false;
            }
            return true;
        } catch (Throwable t) { return false; }
    }

    private static String p35OtaHttpGetText(String urlString, boolean requireLan, int timeoutMs) throws Exception {
        if (requireLan && !p35OtaIsLanUrl(urlString)) throw new Exception("非家中内网地址");
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(urlString).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setUseCaches(false);
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            c.setRequestMethod("GET");
            c.setRequestProperty("Cache-Control", "no-cache");
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) throw new Exception("HTTP " + code);
            BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append('\n');
                if (sb.length() > 200000) { br.close(); throw new Exception("响应过大"); }
            }
            br.close();
            return sb.toString();
        } finally { if (c != null) { try { c.disconnect(); } catch (Throwable ignored) {} } }
    }

    /** 启动（manual=false，静默）或设置页「检查更新」（manual=true）。 */
    private void p35OtaCheck(final boolean manual) {
        if (otaBusy) {
            if (manual) Toast.makeText(this, "正在检查或下载更新…", Toast.LENGTH_SHORT).show();
            return;
        }
        if (otaPendingApkPath != null && !otaPendingApkPath.isEmpty()) {
            if (manual) Toast.makeText(this, "已下载更新，请先允许安装未知应用", Toast.LENGTH_LONG).show();
            return;
        }
        otaBusy = true;
        p35OtaSetStatus("检查中…");
        log("[ota] 检查更新 manual=" + manual + " discovery=" + OTA_DISCOVERY_URL);
        new Thread(() -> {
            try {
                String discovered = p35OtaHttpGetText(OTA_DISCOVERY_URL, false, 4000).trim();
                int nl = discovered.indexOf('\n');
                if (nl >= 0) discovered = discovered.substring(0, nl).trim();
                if (discovered.startsWith("\"") && discovered.endsWith("\"") && discovered.length() > 1) {
                    discovered = discovered.substring(1, discovered.length() - 1).trim();
                }
                if (discovered.startsWith("{")) {
                    try { discovered = new JSONObject(discovered).optString("url", "").trim(); } catch (Throwable ignored) {}
                }
                if (!p35OtaIsLanUrl(discovered)) throw new Exception("发现端返回的不是家里内网网址");
                Uri baseU = Uri.parse(discovered);
                String base = baseU.getScheme() + "://" + baseU.getEncodedAuthority() + "/";
                String latestBody = p35OtaHttpGetText(base + "latest", true, 4000).trim();
                JSONObject j = new JSONObject(latestBody);
                long remote = j.optLong("versionCode", -1);
                String vname = j.optString("versionName", "").trim();
                String apkUrl = j.optString("apkUrl", "").trim();
                String sha = j.optString("sha256", "").trim().toLowerCase(Locale.ROOT);
                String notes = j.optString("notes", "").trim();
                if (remote <= 0) throw new Exception("latest.versionCode 无效");
                if (apkUrl.isEmpty()) throw new Exception("latest.apkUrl 为空");
                String apkAbs = new URL(new URL(base), apkUrl).toString();
                if (!p35OtaIsLanUrl(apkAbs)) throw new Exception("apkUrl 不是家里内网地址");
                if (sha.length() != 64 || !sha.matches("[0-9a-f]{64}")) throw new Exception("latest.sha256 无效");
                long cur = p35OtaCurrentVersionCode();
                log("[ota] latest versionName=" + vname + " versionCode=" + remote + " current=" + cur + " apk=" + apkAbs + " sha256=" + sha);
                if (remote <= cur) {
                    otaBusy = false;
                    p35OtaSetStatus("已是最新版本");
                    log("[ota] 已是最新版本");
                    if (manual) ui.post(() -> Toast.makeText(MainActivity.this, "已是最新版本", Toast.LENGTH_SHORT).show());
                    return;
                }
                otaBusy = false;
                p35OtaSetStatus("发现新版本 " + (vname.isEmpty() ? remote : ("v" + vname)));
                final String fVname = vname, fApk = apkAbs, fSha = sha, fNotes = notes;
                final long fRemote = remote;
                ui.post(() -> {
                    if (isFinishing()) return;
                    StringBuilder msg = new StringBuilder();
                    msg.append("当前：").append(versionLabel()).append('\n');
                    msg.append("新版本：v").append(fVname.isEmpty() ? "?" : fVname).append(" (").append(fRemote).append(")\n");
                    if (!fNotes.isEmpty()) msg.append('\n').append(fNotes.length() > 800 ? fNotes.substring(0, 800) : fNotes);
                    new AlertDialog.Builder(MainActivity.this)
                            .setTitle("发现新版本")
                            .setMessage(msg.toString())
                            .setPositiveButton("更新", (d, w) -> p35OtaDownload(fApk, fSha, fRemote, fVname))
                            .setNegativeButton("以后再说", null)
                            .show();
                });
            } catch (Throwable t) {
                otaBusy = false;
                log("[ota] 检查更新失败: " + t);
                p35OtaSetStatus("检查失败（需在家中内网）");
                if (manual) ui.post(() -> Toast.makeText(MainActivity.this, "检查更新失败: " + t.getMessage(), Toast.LENGTH_LONG).show());
            }
        }, "claws-ota-check").start();
    }

    private void p35OtaDownload(final String apkUrl, final String expectedSha, final long remoteCode, final String versionName) {
        if (otaBusy) { Toast.makeText(this, "正在检查或下载更新…", Toast.LENGTH_SHORT).show(); return; }
        otaBusy = true;
        p35OtaSetStatus("下载中…0%");
        ui.post(() -> {
            try {
                if (otaProgressDialog != null) otaProgressDialog.dismiss();
                ProgressDialog pd = new ProgressDialog(MainActivity.this);
                pd.setTitle("正在下载更新 v" + versionName);
                pd.setMessage("下载中… 0%");
                pd.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
                pd.setMax(100);
                pd.setCancelable(false);
                pd.show();
                otaProgressDialog = pd;
            } catch (Throwable ignored) {}
        });
        log("[ota] 开始下载 v" + versionName + " (" + remoteCode + ")");
        new Thread(() -> {
            File dir = new File(getCacheDir(), "ota");
            File tmp = new File(dir, "update-" + remoteCode + ".apk.part");
            File out = new File(dir, "update-" + remoteCode + ".apk");
            try {
                if (!p35OtaIsLanUrl(apkUrl)) throw new Exception("apkUrl 非家中内网地址");
                if (!dir.exists() && !dir.mkdirs()) throw new Exception("无法创建下载目录");
                Throwable last = null;
                for (int attempt = 1; attempt <= 2; attempt++) {
                    HttpURLConnection c = null;
                    try {
                        if (tmp.exists()) tmp.delete();
                        c = (HttpURLConnection) new URL(apkUrl).openConnection();
                        c.setInstanceFollowRedirects(false);
                        c.setUseCaches(false);
                        c.setConnectTimeout(15000);
                        c.setReadTimeout(30000);
                        c.setRequestProperty("Cache-Control", "no-cache");
                        c.setRequestProperty("Connection", "close");
                        int http = c.getResponseCode();
                        if (http != 200) throw new Exception("下载 HTTP " + http);
                        long total = c.getContentLengthLong();
                        InputStream in = null;
                        FileOutputStream fos = null;
                        String actual = null;
                        try {
                            in = c.getInputStream();
                            fos = new FileOutputStream(tmp);
                            MessageDigest md = MessageDigest.getInstance("SHA-256");
                            byte[] buf = new byte[65536];
                            long got = 0, lastNotify = 0;
                            int lastPct = -1, n;
                            while ((n = in.read(buf)) != -1) {
                                if (n <= 0) continue;
                                fos.write(buf, 0, n);
                                md.update(buf, 0, n);
                                got += n;
                                if (got > 500L * 1024L * 1024L) throw new Exception("APK 过大");
                                if (total > 0) {
                                    int pct = (int) Math.min(100L, got * 100L / total);
                                    if (pct != lastPct && (SystemClock.elapsedRealtime() - lastNotify >= 300 || pct == 100)) {
                                        lastPct = pct; lastNotify = SystemClock.elapsedRealtime();
                                        p35OtaSetStatus("下载中…" + pct + "%");
                                        final int fp = pct;
                                        ui.post(() -> {
                                            if (otaProgressDialog != null) {
                                                otaProgressDialog.setProgress(fp);
                                                otaProgressDialog.setMessage("下载中… " + fp + "%");
                                            }
                                        });
                                    }
                                }
                            }
                            fos.flush();
                            actual = p35OtaHex(md.digest());
                        } finally {
                            if (fos != null) { try { fos.close(); } catch (Throwable ignored) {} }
                            if (in != null) { try { in.close(); } catch (Throwable ignored) {} }
                        }
                        if (!actual.equalsIgnoreCase(expectedSha)) throw new Exception("SHA-256 不匹配");
                        if (out.exists()) out.delete();
                        if (!tmp.renameTo(out)) throw new Exception("保存 APK 失败");
                        android.content.pm.PackageInfo ai = getPackageManager().getPackageArchiveInfo(out.getAbsolutePath(), 0);
                        if (ai == null) throw new Exception("APK 无法解析");
                        if (!getPackageName().equals(ai.packageName)) throw new Exception("包名不匹配: " + ai.packageName);
                        long code = Build.VERSION.SDK_INT >= 28 ? ai.getLongVersionCode() : ai.versionCode;
                        if (code != remoteCode) throw new Exception("versionCode 不匹配: " + code);
                        log("[ota] APK 校验通过 size=" + out.length() + " versionCode=" + code + " sha256=" + actual);
                        otaBusy = false;
                        p35OtaSetStatus("下载完成，准备安装");
                        ui.post(() -> {
                            if (otaProgressDialog != null) { try { otaProgressDialog.dismiss(); } catch (Throwable ignored) {} otaProgressDialog = null; }
                            p35OtaInstallApk(out, versionName);
                        });
                        return;
                    } catch (Throwable te) {
                        last = te;
                        if (tmp.exists()) tmp.delete();
                        if (attempt < 2) {
                            log("[ota] 下载失败 attempt=" + attempt + ": " + te + " → 重试一次");
                            p35OtaSetStatus("下载失败，正在重试…");
                            try { Thread.sleep(800L); } catch (InterruptedException ie) { break; }
                        }
                    } finally {
                        if (c != null) { try { c.disconnect(); } catch (Throwable ignored) {} }
                    }
                }
                throw (last == null ? new Exception("下载失败") : last);
            } catch (Throwable t) {
                if (tmp.exists()) tmp.delete();
                otaBusy = false;
                log("[ota] 下载/校验失败: " + t);
                p35OtaSetStatus("更新失败");
                ui.post(() -> {
                    if (otaProgressDialog != null) { try { otaProgressDialog.dismiss(); } catch (Throwable ignored) {} otaProgressDialog = null; }
                    Toast.makeText(MainActivity.this, "更新失败: " + t.getMessage(), Toast.LENGTH_LONG).show();
                });
            }
        }, "claws-ota-download").start();
    }

    private static String p35OtaHex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return sb.toString();
    }

    private void p35OtaInstallApk(final File apk, final String versionName) {
        if (apk == null || !apk.exists()) { Toast.makeText(this, "APK 不存在", Toast.LENGTH_SHORT).show(); return; }
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            otaPendingApkPath = apk.getAbsolutePath();
            try { prefs().edit().putString(KEY_OTA_PENDING_APK, otaPendingApkPath).apply(); } catch (Throwable ignored) {}
            log("[ota] 未允许安装未知来源应用 → 打开系统授权页");
            Toast.makeText(this, "请允许从 CloudDSH 安装未知应用，返回后自动继续", Toast.LENGTH_LONG).show();
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName())));
            } catch (Throwable t) {
                log("[ota] 打开安装授权页失败: " + t);
                Toast.makeText(this, "打不开安装授权页: " + t.getMessage(), Toast.LENGTH_LONG).show();
            }
            return;
        }
        p35OtaStartInstaller(apk);
    }

    private void p35OtaStartInstaller(final File apk) {
        if (apk == null || !apk.exists()) return;
        Uri uri = UpdateFileProvider.uriFor(apk);
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(uri, OTA_MIME);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        i.setClipData(ClipData.newRawUri("CloudDSH update", uri));
        try {
            p35OtaSetStatus("已交给系统安装器");
            log("[ota] 启动系统安装器 uri=" + uri);
            startActivity(i);
        } catch (Throwable t) {
            otaBusy = false;
            otaLaunchPending = false;
            log("[ota] 启动系统安装器失败: " + t);
            Toast.makeText(this, "无法启动安装器: " + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void sendInput(String s) {
        WebSocket w = ws;
        if (w == null) return;
        String b64 = Base64.encodeToString(s.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        try { w.send("{\"t\":\"input\",\"d\":\"" + b64 + "\"}"); } catch (Throwable ignored) {}
    }
}
