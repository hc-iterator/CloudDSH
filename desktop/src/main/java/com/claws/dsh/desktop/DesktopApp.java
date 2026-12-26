package com.claws.dsh.desktop;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import org.json.JSONArray;
import org.json.JSONObject;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.awt.event.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * CloudDSH Windows 桌面端（Java17 + Swing，自绘样式）。
 *
 * 核心协议/状态机从 Android MainActivity 移植：连接/取码/门控/三态/取消代次/本地 DSH/OTA。
 * 不含任何内置浏览器/WebView；打开网页交给系统默认浏览器。
 * 2026-12-24/25 云主机保护窗口：不调用 rebuildHost，且不发送 bash ~/up.sh（只读 token）。
 */
public final class DesktopApp extends JFrame {
    static final Color C_BG = new Color(0xF3F5F8);
    static final Color C_CARD = Color.WHITE;
    static final Color C_TEXT = new Color(0x17212B);
    static final Color C_MUTED = new Color(0x6B7280);
    static final Color C_STROKE = new Color(0xDFE5EC);
    static final Color C_PRIMARY = new Color(0x1F5BC4);
    static final Color C_PRIMARY_DISABLED = new Color(0x9DB4DA);
    static final Color C_ACCENT = new Color(0x1559C7);
    static final Color C_GREEN = new Color(0x19734B);
    static final Color C_RED = new Color(0xB42318);
    static final Color C_PILL = new Color(0xE8EEF8);
    static final Color C_PILL_TEXT = new Color(0x1B4F9C);

    static final int ST_PENDING = 0, ST_RUNNING = 1, ST_DONE = 2, ST_FAILED = 3;
    static final int FRONT_UNKNOWN = 0, FRONT_DOOR = 1, FRONT_DIRECT = 2;
    static final int REFRESH_MAX_POLLS = 10;

    private final DesktopPrefs prefs = new DesktopPrefs();
    private final CardLayout cardLayout = new CardLayout();
    private final JPanel cards = new JPanel(cardLayout);
    private final List<JPanel> columns = new ArrayList<>();
    private final List<JPanel> pages = new ArrayList<>();
    private final OkHttpClient http = new OkHttpClient();
    private final StringBuilder outBuf = new StringBuilder();
    private volatile WebSocket ws;
    private volatile boolean wsConnected = false;

    // ===== UI fields =====
    private JLabel hostVal, dshVal, homeVal, statusLine, hostIdVal, otaStatusVal;
    private JProgressBar spinner;
    private PillButton connectBtn, openBtn, cloudModeBtn, localModeBtn;
    private JTextField logUrlField, tokenField, platformTokenField;
    private JTextArea tokenStatusArea;
    private JLabel loginStatusLabel;
    private JCheckBox autoLoginBox;
    private JLabel prefsDirVal;
    private boolean startupPrefsOk;
    private String startupPrefsSummary = "";
    private volatile BrowserLogin loginSession;
    private volatile boolean loginBusy = false;

    // ===== connection state =====
    private final int[] stepState = new int[]{ST_PENDING, ST_PENDING, ST_PENDING};
    private volatile String activeToken = "";
    private volatile String tokenAgentBase = "";
    private volatile String tokenAgentSecret = "";
    private volatile String hostId = "";
    private volatile String ticket = "";
    private volatile String url = "";
    private volatile boolean localMode = false;
    private volatile boolean connecting = false;
    private volatile boolean selfHealing = false;
    private volatile boolean localConnecting = false;
    private volatile boolean localReady = false;
    private volatile boolean urlReady = false;
    private volatile boolean opened = false;
    private volatile boolean polling = false;
    private volatile boolean upReady = false;
    private volatile boolean awaitingUpReady = false;
    private volatile boolean awaitingAgentSecret = false;
    private volatile boolean refreshing = false;
    private volatile boolean platformKeyBusy = false;
    private volatile String lastAgentState = "";
    private volatile String lastPlatformErr = "";
    private volatile long lastPlatformKeyAttempt = 0L;
    private volatile String pendingPlatformKeyRaw = "";
    private volatile String pendingPlatformKeyFp = "";
    private volatile int connSeq = 0, pollGen = 0, tokenAgentGen = 0, localConnectGen = 0;
    private volatile long upStartedAt = 0L;
    private volatile int upWaitTicks = 0, pollCount = 0;
    private volatile boolean hostHealEligible = false;
    private volatile int selfHealAttempts = 0;
    private Rectangle windowedBounds;

    // ===== OTA state =====
    private volatile boolean otaBusy = false;
    private volatile JDialog otaDialog;
    private volatile JProgressBar otaBar;
    private volatile JLabel otaText;
    private final List<Timer> secretTimers = new ArrayList<>();

    public DesktopApp() {
        super("CloudDSH");
        boolean prefsOk = prefs.ensureWritable();
        DesktopLog.init(prefs);
        String boot = "[boot] CloudDSH Desktop " + DesktopInfo.VERSION_NAME + " (" + DesktopInfo.VERSION_CODE
                + ") prefsDir=" + prefs.dir() + " writable=" + prefsOk + " log=" + DesktopLog.file();
        DesktopLog.log(boot);
        DesktopLog.appendDesktopDiagnostic(boot);
        String env = "[env] java.io.tmpdir=" + System.getProperty("java.io.tmpdir")
                + " TEMP=" + System.getenv("TEMP") + " TMP=" + System.getenv("TMP")
                + " LOCALAPPDATA=" + System.getenv("LOCALAPPDATA") + " APPDATA=" + System.getenv("APPDATA")
                + " user.home=" + System.getProperty("user.home")
                + " user.dir=" + System.getProperty("user.dir")
                + " jpackage.app-path=" + System.getProperty("jpackage.app-path")
                + " java.version=" + System.getProperty("java.version");
        DesktopLog.log(env);
        DesktopLog.appendDesktopDiagnostic(env);
        if (!prefsOk) DesktopLog.fatal("[prefs] no writable directory; ensureWritable report:\n" + prefs.initReport(), null);
        else if (!prefs.initReport().isEmpty()) DesktopLog.fatal("[prefs] fallback used:\n" + prefs.initReport(), null);
        startupPrefsOk = prefsOk;
        startupPrefsSummary = (prefsOk ? "写入成功(" + prefs.writeMode() + ")" : "写入失败") + " · " + prefs.dir()
                + (prefs.initReport().isEmpty() ? "" : "（已回退）");
        activeToken = prefs.get("clawsgo_token", "");
        tokenAgentSecret = prefs.get("agent_secret", "");
        localMode = Boolean.parseBoolean(prefs.get("local_mode", "false"));
        buildUi();
        DesktopLog.setUiSink(s -> SwingUtilities.invokeLater(() -> {
            if (statusLine == null) return;
            String l = s.replace('\n', ' ').trim();
            if (l.length() > 150) l = l.substring(0, 150) + "…";
            statusLine.setText(l);
        }));
        setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent e) { shutdown(); }
        });
        loadBounds();
        addComponentListener(new ComponentAdapter() {
            @Override public void componentResized(ComponentEvent e) { applyResponsive(); }
        });
        installF11();

        javax.swing.Timer ticker = new javax.swing.Timer(500, e -> updateUi());
        ticker.start();
        javax.swing.Timer autoConnect = new javax.swing.Timer(450, e -> {
            ((javax.swing.Timer)e.getSource()).stop();
            requestConnect("启动自动连接");
        });
        autoConnect.setRepeats(false);
        autoConnect.start();
        javax.swing.Timer autoOta = new javax.swing.Timer(1800, e -> {
            ((javax.swing.Timer)e.getSource()).stop();
            if (!otaBusy) checkOta(false);
        });
        autoOta.setRepeats(false);
        autoOta.start();
        javax.swing.Timer autoLogin = new javax.swing.Timer(2200, e -> {
            ((javax.swing.Timer)e.getSource()).stop();
            maybeAutoLoginOnStart();
        });
        autoLogin.setRepeats(false);
        autoLogin.start();
    }

    // ══════════════════════════════════════════════════════════════════
    // 界面
    // ══════════════════════════════════════════════════════════════════
    private void buildUi() {
        cards.setBackground(C_BG);
        cards.add(pageOf(buildHome()), "home");
        cards.add(pageOf(buildSettings()), "settings");
        cards.add(scrollPageOf(buildToken()), "token");
        setContentPane(cards);
        cardLayout.show(cards, "home");
    }

    private JPanel pageOf(JPanel column) {
        JPanel page = new JPanel(new GridBagLayout());
        page.setBackground(C_BG);
        GridBagConstraints g = new GridBagConstraints();
        g.gridx = 0; g.gridy = 0; g.weightx = 1; g.weighty = 1;
        g.anchor = GridBagConstraints.NORTH;
        page.add(column, g);
        pages.add(page);
        return page;
    }

    /** Token 分配页内容更长：用滚动版式页，保持同一列顺序与四档宽度。 */
    private JPanel scrollPageOf(JPanel column) {
        JScrollPane sp = new JScrollPane(column, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        sp.setBorder(null);
        sp.setOpaque(false);
        sp.getViewport().setOpaque(false);
        sp.getVerticalScrollBar().setUnitIncrement(16);
        JPanel page = new JPanel(new BorderLayout());
        page.setBackground(C_BG);
        page.add(sp, BorderLayout.CENTER);
        pages.add(page);
        return page;
    }

    private JPanel makeColumn() {
        JPanel col = new JPanel();
        col.setLayout(new BoxLayout(col, BoxLayout.Y_AXIS));
        col.setOpaque(false);
        col.setAlignmentX(Component.LEFT_ALIGNMENT);
        columns.add(col);
        return col;
    }

    static Font uiFont(int size, int style) { return new Font("Microsoft YaHei UI", style, size); }

    private static JLabel label(String text, int size, int style, Color color) {
        JLabel l = new JLabel(text);
        l.setFont(uiFont(size, style));
        l.setForeground(color);
        l.setAlignmentX(Component.LEFT_ALIGNMENT);
        return l;
    }

    private void addV(JPanel col, JComponent c, int topGap) {
        if (topGap > 0) {
            JPanel gap = new JPanel();
            gap.setOpaque(false);
            gap.setMaximumSize(new Dimension(Integer.MAX_VALUE, topGap));
            gap.setPreferredSize(new Dimension(1, topGap));
            gap.setAlignmentX(Component.LEFT_ALIGNMENT);
            col.add(gap);
        }
        c.setAlignmentX(Component.LEFT_ALIGNMENT);
        col.add(c);
    }

    private JButton flatButton(String text) {
        JButton b = new JButton(text);
        b.setFont(uiFont(14, Font.BOLD));
        b.setForeground(C_ACCENT);
        b.setBackground(C_BG);
        b.setOpaque(false);
        b.setContentAreaFilled(false);
        b.setBorderPainted(false);
        b.setFocusPainted(false);
        b.setBorder(new EmptyBorder(6, 4, 6, 4));
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        return b;
    }

    private JPanel buildHome() {
        JPanel col = makeColumn();
        JPanel head = new JPanel(new BorderLayout());
        head.setOpaque(false);
        head.add(label("CloudDSH", 32, Font.BOLD, C_TEXT), BorderLayout.WEST);
        JButton gear = flatButton("⚙");
        gear.setFont(new Font("Segoe UI Symbol", Font.PLAIN, 24));
        gear.setToolTipText("设置");
        gear.addActionListener(e -> showScreen("settings"));
        head.add(gear, BorderLayout.EAST);
        addV(col, head, 0);
        addV(col, label("连接状态", 12, Font.BOLD, C_MUTED), 30);

        JPanel mode = new JPanel(new GridLayout(1, 2, 8, 0));
        mode.setOpaque(false);
        mode.setMaximumSize(new Dimension(Integer.MAX_VALUE, 46));
        cloudModeBtn = new PillButton("云DSH", false);
        localModeBtn = new PillButton("本地DSH", false);
        cloudModeBtn.addActionListener(e -> setLocalMode(false));
        localModeBtn.addActionListener(e -> setLocalMode(true));
        mode.add(cloudModeBtn); mode.add(localModeBtn);
        addV(col, mode, 14);

        RoundedPanel card = new RoundedPanel(C_CARD, C_STROKE, 16);
        card.setLayout(new GridLayout(3, 1));
        card.setBorder(new EmptyBorder(4, 18, 4, 18));
        hostVal = statusRow(card, "云主机是否连接");
        dshVal = statusRow(card, "云主机 DSH 是否连上");
        homeVal = statusRow(card, "家中 DSH 是否连接");
        addV(col, card, 16);

        JPanel connRow = new JPanel(new BorderLayout(10, 0));
        connRow.setOpaque(false);
        connRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 54));
        spinner = new JProgressBar();
        spinner.setIndeterminate(true);
        spinner.setPreferredSize(new Dimension(28, 28));
        spinner.setVisible(false);
        connRow.add(spinner, BorderLayout.WEST);
        connectBtn = new PillButton("连接", true);
        connectBtn.addActionListener(e -> requestConnect("点连接"));
        connRow.add(connectBtn, BorderLayout.CENTER);
        addV(col, connRow, 22);

        openBtn = new PillButton("打开网页", false);
        openBtn.addActionListener(e -> onOpenWebClick());
        addV(col, openBtn, 10);

        statusLine = label("就绪", 11, Font.PLAIN, C_MUTED);
        addV(col, statusLine, 20);
        return col;
    }

    private JLabel statusRow(JPanel card, String title) {
        JPanel row = new JPanel(new BorderLayout());
        row.setOpaque(false);
        row.setBorder(new EmptyBorder(13, 0, 13, 0));
        row.add(label(title, 15, Font.PLAIN, C_TEXT), BorderLayout.WEST);
        JLabel v = label("未连接", 15, Font.BOLD, C_MUTED);
        row.add(v, BorderLayout.EAST);
        card.add(row);
        return v;
    }

    private JPanel buildSettings() {
        JPanel col = makeColumn();
        JButton back = flatButton("‹ 返回");
        back.addActionListener(e -> showScreen("home"));
        addV(col, back, 0);
        addV(col, label("设置", 30, Font.BOLD, C_TEXT), 4);
        prefsDirVal = label("配置目录：" + startupPrefsSummary, 11, Font.PLAIN, C_MUTED);
        prefsDirVal.setToolTipText("写入探针=" + (startupPrefsOk ? "成功" : "失败") + "  目录=" + prefs.dir());
        addV(col, prefsDirVal, 8);
        addV(col, label("账号与连接", 12, Font.BOLD, C_MUTED), 26);

        settingRow(col, "Token 分配", "查看与轮换", () -> showScreen("token"));
        settingRow(col, "版本号", "CloudDSH v" + DesktopInfo.VERSION_NAME + " (" + DesktopInfo.VERSION_CODE + ")", null);
        hostIdVal = settingRow(col, "云主机号", "未连接", null);
        otaStatusVal = settingRow(col, "检查更新", "点此检查", () -> checkOta(true));

        addV(col, label("调试日志上传网址", 13, Font.BOLD, C_TEXT), 22);
        logUrlField = new JTextField(prefs.get("log_url", DesktopInfo.DEFAULT_LOG_URL));
        logUrlField.setFont(uiFont(14, Font.PLAIN));
        logUrlField.setForeground(C_TEXT);
        logUrlField.setBackground(C_CARD);
        logUrlField.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(C_STROKE), new EmptyBorder(8, 10, 8, 10)));
        addV(col, logUrlField, 8);
        JButton save = flatButton("保存日志网址");
        save.addActionListener(e -> {
            String v = logUrlField.getText().trim();
            if (v.isEmpty()) v = DesktopInfo.DEFAULT_LOG_URL;
            prefs.put("log_url", v);
            log("[settings] 日志上传网址已保存");
            info("日志网址", "已保存日志上传网址");
        });
        addV(col, save, 2);

        JButton logOpen = flatButton("打开日志文件");
        logOpen.addActionListener(e -> {
            try {
                if (DesktopLog.file() != null && java.awt.Desktop.isDesktopSupported())
                    java.awt.Desktop.getDesktop().open(DesktopLog.file().toFile());
            } catch (Throwable t) { log("[settings] 打开日志失败: " + t); }
        });
        addV(col, logOpen, 16);
        return col;
    }

    private JLabel settingRow(JPanel col, String title, String value, Runnable action) {
        JPanel row = new JPanel(new BorderLayout());
        row.setOpaque(false);
        row.setBorder(new EmptyBorder(14, 0, 14, 0));
        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 52));
        row.setAlignmentX(Component.LEFT_ALIGNMENT);
        row.add(label(title, 16, Font.PLAIN, C_TEXT), BorderLayout.WEST);
        JLabel v = label(value, 14, Font.PLAIN, C_MUTED);
        row.add(v, BorderLayout.EAST);
        if (action != null) {
            row.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            row.addMouseListener(new MouseAdapter() {
                @Override public void mouseClicked(MouseEvent e) { action.run(); }
            });
        }
        col.add(row);
        JPanel sep = new JPanel();
        sep.setBackground(C_STROKE);
        sep.setMaximumSize(new Dimension(Integer.MAX_VALUE, 1));
        sep.setPreferredSize(new Dimension(1, 1));
        sep.setAlignmentX(Component.LEFT_ALIGNMENT);
        col.add(sep);
        return v;
    }

    private JPanel buildToken() {
        JPanel col = makeColumn();
        JButton back = flatButton("‹ 设置");
        back.addActionListener(e -> showScreen("settings"));
        addV(col, back, 0);
        addV(col, label("Token 分配", 30, Font.BOLD, C_TEXT), 4);
        autoLoginBox = new JCheckBox("启动时自动登录（无 clawsgo_token 时自动打开登录窗口）");
        autoLoginBox.setOpaque(false);
        autoLoginBox.setFont(uiFont(13, Font.PLAIN));
        autoLoginBox.setForeground(C_TEXT);
        autoLoginBox.setSelected(!"false".equalsIgnoreCase(prefs.get("auto_login_on_start", "true")));
        autoLoginBox.addItemListener(e -> prefs.put("auto_login_on_start", String.valueOf(autoLoginBox.isSelected())));
        addV(col, autoLoginBox, 8);

        // 自动登录：临时浏览器配置 + remote-debugging-port，CDP 轮询 localStorage 自动回填。
        // 用户只负责在弹出来的登录窗口里正常登录，不需要 F12 / Console / 复制粘贴。
        addV(col, label("自动登录（系统浏览器登录窗口）", 13, Font.BOLD, C_MUTED), 18);
        PillButton cgLogin = new PillButton("登录 ClawsGo", true);
        cgLogin.addActionListener(e -> startAutoLogin("clawsgo"));
        addV(col, cgLogin, 8);
        addV(col, helpArea("点上方按钮会弹出独立登录窗口（临时浏览器配置）。在窗口里用手机号 + 短信验证码 / 密码完成登录后，桌面端会自动读取 clawsgo_token、回填并保存，窗口随即关闭；无需 F12、Console 或粘贴。"), 6);
        loginStatusLabel = label("未登录（点上方按钮自动登录）", 12, Font.PLAIN, C_MUTED);
        addV(col, loginStatusLabel, 2);
        addV(col, label("clawsgo_token（自动回填）", 13, Font.BOLD, C_TEXT), 14);
        tokenField = new JTextField(activeToken);
        styleField(tokenField);
        addV(col, tokenField, 6);

        PillButton dsLogin = new PillButton("登录 DeepSeek 平台", true);
        dsLogin.addActionListener(e -> startAutoLogin("platform"));
        addV(col, dsLogin, 16);
        addV(col, helpArea("点上方按钮会弹出 DeepSeek 平台登录窗口。登录成功会自动读取 userToken、回填并保存，窗口随即关闭；无需 F12、Console 或粘贴。"), 6);
        addV(col, label("platform userToken（自动回填）", 13, Font.BOLD, C_TEXT), 14);
        platformTokenField = new JTextField(prefs.get("platform_token", ""));
        styleField(platformTokenField);
        addV(col, platformTokenField, 6);
        JButton save = new PillButton("保存 Token", true);
        save.addActionListener(e -> {
            activeToken = tokenField.getText().trim();
            prefs.put("clawsgo_token", activeToken);
            prefs.put("platform_token", normalizePlatformToken(platformTokenField.getText()));
            log("[token] Token 已保存到本机 prefs");
            info("Token 分配", "Token 已保存");
        });
        addV(col, save, 16);
        JButton refresh = new PillButton("查询 token_agent 状态", false);
        refresh.addActionListener(e -> refreshTokenStatus());
        addV(col, refresh, 10);
        tokenStatusArea = new JTextArea(5, 30);
        tokenStatusArea.setEditable(false);
        tokenStatusArea.setFont(uiFont(13, Font.PLAIN));
        tokenStatusArea.setForeground(C_TEXT);
        tokenStatusArea.setBackground(C_CARD);
        tokenStatusArea.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(C_STROKE), new EmptyBorder(8, 10, 8, 10)));
        tokenStatusArea.setText("连接后点这里查询 token_agent 状态。");
        addV(col, tokenStatusArea, 12);
        return col;
    }

    private JTextArea helpArea(String text) {
        JTextArea a = new JTextArea(text, 3, 24);
        a.setEditable(false);
        a.setFocusable(false);
        a.setLineWrap(true);
        a.setWrapStyleWord(true);
        a.setOpaque(false);
        a.setForeground(C_MUTED);
        a.setFont(uiFont(12, Font.PLAIN));
        a.setBorder(new EmptyBorder(0, 4, 0, 0));
        return a;
    }

    private void setLoginStatus(String text) {
        if (loginStatusLabel != null) loginStatusLabel.setText(text);
    }

    /** 点登录按钮：起临时 Edge/Chrome 窗口，CDP 自动读 localStorage；不要求用户 F12/粘贴。 */
    private void startAutoLogin(final String provider) {
        if (loginBusy) { setLoginStatus("已有登录窗口在运行，请先完成或关闭它"); setStatus("已有登录窗口在运行"); return; }
        final String label = "platform".equals(provider) ? "DeepSeek 平台" : "ClawsGo";
        loginBusy = true;
        setLoginStatus("正在打开 " + label + " 登录窗口…");
        setStatus("正在打开 " + label + " 登录窗口…");
        log("[login] 启动自动登录 provider=" + provider + " prefsDir=" + prefs.dir());
        BrowserLogin session = new BrowserLogin(provider, prefs, new BrowserLogin.Listener() {
            @Override public void onStatus(String m) {
                SwingUtilities.invokeLater(() -> { setLoginStatus(m); setStatus(m); log("[login] " + m); });
            }
            @Override public void onToken(String token) {
                log("[login] " + label + " 登录成功，自动读到 Token（len=" + token.length() + "，不打印）");
                SwingUtilities.invokeLater(() -> handleLoginToken(provider, token));
            }
            @Override public void onFinished(String err) {
                SwingUtilities.invokeLater(() -> {
                    loginBusy = false; loginSession = null;
                    if (err != null) {
                        log("[login] " + label + " 登录未完成: " + err);
                        setLoginStatus("未完成：" + err);
                        setStatus("登录未完成: " + err);
                        if (!err.contains("取消")) {
                            error("登录失败", err + (DesktopLog.file() == null ? "" : "\n\n日志：" + DesktopLog.file()));
                        }
                    } else {
                        log("[login] " + label + " 登录窗口已关闭");
                        setLoginStatus("已登录 " + label + "，Token 已自动回填并保存");
                    }
                });
            }
        });
        loginSession = session;
        new Thread(session::run, "browser-login-" + provider).start();
    }

    /** 自动登录拿到 token 后：回填字段 → 存 prefs → 回主页 → 自动连接。 */
    private void handleLoginToken(String provider, String token) {
        if ("platform".equals(provider)) {
            String pt = normalizePlatformToken(token);
            if (pt.isEmpty()) return;
            platformTokenField.setText(pt);
            prefs.put("platform_token", pt);
            log("[login] DeepSeek userToken 已自动回填并保存（len=" + pt.length() + "）");
            setLoginStatus("DeepSeek 平台登录成功，userToken 已自动回填并保存");
        } else {
            String t = token == null ? "" : token.trim();
            if (t.isEmpty()) return;
            activeToken = t;
            tokenField.setText(t);
            prefs.put("clawsgo_token", t);
            log("[login] clawsgo_token 已自动回填并保存（len=" + t.length() + "）");
            setLoginStatus("ClawsGo 登录成功，clawsgo_token 已自动回填并保存");
        }
        showScreen("home");
        setStatus("登录成功，Token 已自动保存，正在连接…");
        if (!connecting && !selfHealing && !localConnecting) requestConnect("登录成功自动连接");
    }

    /** 「启动时自动登录」开关（默认开）：无 clawsgo_token 时无需点按钮，自动拉起登录窗口。 */
    private void maybeAutoLoginOnStart() {
        if (!"true".equalsIgnoreCase(prefs.get("auto_login_on_start", "true"))) return;
        if (loginBusy || connecting || selfHealing || localConnecting) return;
        String t = activeToken == null ? "" : activeToken.trim();
        if (!t.isEmpty()) return;
        log("[login] 启动时自动登录：无 clawsgo_token → 自动打开 ClawsGo 登录窗口");
        startAutoLogin("clawsgo");
    }

    private static String normalizePlatformToken(String raw) {
        String v = raw == null ? "" : raw.trim();
        if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) v = v.substring(1, v.length() - 1);
        try {
            JSONObject j = new JSONObject(v);
            String x = j.optString("value", j.optString("token", ""));
            if (!x.isEmpty()) v = x;
        } catch (Throwable ignored) {}
        return v.trim().replace("\r", "").replace("\n", "");
    }

    private void styleField(JTextField f) {
        f.setFont(uiFont(14, Font.PLAIN));
        f.setForeground(C_TEXT);
        f.setBackground(C_CARD);
        f.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(C_STROKE), new EmptyBorder(8, 10, 8, 10)));
    }

    private void showScreen(String name) {
        cardLayout.show(cards, name);
        if (hostIdVal != null) hostIdVal.setText(hostId == null || hostId.isEmpty() ? "未连接" : hostId);
        updateUi();
    }

    private void applyResponsive() {
        int w = getContentPane().getWidth(), h = getContentPane().getHeight();
        if (w <= 0 || h <= 0) return;
        ResponsiveLayout.Metrics m = ResponsiveLayout.metrics(w, h);
        int maxW = Math.max(420, Math.min(m.maxWidth, w - 2 * m.sidePad));
        for (JPanel page : pages) page.setBorder(new EmptyBorder(m.top, m.sidePad, 16, m.sidePad));
        for (JPanel col : columns) {
            int prefH = Math.max(1, col.getPreferredSize().height);
            col.setMaximumSize(new Dimension(maxW, Integer.MAX_VALUE));
            col.setPreferredSize(new Dimension(maxW, prefH));
        }
        cards.revalidate();
        cards.repaint();
    }

    private void loadBounds() {
        int sw = Toolkit.getDefaultToolkit().getScreenSize().width;
        int sh = Toolkit.getDefaultToolkit().getScreenSize().height;
        int w = Integer.parseInt(prefs.get("win_w", "1080"));
        int h = Integer.parseInt(prefs.get("win_h", "780"));
        int x = Integer.parseInt(prefs.get("win_x", String.valueOf(Math.max(0, (sw - w) / 2))));
        int y = Integer.parseInt(prefs.get("win_y", String.valueOf(Math.max(0, (sh - h) / 2))));
        w = Math.max(640, Math.min(w, sw));
        h = Math.max(620, Math.min(h, sh));
        if (x < 0 || x > sw - 100) x = 0;
        if (y < 0 || y > sh - 100) y = 0;
        setBounds(x, y, w, h);
        setMinimumSize(new Dimension(640, 620));
        addWindowStateListener(e -> { if ((e.getNewState() & Frame.MAXIMIZED_BOTH) == 0) saveBounds(); });
    }

    private void saveBounds() {
        try {
            if ((getExtendedState() & Frame.MAXIMIZED_BOTH) != 0 || isFullScreen()) return;
            prefs.put("win_x", String.valueOf(getX()));
            prefs.put("win_y", String.valueOf(getY()));
            prefs.put("win_w", String.valueOf(getWidth()));
            prefs.put("win_h", String.valueOf(getHeight()));
        } catch (Throwable ignored) {}
    }

    private boolean isFullScreen() { return GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice().getFullScreenWindow() == this; }

    private void installF11() {
        JRootPane rp = getRootPane();
        rp.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke("F11"), "toggleFullScreen");
        rp.getActionMap().put("toggleFullScreen", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { toggleFullScreen(); }
        });
    }

    private void toggleFullScreen() {
        GraphicsDevice gd = GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice();
        try {
            if (gd.getFullScreenWindow() == this) {
                gd.setFullScreenWindow(null);
                if (windowedBounds != null) setBounds(windowedBounds);
            } else if (gd.isFullScreenSupported()) {
                windowedBounds = getBounds();
                gd.setFullScreenWindow(this);
            } else {
                setExtendedState((getExtendedState() & Frame.MAXIMIZED_BOTH) == 0 ? Frame.MAXIMIZED_BOTH : Frame.NORMAL);
            }
        } catch (Throwable t) { log("[ui] 全屏切换失败: " + t); }
    }

    private void shutdown() {
        try { saveBounds(); } catch (Throwable ignored) {}
        try { BrowserLogin l = loginSession; if (l != null) l.cancel(); } catch (Throwable ignored) {}
        try { if (ws != null) ws.close(1000, "exit"); } catch (Throwable ignored) {}
        try { if (otaDialog != null) otaDialog.dispose(); } catch (Throwable ignored) {}
        dispose();
        System.exit(0);
    }

    // ══════════════════════════════════════════════════════════════════
    // 基础状态 / 模式切换
    // ══════════════════════════════════════════════════════════════════
    private void log(String s) { DesktopLog.log(s); }
    private void info(String title, String msg) { JOptionPane.showMessageDialog(this, msg, title, JOptionPane.INFORMATION_MESSAGE); }
    private void error(String title, String msg) { JOptionPane.showMessageDialog(this, msg, title, JOptionPane.ERROR_MESSAGE); }
    private void setStatus(String s) { SwingUtilities.invokeLater(() -> { if (statusLine != null) statusLine.setText(s); }); }

    /** 2026-12-24/25 用户令：云主机保护窗口。禁 rebuildHost；不发送会重启云侧服务的 up.sh。 */
    private static boolean p35CloudFreeze() {
        try {
            java.util.Calendar c = java.util.Calendar.getInstance();
            return c.get(java.util.Calendar.YEAR) == 2026 && c.get(java.util.Calendar.MONTH) == java.util.Calendar.DECEMBER
                    && (c.get(java.util.Calendar.DAY_OF_MONTH) == 24 || c.get(java.util.Calendar.DAY_OF_MONTH) == 25);
        } catch (Throwable t) { return false; }
    }

    private void updateUi() {
        if (hostVal == null) return;
        boolean cloudBusy = connecting || selfHealing;
        boolean busy = cloudBusy || localConnecting;
        String host; Color hc;
        if (stepState[0] == ST_DONE) { host = "已连接"; hc = C_GREEN; }
        else if (stepState[0] == ST_FAILED) { host = "连接失败"; hc = C_RED; }
        else if (cloudBusy) { host = "连接中…"; hc = C_ACCENT; }
        else { host = "未连接"; hc = C_MUTED; }
        String dsh; Color dc;
        if (urlReady) { dsh = "已连接"; dc = C_GREEN; }
        else if (stepState[2] == ST_FAILED) { dsh = "连接失败"; dc = C_RED; }
        else if (cloudBusy) { dsh = "连接中…"; dc = C_ACCENT; }
        else if (stepState[2] == ST_RUNNING || stepState[1] == ST_DONE) { dsh = "启动中…"; dc = C_ACCENT; }
        else { dsh = "未连接"; dc = C_MUTED; }
        String home = localConnecting ? "连接中…" : (localReady ? "已连接" : "未连接");
        Color homeCol = localConnecting ? C_ACCENT : (localReady ? C_GREEN : C_MUTED);
        hostVal.setText(host); hostVal.setForeground(hc);
        dshVal.setText(dsh); dshVal.setForeground(dc);
        homeVal.setText(home); homeVal.setForeground(homeCol);
        if (hostIdVal != null) hostIdVal.setText(hostId == null || hostId.isEmpty() ? "未连接" : hostId);
        spinner.setVisible(busy);
        connectBtn.setText(busy ? "连接中…" : "连接");
        connectBtn.setEnabled(!busy);
        boolean canOpen = localMode ? (localReady && !localConnecting) : (urlReady && wsConnected && !refreshing);
        openBtn.setEnabled(canOpen);
        cloudModeBtn.setColors(!localMode ? C_PRIMARY : C_PILL, !localMode ? Color.WHITE : C_PILL_TEXT);
        localModeBtn.setColors(localMode ? C_PRIMARY : C_PILL, localMode ? Color.WHITE : C_PILL_TEXT);
    }

    private void setLocalMode(boolean local) {
        if (local == localMode) return;
        boolean inProgress = connecting || selfHealing || localConnecting;
        if (!inProgress) { applyLocalMode(local); return; }
        String current = localConnecting ? "家中DSH" : "云DSH";
        String target = local ? "本地DSH" : "云DSH";
        int ans = JOptionPane.showOptionDialog(this,
                "当前正在连接" + current + "。切换到" + target + "会停止当前连接。",
                "是否打断当前连接？", JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE,
                null, new String[]{"是", "否"}, "否");
        if (ans == 0) { cancelActiveConnection("切换连接方式→" + target); applyLocalMode(local); }
    }

    private void applyLocalMode(boolean local) {
        if (local == localMode) return;
        localMode = local;
        prefs.put("local_mode", String.valueOf(local));
        log("[p35] 连接方式选择=" + (local ? "本地DSH" : "云DSH"));
        updateUi();
    }

    /** 用户确认「是否打断当前连接？」= 是：让旧代次失效、关 WS、清状态；迟到的回调被 seq 拦掉。 */
    private void cancelActiveConnection(String reason) {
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
            connSeq++; pollGen++; tokenAgentGen++;
            connecting = false; selfHealing = false; polling = false; refreshing = false;
            awaitingAgentSecret = false; awaitingUpReady = false; upReady = false;
            opened = false; wsConnected = false;
            localReady = false; hostHealEligible = false; selfHealAttempts = 0;
            WebSocket old = ws; ws = null;
            if (old != null) { try { old.close(1000, "switch-cancel"); } catch (Throwable ignored) {} }
            urlReady = false; url = ""; hostId = ""; ticket = "";
            for (int i = 0; i < 3; i++) stepState[i] = ST_PENDING;
            log("[timing] CANCEL cloud connect (" + reason + ") seq=" + connSeq);
        }
        if (did) updateUi();
    }

    private void requestConnect(String source) {
        if (connecting || selfHealing || localConnecting) return;
        if (localMode) {
            if (stepState[0] != ST_DONE) {
                log("[p35] " + source + "：家中DSH 需先连接云主机（3500 中转），先启动云主机连接");
                setStatus("家中DSH要先连接云主机，正在连接…");
                beginConnect();
                return;
            }
            log("[p35] " + source + "：开始连接 本地DSH");
            startLocalConnect(false);
            return;
        }
        log("[p35] " + source + "：开始连接 云DSH");
        if (urlReady) urlReady = false;
        beginConnect();
    }

    private void onOpenWebClick() {
        if (connecting || selfHealing || localConnecting) { setStatus("还在连接中…"); return; }
        if (localMode) {
            if (!localReady) { setStatus("还没有连接本地 DSH，请先点连接"); return; }
            startLocalConnect(true);
            return;
        }
        if (!urlReady) { setStatus("还没有连接 DSH，请先点连接"); return; }
        if (ws == null || !wsConnected) { setStatus("终端连接已断开，请重新连接"); return; }
        startRefreshAndOpen();
    }

    // ══════════════════════════════════════════════════════════════════
    // ClawsGO API / 云连接
    // ══════════════════════════════════════════════════════════════════
    private static JSONObject apiData(JSONObject r) throws Exception {
        if (r.has("error") && !r.isNull("error")) throw new Exception("error: " + r.optJSONObject("error"));
        JSONObject d = r.optJSONObject("data");
        return d == null ? r : d;
    }

    private JSONObject rpc(String name, JSONObject p, int readTimeoutMs) throws Exception {
        String body = new JSONObject().put("data", p).toString();
        HttpURLConnection c = (HttpURLConnection) new URL(DesktopInfo.API + "/api/" + name).openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(15000);
        c.setReadTimeout(readTimeoutMs);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        String tk = activeToken == null ? "" : activeToken.trim();
        if (!tk.isEmpty()) c.setRequestProperty("Authorization", "Bearer " + tk);
        if (hostId != null && !hostId.isEmpty()) c.setRequestProperty("x-team-id", hostId);
        try { try (OutputStream o = c.getOutputStream()) { o.write(body.getBytes(StandardCharsets.UTF_8)); }
            StringBuilder sb = new StringBuilder();
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in != null) try (BufferedReader rd = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String l; while ((l = rd.readLine()) != null) sb.append(l);
            }
            String nt = c.getHeaderField("set-auth-token");
            if (nt != null && !nt.isEmpty()) {
                activeToken = nt;
                prefs.put("clawsgo_token", nt);
                SwingUtilities.invokeLater(() -> { if (tokenField != null) tokenField.setText(nt); });
            }
            return new JSONObject(sb.toString());
        } finally { try { c.disconnect(); } catch (Throwable ignored) {} }
    }
    private JSONObject rpc(String name, JSONObject p) throws Exception { return rpc(name, p, 30000); }
    private static String teamId(JSONObject d) throws Exception {
        JSONArray a = d.optJSONArray("teams"); if (a == null) a = d.optJSONArray("items");
        if (a == null || a.length() == 0) throw new Exception("getTeams: teams empty");
        JSONObject t = a.getJSONObject(0);
        return t.optString("id", t.optString("teamId", ""));
    }
    private static String hostIdOf(JSONObject h) {
        return h.optString("id", h.optString("hostId", ""));
    }

    private void beginConnect() { beginConnect(false); }
    private void beginConnect(boolean fromSelfHeal) {
        if (connecting || urlReady) return;
        if (p35CloudFreeze()) log("[safety] 云主机保护窗口(12/24-25)：允许连接/读/查；禁 rebuildHost，connect 将跳过 up.sh 只读 token");
        if (!fromSelfHeal) { selfHealing = false; selfHealAttempts = 0; hostHealEligible = false; }
        if (tokenField != null) activeToken = tokenField.getText().trim();
        activeToken = activeToken == null ? "" : activeToken.trim();
        prefs.put("clawsgo_token", activeToken);
        if (activeToken.isEmpty()) { log("[connect] 无 clawsgo_token"); setStatus("请先到设置→Token 分配 填入 ClawsGo Token"); return; }
        connSeq++; pollGen++; tokenAgentGen++;
        awaitingAgentSecret = false; tokenAgentSecret = "";
        selfHealAttempts = fromSelfHeal ? selfHealAttempts : 0;
        connecting = true; urlReady = false; opened = false; wsConnected = false; refreshing = false;
        polling = false; upReady = false; awaitingUpReady = false; upWaitTicks = 0; pollCount = 0;
        upSentField = false;
        localReady = false;
        synchronized (outBuf) { outBuf.setLength(0); }
        url = ""; hostId = ""; ticket = "";
        WebSocket old = ws; ws = null;
        if (old != null) { try { old.close(1000, "reconnect"); } catch (Throwable ignored) {} }
        for (int i = 0; i < 3; i++) stepState[i] = ST_PENDING;
        stepState[0] = ST_RUNNING;
        log("[flow] beginConnect desktop " + DesktopInfo.VERSION_NAME + " fromSelfHeal=" + fromSelfHeal);
        updateUi();
        new Thread(this::connect, "cloud-connect").start();
    }

    private void connect() {
        final int mySeq = connSeq;
        try {
            String tk = activeToken == null ? "" : activeToken.trim();
            if (tk.isEmpty()) { SwingUtilities.invokeLater(() -> { if (mySeq == connSeq) { connecting = false; updateUi(); } }); return; }
            // getTeams 里可能有多个团队；不能在第一个团队上就认定 hostId=teamId。
            // 遍历所有 team：teamId 只作 getHosts 的 x-team-id/参数，找到有 cloud host 的团队后再定 hostId。
            JSONObject teamsData = apiData(rpc("getTeams", new JSONObject()));
            JSONArray teams = teamsData.optJSONArray("teams");
            if (teams == null) teams = teamsData.optJSONArray("items");
            if (teams == null || teams.length() == 0) throw new Exception("getTeams: teams empty");
            String chosenTeam = null, chosenHost = null, offlineCloudTeam = null, offlineCloudHost = null;
            String fallbackAnyTeam = null, fallbackAnyHost = null;
            for (int ti = 0; ti < teams.length(); ti++) {
                if (mySeq != connSeq) return;
                JSONObject team = teams.getJSONObject(ti);
                String tid = team.optString("id", team.optString("teamId", ""));
                if (tid.isEmpty()) continue;
                hostId = tid; // 取 hosts 时 header x-team-id 用 teamId，绝不能把 teamId 当 hostId 带去 openHostView
                JSONObject hd;
                try {
                    hd = apiData(rpc("getHosts", new JSONObject().put("teamId", tid)));
                } catch (Throwable he) {
                    log("[team] getHosts team=" + tid + " failed: " + he.getMessage());
                    continue;
                }
                if (mySeq != connSeq) return;
                JSONArray hosts = hd.optJSONArray("hosts"); if (hosts == null) hosts = hd.optJSONArray("items");
                JSONObject cloudOnline = null, cloudAny = null, anyOnline = null;
                int hostCount = 0;
                if (hosts != null) {
                    hostCount = hosts.length();
                    for (int hi = 0; hi < hosts.length(); hi++) {
                        JSONObject h = hosts.getJSONObject(hi);
                        boolean isCloud = "cloud".equals(h.optString("kind"));
                        if (isCloud) hostHealEligible = true;
                        if (isCloud && cloudAny == null) cloudAny = h;
                        if (isCloud && h.optBoolean("online")) cloudOnline = h;
                        if (h.optBoolean("online") && anyOnline == null) anyOnline = h;
                    }
                } else if (hd.has("id")) {
                    hostCount = 1;
                    JSONObject h = hd;
                    boolean isCloud = "cloud".equals(h.optString("kind"));
                    if (isCloud) { hostHealEligible = true; cloudAny = h; if (h.optBoolean("online")) cloudOnline = h; }
                    if (h.optBoolean("online")) anyOnline = h;
                }
                log("[team] team=" + tid + " hosts=" + hostCount + " cloudOnline=" + (cloudOnline != null)
                        + " cloudAny=" + (cloudAny != null) + " anyOnline=" + (anyOnline != null));
                if (cloudOnline != null) { chosenTeam = tid; chosenHost = hostIdOf(cloudOnline); break; }
                if (cloudAny != null && offlineCloudHost == null) { offlineCloudTeam = tid; offlineCloudHost = hostIdOf(cloudAny); }
                if (anyOnline != null && fallbackAnyHost == null) { fallbackAnyTeam = tid; fallbackAnyHost = hostIdOf(anyOnline); }
            }
            if (chosenHost == null) { chosenTeam = offlineCloudTeam; chosenHost = offlineCloudHost; }
            if (chosenHost == null) { chosenTeam = fallbackAnyTeam; chosenHost = fallbackAnyHost; }
            if (chosenHost == null || chosenHost.isEmpty()) {
                hostId = "";
                log("[team] 已遍历 " + teams.length() + " 个团队，没有找到可用云主机");
                SwingUtilities.invokeLater(() -> { if (mySeq == connSeq) failFlow("未找到云主机（已遍历所有团队）"); });
                return;
            }
            hostId = chosenHost;
            log("teamId=" + chosenTeam + " hostId=" + hostId + " (cloud host chosen after scanning " + teams.length() + " team(s))");
            try { apiData(rpc("openHostView", new JSONObject().put("hostId", hostId))); log("openHostView ok"); }
            catch (Throwable he) { log("openHostView 失败（继续取票）: " + he); }
            if (mySeq != connSeq) return;
            JSONObject td = apiData(rpc("createTerminalTicket", new JSONObject().put("hostId", hostId).put("direct", false)));
            if (mySeq != connSeq) return;
            ticket = td.optString("ticket", "");
            String wsUrl = "wss://api.clawsgo.cn/terminal/ws?ticket=" + ticket + "&cols=80&rows=24";
            log("ticket 到手 len=" + ticket.length());
            SwingUtilities.invokeLater(() -> {
                if (mySeq != connSeq) return;
                stepState[0] = ST_DONE;
                stepState[1] = ST_RUNNING;
                updateUi();
            });
            Request req = new Request.Builder().url(wsUrl).build();
            ws = http.newWebSocket(req, new WebSocketListener() {
                @Override public void onOpen(WebSocket w, Response r) {
                    if (mySeq != connSeq) return;
                    wsConnected = true;
                    log("ws connected");
                    sendInput("\n");
                    javax.swing.Timer t = new javax.swing.Timer(1000, e -> {
                        ((javax.swing.Timer)e.getSource()).stop();
                        if (mySeq == connSeq) startUp();
                    });
                    t.setRepeats(false); t.start();
                }
                @Override public void onMessage(WebSocket w, String text) {
                    if (mySeq != connSeq) return;
                    try {
                        JSONObject j = new JSONObject(text);
                        String t = j.optString("t");
                        if ("data".equals(t)) {
                            byte[] raw = Base64.getMimeDecoder().decode(j.optString("d"));
                            String s = new String(raw, StandardCharsets.UTF_8);
                            boolean secretOut = captureAgentSecret(s);
                            if (!secretOut && !(s.contains("No such file") || s.trim().equals("cat /tmp/dsh_token.txt"))) log(s);
                            maybeStartUpOnPrompt(s);
                            feed(s);
                        } else if ("exit".equals(t) || "detached".equals(t)) log("[ws " + t + "]");
                    } catch (Throwable ignored) {}
                }
                @Override public void onFailure(WebSocket w, Throwable t, Response r) {
                    if (mySeq != connSeq) return;
                    wsConnected = false;
                    log("ws fail: " + t.getMessage());
                    SwingUtilities.invokeLater(() -> {
                        if (mySeq != connSeq) return;
                        if (opened) { updateUi(); return; }
                        if (refreshing) refreshFailed("终端连接已断开，请返回主界面重新连接");
                        else failFlow("终端连接失败，请点击「连接」重试");
                    });
                }
                @Override public void onClosed(WebSocket w, int code, String reason) {
                    if (mySeq != connSeq) return;
                    wsConnected = false;
                    log("ws closed " + code);
                    SwingUtilities.invokeLater(() -> {
                        if (mySeq != connSeq) return;
                        if (opened) { updateUi(); return; }
                        if (refreshing) refreshFailed("终端连接已断开，请返回主界面重新连接");
                        else failFlow("终端连接已关闭，请点击「连接」重试");
                    });
                }
            });
        } catch (Throwable t) {
            log("connect 失败: " + t);
            final String em = String.valueOf(t.getMessage());
            SwingUtilities.invokeLater(() -> {
                if (mySeq != connSeq) return;
                if (looksLikeClawsgoAuthError(em)) {
                    connecting = false; polling = false;
                    log("[auth] ClawsGO API 认证失败 → 请检查设置→Token 分配");
                    setStatus("ClawsGo Token 登录失效，请重新填写");
                    updateUi();
                } else failFlow("连接失败，请检查网络后重试");
            });
        }
    }

    private static boolean looksLikeClawsgoAuthError(String msg) {
        String s = msg == null ? "" : msg.toLowerCase(Locale.ROOT);
        return s.contains("401") || s.contains("403") || s.contains("unauth") || s.contains("unauthorized")
                || s.contains("token") || s.contains("expired") || s.contains("invalid") || s.contains("forbidden");
    }

    private void failFlow(String detail) {
        log("[fail] " + detail);
        setStatus(detail);
        if (selfHealing) return;
        if (startHostSelfHeal(detail)) return;
        connecting = false; polling = false;
        for (int i = 0; i < 3; i++) if (stepState[i] == ST_RUNNING) { stepState[i] = ST_FAILED; break; }
        updateUi();
    }

    private boolean startHostSelfHeal(String why) {
        if (p35CloudFreeze()) {
            log("[safety] 云主机保护窗口(12/24-25)：禁止 rebuildHost 自愈，已拦截（" + why + "）");
            return false;
        }
        if (selfHealing || selfHealAttempts >= 1) return false;
        if (!hostHealEligible) return false;
        final String hid = hostId;
        if (hid == null || hid.isEmpty()) return false;
        selfHealAttempts++; selfHealing = true; connecting = false; polling = false; urlReady = false; opened = false;
        if (refreshing) { refreshing = false; pollGen++; }
        final int mySeq = connSeq;
        log("[heal] 云主机不可达（" + why + "）→ 调 rebuildHost hostId=" + hid);
        stepState[0] = ST_RUNNING; stepState[1] = ST_PENDING; stepState[2] = ST_PENDING;
        setStatus("云主机不可达，正在自愈：重建云主机…");
        updateUi();
        new Thread(() -> runHostSelfHeal(mySeq, hid, why), "host-heal").start();
        return true;
    }

    private void runHostSelfHeal(final int seq, final String hid, final String why) {
        try {
            if (p35CloudFreeze()) { log("[safety] 云主机保护窗口：runHostSelfHeal 拒绝调用 rebuildHost"); return; }
            log("[heal] 调用 rebuildHost（最长等 5 分钟）…");
            apiData(rpc("rebuildHost", new JSONObject().put("hostId", hid), 300000));
            boolean active = false; String lastEngine = "";
            long started = System.currentTimeMillis();
            while (seq == connSeq && System.currentTimeMillis() - started < 240000L) {
                try {
                    JSONObject st = apiData(rpc("getHostStatus", new JSONObject().put("hostId", hid)));
                    JSONObject eng = st.optJSONObject("engine");
                    lastEngine = eng == null ? "(null)" : eng.optString("state", "");
                    if ("active".equals(lastEngine)) { active = true; break; }
                } catch (Throwable e) { log("[heal] getHostStatus 轮询异常: " + e.getMessage()); }
                Thread.sleep(2000);
            }
            if (seq != connSeq) return;
            if (!active) {
                final String le = lastEngine;
                log("[heal] 等待 engine active 超时（last=" + le + "）");
                SwingUtilities.invokeLater(() -> { if (seq == connSeq) { selfHealing = false; failFlow("云主机自愈超时（engine=" + le + "）"); } });
                return;
            }
            log("[heal] engine=active → 自动重新连接");
            SwingUtilities.invokeLater(() -> { if (seq != connSeq) return; selfHealing = false; beginConnect(true); });
        } catch (Throwable t) {
            log("[heal] rebuildHost/等待失败: " + t);
            if (seq == connSeq) SwingUtilities.invokeLater(() -> { selfHealing = false; failFlow("云主机自愈失败: " + t.getMessage()); });
        }
    }

    // ══════════════════════════════════════════════════════════════════
    // 终端读取 / 启动 up.sh（保护窗口只读）
    // ══════════════════════════════════════════════════════════════════
    private void sendInput(String s) {
        WebSocket w = ws;
        if (w == null) return;
        String b64 = Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
        try { w.send("{\"t\":\"input\",\"d\":\"" + b64 + "\"}"); } catch (Throwable ignored) {}
    }

    private synchronized void startUp() {
        if (opened || upSentFlag()) return;
        setUpSent(true);
        upRetried = false; polling = true; pollCount = 0;
        if (p35CloudFreeze()) {
            upRetried = true;
            awaitingUpReady = false; upReady = true; upStartedAt = 0L; upWaitTicks = 0;
            synchronized (outBuf) { outBuf.setLength(0); }
            log("[safety] 云主机保护窗口(12/24-25)：跳过 bash ~/up.sh（会重启云侧服务），改为只读 cat /tmp/dsh_token.txt");
            sendInput("cat /tmp/dsh_token.txt\n");
            schedulePoll(1500);
            return;
        }
        awaitingUpReady = true; upReady = false; upStartedAt = System.currentTimeMillis(); upWaitTicks = 0;
        log("[up] send bash ~/up.sh（等 __UP_READY__ 后才读 token）");
        sendInput("bash ~/up.sh\n");
        schedulePoll(700);
    }
    // upSent 是方法名用不了字段；用这两个小桥接保持与手机字段同名。
    private volatile boolean upSentField = false;
    private boolean upSentFlag() { return upSentField; }
    private void setUpSent(boolean v) { upSentField = v; }
    private volatile boolean upRetried = false;

    private void maybeStartUpOnPrompt(String s) {
        if (opened || upSentFlag()) return;
        String t = s.replace("\r", "").replace("\u001b", "");
        if (t.endsWith("$ ") || t.endsWith("# ") || t.endsWith("$") || t.endsWith("#") || t.contains("\n$ ") || t.contains("\n# ")) startUp();
    }

    private void schedulePoll(long delayMs) {
        final int gen = pollGen;
        javax.swing.Timer t = new javax.swing.Timer((int)delayMs, e -> {
            ((javax.swing.Timer)e.getSource()).stop();
            if (gen == pollGen) pollOnce();
        });
        t.setRepeats(false);
        t.start();
    }

    private void pollOnce() {
        if (opened || ws == null) return;
        if (!connecting && !polling) return;
        if (refreshing && pollCount >= REFRESH_MAX_POLLS) {
            polling = false;
            log("[refresh] 读取最新 token URL 超时");
            refreshFailed("读取最新链接超时，请重试");
            return;
        }
        if (!refreshing && awaitingUpReady) {
            long waited = System.currentTimeMillis() - upStartedAt;
            if (waited > 15000L) {
                // 兜底：up.sh 可能没执行/提前退出/输出没带 __UP_READY__；3300/3400/3500 服务在听时
                // 直接 cat /tmp/dsh_token.txt 也能拿 DSH URL。不再死等 __UP_READY__。
                awaitingUpReady = false; upReady = true; upRetried = true; pollCount = 0;
                log("[up] 等待 __UP_READY__ " + waited + "ms 未出现 → 兜底直接 cat /tmp/dsh_token.txt（不再重发 up.sh）");
                sendInput("cat /tmp/dsh_token.txt\n");
                schedulePoll(700);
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
        final String found; final boolean asRefresh;
        synchronized (outBuf) {
            if (opened) return;
            outBuf.append(s);
            if (!refreshing && !upReady) {
                int mi = outBuf.indexOf("__UP_READY__");
                if (mi < 0) { if (outBuf.length() > 4000) outBuf.delete(0, outBuf.length() - 2000); return; }
                upReady = true; awaitingUpReady = false;
                outBuf.delete(0, mi + "__UP_READY__".length());
                log("[up] 看到 __UP_READY__ → 开始读取 /tmp/dsh_token.txt");
            }
            String u = extractDshUrl(outBuf);
            if (u == null) { if (outBuf.length() > 4000) outBuf.delete(0, outBuf.length() - 2000); return; }
            asRefresh = refreshing;
            opened = true;
            found = u;
        }
        final int gen = connSeq;
        if (asRefresh) {
            log("OPEN(fresh) " + found);
            SwingUtilities.invokeLater(() -> { if (gen == connSeq && refreshing) onRefreshUrlReady(found); });
        } else {
            log("OPEN " + found);
            SwingUtilities.invokeLater(() -> { if (gen == connSeq) onDshUrlReady(found); });
        }
    }

    private void onDshUrlReady(String found) {
        if (!isCompleteDshUrl(found)) { log("忽略不完整 URL（缺少 ?token=...），继续等待"); return; }
        String cleanFound = canonicalDshUrl(found);
        if (!isCompleteDshUrl(cleanFound)) cleanFound = found;
        url = cleanFound; urlReady = true; connecting = false; selfHealing = false;
        selfHealAttempts = 0;
        stepState[1] = ST_DONE; stepState[2] = ST_DONE;
        log("[ready] " + cleanFound.replaceAll("token=[^&]+", "token=***") + " （UI 已连接）");
        setStatus("已连接 DSH，可点「打开网页」");
        updateUi();
        if (localMode) {
            log("[p35] 云主机已连接（家中DSH 的 3500 中转前提已满足）；请再点一次「连接」进入家中DSH");
            setStatus("云主机已连接，请再点「连接」进入家中DSH");
        }
        startTokenAgentAfterLink();
    }

    // ══════════════════════════════════════════════════════════════════
    // token_agent secret
    // ══════════════════════════════════════════════════════════════════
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
            tokenAgentBase = b; tokenAgentSecret = ""; awaitingAgentSecret = true;
            final int gen = tokenAgentGen;
            log("[token] 读取 /tmp/token_agent.secret base=" + b);
            sendInput("cat /tmp/token_agent.secret\n");
            scheduleSecretRetry(gen, 1);
        } catch (Throwable t) { log("[token] 启动 token-agent 读取失败: " + t); }
    }

    private void scheduleSecretRetry(final int gen, final int attempt) {
        javax.swing.Timer t = new javax.swing.Timer(4000, e -> {
            ((javax.swing.Timer)e.getSource()).stop();
            if (gen != tokenAgentGen || !awaitingAgentSecret || attempt > 3) return;
            log("[token] 尚未拿到 secret，重试 cat（第 " + attempt + " 次）");
            sendInput("cat /tmp/token_agent.secret\n");
            scheduleSecretRetry(gen, attempt + 1);
        });
        t.setRepeats(false);
        t.start();
    }

    private boolean captureAgentSecret(String s) {
        if (!awaitingAgentSecret || s == null) return false;
        try {
            for (String line : s.split("[\\r\\n]+")) {
                String t = line.trim();
                if (!t.matches("[A-Za-z0-9_\\-]+") && t.length() > 48 && t.substring(0, 48).matches("[0-9a-fA-F]{48}")) {
                    t = t.substring(0, 48);
                }
                if (t.length() >= 16 && t.length() <= 200 && t.matches("[A-Za-z0-9_\\-]+")) {
                    tokenAgentSecret = t; awaitingAgentSecret = false;
                    prefs.put("agent_secret", t);
                    log("[token] token_agent.secret 已读取（长度 " + t.length() + "，不打印）");
                    final int gen = tokenAgentGen;
                    lastAgentState = "";
                    scheduleAgentPoll(gen);
                    return true;
                }
            }
            return s.contains("cat /tmp/token_agent.secret") || s.contains("token_agent.secret");
        } catch (Throwable t) { return false; }
    }

    /** 拿到 token_agent.secret 后每 ~2s 轮询 /__token/status；WAITING_KEY 时自动建 DeepSeek API key 并 setKey。 */
    private void scheduleAgentPoll(final int gen) {
        javax.swing.Timer t = new javax.swing.Timer(2000, ev -> {
            ((javax.swing.Timer)ev.getSource()).stop();
            if (gen != tokenAgentGen) return;
            final String base = tokenAgentBase, secret = tokenAgentSecret;
            if (base == null || base.isEmpty() || secret == null || secret.isEmpty()) return;
            new Thread(() -> {
                JSONObject st = null; Throwable err = null;
                try { st = DshTokenAgent.status(base, secret); } catch (Throwable x) { err = x; }
                if (gen == tokenAgentGen) {
                    if (err != null) {
                        log("[token] /__token/status 失败: " + err.getMessage());
                    } else {
                        try { handleAgentStatus(gen, st); } catch (Throwable x) { log("[token] handle status error: " + x); }
                    }
                }
                if (gen == tokenAgentGen) scheduleAgentPoll(gen);
            }, "token-status").start();
        });
        t.setRepeats(false);
        t.start();
    }

    private void handleAgentStatus(int gen, JSONObject st) {
        if (gen != tokenAgentGen || st == null) return;
        String state = st.optString("state", "");
        boolean hasKey = st.optBoolean("hasKey", false);
        String keyFp = st.optString("keyFp", "");
        long epoch = st.optLong("reportEpoch", st.optLong("epoch", 0));
        double spent = st.optDouble("spentCny", 0d);
        double threshold = st.optDouble("reportThreshold", st.optDouble("threshold", 0.8d));
        String reason = st.optString("reason", "");
        if (!state.equals(lastAgentState)) {
            log("[token] /__token/status state=" + state + " hasKey=" + hasKey + " keyFp=" + keyFp
                    + " epoch=" + epoch + " spentCny=" + spent + " threshold=" + threshold + " reason=" + reason);
            lastAgentState = state;
        }
        if ("ACTIVE".equals(state)) {
            // 云端已经用了我们的 key；清掉待用候选，等下次云端 WAITING_KEY 再建新 key。
            pendingPlatformKeyRaw = ""; pendingPlatformKeyFp = ""; lastPlatformErr = "";
            return;
        }
        if ("WAITING_KEY".equals(state) || "REPORTED".equals(state)) {
            if (platformKeyBusy) return;
            platformKeyBusy = true;
            try { ensurePlatformKeyAndSet(gen, keyFp); }
            finally { platformKeyBusy = false; }
        }
    }

    /** 平台 token 在 prefs → 平台 getDefaultProjectId/createApiKey → token_agent POST /__token/key。 */
    private void ensurePlatformKeyAndSet(int gen, String currentKeyFp) {
        if (gen != tokenAgentGen) return;
        String pt = normalizePlatformToken(prefs.get("platform_token", ""));
        if (pt.isEmpty()) {
            if (!"no_platform_token".equals(lastPlatformErr)) {
                log("[token] 云端 WAITING_KEY，但没有 platform_token（先登录 DeepSeek 平台）");
                lastPlatformErr = "no_platform_token";
            }
            return;
        }
        if (pendingPlatformKeyRaw.isEmpty()) {
            long now = System.currentTimeMillis();
            if (now - lastPlatformKeyAttempt < 5000L) return; // 失败重试冷却，避免 2s 一窝蜂建 key
            lastPlatformKeyAttempt = now;
            try {
                String name = "cdsh-desktop-" + Long.toString(now, 36);
                String projectId = null;
                try { projectId = DeepSeekPlatform.getDefaultProjectId(pt); }
                catch (Throwable t) { log("[token] project/list 失败（继续不带 project_id 试）: " + t.getMessage()); }
                JSONObject ak = DeepSeekPlatform.createApiKey(pt, name, projectId);
                String raw = ak.optString("sensitive_id", "");
                if (raw.isEmpty()) raw = ak.optString("key", "");
                if (raw.isEmpty()) throw new Exception("create api_key 响应没有 sensitive_id");
                pendingPlatformKeyRaw = raw;
                pendingPlatformKeyFp = DshTokenAgent.fingerprint(raw);
                lastPlatformErr = "";
                log("[token] 已创建 platform key name=" + name + " fp=" + pendingPlatformKeyFp + "（不打印 raw key）");
            } catch (Throwable e) {
                String msg = String.valueOf(e.getMessage());
                if (!msg.equals(lastPlatformErr)) log("[token] 创建 platform key 失败: " + msg);
                lastPlatformErr = msg;
                return;
            }
        }
        if (gen != tokenAgentGen) return;
        try {
            JSONObject resp = DshTokenAgent.setKey(tokenAgentBase, tokenAgentSecret, pendingPlatformKeyRaw);
            log("[token] POST /__token/key → ok=" + resp.optBoolean("ok", false) + " state=" + resp.optString("state")
                    + " keyFp=" + resp.optString("keyFp") + " keySeq=" + resp.optInt("keySeq")
                    + " unchanged=" + resp.optBoolean("unchanged", false) + " newKeyFp=" + pendingPlatformKeyFp);
            lastPlatformErr = "";
            lastAgentState = ""; // 让下一轮 status 的变化（ACTIVE）完整打印
        } catch (Throwable e) {
            String msg = String.valueOf(e.getMessage());
            log("[token] POST /__token/key 失败: " + msg);
            if (msg.contains("409") || msg.contains("stale_key")) {
                pendingPlatformKeyRaw = ""; pendingPlatformKeyFp = "";
                log("[token] setKey stale_key → 已弃用该候选 key，下次 status 会重建");
            }
            lastPlatformErr = msg;
        }
    }

    private boolean requestFreshAgentSecret(String why) {
        if (ws == null || !wsConnected) { log("[token] 无法重读 token_agent.secret（云终端 WS 未连接）: " + why); return false; }
        tokenAgentGen++; tokenAgentSecret = ""; awaitingAgentSecret = true;
        final int gen = tokenAgentGen;
        log("[token] 重读 /tmp/token_agent.secret（" + why + "）");
        sendInput("cat /tmp/token_agent.secret\n");
        scheduleSecretRetry(gen, 1);
        return true;
    }

    private String awaitFreshAgentSecret(final int myLocalGen, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (myLocalGen != localConnectGen) return null;
            String s = tokenAgentSecret;
            if (s != null && !s.trim().isEmpty()) return s.trim();
            try { Thread.sleep(100L); } catch (InterruptedException e) { return null; }
        }
        return null;
    }

    private static boolean looksLikeTokenAgentAuthError(Throwable t) {
        String m = t == null || t.getMessage() == null ? "" : t.getMessage().toLowerCase(Locale.ROOT);
        return m.contains("401") || m.contains("unauthorized") || m.contains("x-token-agent-secret") || m.contains("bad or missing");
    }

    // ══════════════════════════════════════════════════════════════════
    // 打开网页：只系统默认浏览器 + 门禁取码
    // ══════════════════════════════════════════════════════════════════
    private void startRefreshAndOpen() {
        if (refreshing) return;
        if (url == null || url.isEmpty() || !urlReady) { setStatus("DSH 还没有就绪，请先连接"); return; }
        if (ws == null || !wsConnected) { setStatus("终端连接已断开，请先重新连接"); return; }
        refreshing = true; opened = false; polling = true; pollCount = 0; pollGen++;
        upReady = true;
        synchronized (outBuf) { outBuf.setLength(0); }
        log("[refresh] 读取 /tmp/dsh_token.txt 获取最新 token URL");
        sendInput("cat /tmp/dsh_token.txt\n");
        schedulePoll(5000);
    }

    private void onRefreshUrlReady(String fresh) {
        if (!refreshing) return;
        refreshing = false; opened = true; polling = false; connecting = false;
        String clean = canonicalDshUrl(fresh);
        if (!isCompleteDshUrl(clean)) clean = fresh;
        url = clean; urlReady = true;
        log("[refresh] 已拿到最新链接，立即打开");
        updateUi();
        chooseOpen(clean);
    }

    private void refreshFailed(String msg) {
        refreshing = false; polling = false; opened = true; pollGen++;
        log("[refresh] " + msg);
        setStatus(msg);
        if (startHostSelfHeal("刷新最新链接失败: " + msg)) return;
        stepState[2] = ST_FAILED;
        updateUi();
    }

    private void chooseOpen(String u) {
        if (!isCompleteDshUrl(u)) { log("打开中止：URL 不完整或缺少 ?token=..."); setStatus("链接不完整，已取消打开"); return; }
        log("[open] 手动打开：经 3300 前门取码（client=phone），用系统默认浏览器");
        performDoorOpen(u, "手动路径");
    }

    private static int probeFrontMode(String targetUrl) {
        HttpURLConnection c = null;
        try {
            URI tu = URI.create(targetUrl);
            String probe = tu.getScheme() + "://" + tu.getRawAuthority() + "/";
            c = (HttpURLConnection) new URL(probe).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setUseCaches(false);
            c.setConnectTimeout(3000);
            c.setReadTimeout(4000);
            c.setRequestMethod("GET");
            c.setRequestProperty("Cache-Control", "no-cache");
            int code = c.getResponseCode();
            if (code == 401 || code == 200) return FRONT_DIRECT;
            if (code != 403) return FRONT_UNKNOWN;
            InputStream es = c.getErrorStream();
            if (es == null) return FRONT_UNKNOWN;
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(es, StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null && sb.length() < 800) sb.append(line);
            }
            return sb.indexOf("DOOR_DENIED") >= 0 ? FRONT_DOOR : FRONT_UNKNOWN;
        } catch (Throwable ignored) { return FRONT_UNKNOWN; }
        finally { if (c != null) try { c.disconnect(); } catch (Throwable ignored) {} }
    }

    private void performDoorOpen(final String targetUrl, final String why) {
        final String secret = tokenAgentSecret;
        final String base = tokenAgentBase;
        if (secret == null || secret.isEmpty() || base == null || base.isEmpty()) {
            log("[door] 还没有 token-agent secret，无法取码；请稍后重试或重新连接");
            setStatus("还没有取码密钥，请稍等后重试");
            return;
        }
        final int gen = tokenAgentGen;
        new Thread(() -> {
            try {
                long readyStart = System.currentTimeMillis();
                int probes = 0; boolean publicReady = false, directMode = false;
                while (System.currentTimeMillis() - readyStart < 90000L) {
                    if (gen != tokenAgentGen) return;
                    probes++;
                    int mode = probeFrontMode(targetUrl);
                    if (mode == FRONT_DOOR) { publicReady = true; break; }
                    if (mode == FRONT_DIRECT) { directMode = true; break; }
                    if (probes == 1 || probes % 10 == 0) log("[door] 等公网 3300 就绪 probe=" + probes + " waited=" + (System.currentTimeMillis() - readyStart) + "ms");
                    try { Thread.sleep(700L); } catch (InterruptedException ie) { return; }
                }
                if (gen != tokenAgentGen) return;
                if (directMode) {
                    log("[door] 3300 当前 401/200（DSH-direct 兜底），直接打开带 token URL");
                    SwingUtilities.invokeLater(() -> { if (gen == tokenAgentGen) openInBrowser(targetUrl, why + "-direct"); });
                    return;
                }
                if (!publicReady) throw new Exception("公网 3300 门禁未就绪（90s 超时）");
                JSONObject r = DshTokenAgent.doorCode(base, secret);
                String code = r.optString("code", "");
                if (code.isEmpty()) throw new Exception("door code 为空");
                URI t = URI.create(targetUrl);
                String nextPath = t.getRawPath();
                if (nextPath == null || nextPath.isEmpty()) nextPath = "/";
                if (t.getRawQuery() != null) nextPath += "?" + t.getRawQuery();
                long cb = System.currentTimeMillis();
                nextPath += (nextPath.contains("?") ? "&" : "?") + "_cb=" + cb;
                String origin = t.getScheme() + "://" + t.getRawAuthority();
                final String enter = origin + "/__door/enter?client=pc&code="
                        + URLEncoder.encode(code, StandardCharsets.UTF_8)
                        + "&next=" + URLEncoder.encode(nextPath, StandardCharsets.UTF_8) + "&_cb=" + cb;
                log("[door] 取码成功 counter=" + r.optInt("counter", -1) + "，前门链接已取到");
                SwingUtilities.invokeLater(() -> { if (gen == tokenAgentGen) openInBrowser(enter, why); });
            } catch (Throwable e) {
                log("[door] 取码/打开失败: " + e.getMessage());
                setStatus("前门取码失败: " + e.getMessage());
            }
        }, "door-open").start();
    }

    private void openInBrowser(String targetUrl, String why) {
        try {
            log("[open] 系统默认浏览器打开（" + why + "）");
            try { Desktop.getDesktop().browse(URI.create(targetUrl)); }
            catch (Throwable t) {
                new ProcessBuilder("rundll32.exe", "url.dll,FileProtocolHandler", targetUrl).start();
            }
            setStatus("已交给系统默认浏览器");
        } catch (Throwable e) {
            log("[open] 打开系统浏览器失败: " + e);
            setStatus("打不开系统浏览器: " + e.getMessage());
        }
        updateUi();
    }

    // ══════════════════════════════════════════════════════════════════
    // 本地 DSH（3500 前门）：先云主机 → 取 secret → probeFrontMode → doorCode → enter/根
    // ══════════════════════════════════════════════════════════════════
    private void startLocalConnect(final boolean openAfter) {
        if (localConnecting || connecting || selfHealing) return;
        if (stepState[0] != ST_DONE) {
            log("[local] 拒绝：云主机尚未连接（家中DSH 经云主机 3500 中转，必须先连云主机）");
            setStatus("家中DSH要先连接云主机"); return;
        }
        String sec = tokenAgentSecret == null ? "" : tokenAgentSecret.trim();
        if (sec.isEmpty()) sec = prefs.get("agent_secret", "").trim();
        if (sec.isEmpty()) {
            log("[local] 尚无 token-agent secret；请先连接云DSH");
            setStatus("本地 DSH 需要先连接一次云DSH以获取取码密钥"); return;
        }
        final String fallbackSecret = sec;
        final boolean refreshAtStart = ws != null && wsConnected;
        if (refreshAtStart) requestFreshAgentSecret("本地DSH连接前刷新");
        final int myGen = ++localConnectGen;
        localConnecting = true; localReady = false; updateUi();
        log("[local] 开始连接 本地DSH openAfter=" + openAfter);
        new Thread(() -> {
            String target = null, err = null; boolean ok = false;
            try {
                String secret = fallbackSecret;
                if (refreshAtStart) {
                    String fresh = awaitFreshAgentSecret(myGen, 5000L);
                    if (myGen != localConnectGen) return;
                    if (fresh != null && !fresh.isEmpty()) { secret = fresh; log("[local] 已从云终端重读 token_agent.secret（长度 " + secret.length() + "）"); }
                    else log("[local] 重读 token_agent.secret 超时，先用缓存值试");
                }
                if (myGen != localConnectGen) return;
                int front = probeFrontMode(DesktopInfo.LOCAL_DSH_ORIGIN + "/");
                if (myGen != localConnectGen) return;
                if (front == FRONT_DIRECT) {
                    target = DesktopInfo.LOCAL_DSH_ORIGIN + "/"; ok = true;
                    log("[local] 3500 当前 DSH-direct，直接打开 /");
                } else if (front == FRONT_DOOR) {
                    JSONObject r = null;
                    for (int attempt = 0; attempt < 3; attempt++) {
                        if (myGen != localConnectGen) return;
                        try { r = DshTokenAgent.doorCode(DesktopInfo.LOCAL_AGENT_BASE, secret); break; }
                        catch (Throwable te) {
                            if (attempt < 2 && looksLikeTokenAgentAuthError(te)) {
                                log("[local] 取码 401/未授权 → 重读云终端 /tmp/token_agent.secret 后重试（第" + (attempt + 1) + "次）: " + te.getMessage());
                                if (!requestFreshAgentSecret("本地DSH取码401重试")) throw te;
                                String ns = awaitFreshAgentSecret(myGen, 5000L);
                                if (myGen != localConnectGen) return;
                                if (ns == null || ns.isEmpty()) throw te;
                                secret = ns; continue;
                            }
                            throw te;
                        }
                    }
                    if (r == null) throw new Exception("door code 重试后仍失败");
                    String code = r.optString("code", "");
                    if (code.isEmpty()) throw new Exception("door code 为空");
                    long cb = System.currentTimeMillis();
                    target = DesktopInfo.LOCAL_DSH_ORIGIN + "/__door/enter?client=pc&code="
                            + URLEncoder.encode(code, StandardCharsets.UTF_8) + "&next=%2F&_cb=" + cb;
                    ok = true;
                    log("[local] 3500 door 模式，取码 counter=" + r.optInt("counter", -1) + "，准备开门");
                } else err = "3500 入口不可达或正在重启";
            } catch (Throwable t) { err = String.valueOf(t.getMessage()); }
            final String ft = target, fe = err; final boolean fok = ok;
            if (myGen != localConnectGen) return;
            SwingUtilities.invokeLater(() -> {
                if (myGen != localConnectGen) return;
                localConnecting = false;
                if (fok) {
                    localReady = true;
                    log("[local] 本地 DSH 准备就绪");
                    setStatus("家中DSH 已连接");
                    updateUi();
                    if (openAfter && ft != null) openInBrowser(ft, "本地DSH");
                } else {
                    localReady = false;
                    log("[local] 本地 DSH 连接失败: " + fe);
                    setStatus("本地 DSH 连接失败: " + fe);
                    error("本地 DSH", "本地 DSH 连接失败: " + fe);
                    updateUi();
                }
            });
        }, "local-connect").start();
    }

    // ══════════════════════════════════════════════════════════════════
    // URL 解析（与手机端同规则）
    // ══════════════════════════════════════════════════════════════════
    private static final Pattern URL_PATTERN = Pattern.compile("https://[^\\s\"'<>]+");
    private static final Pattern ANSI_CSI_PATTERN = Pattern.compile("\\x1B\\[[0-9;?]*[ -/]*[@-~]");

    private static String queryParam(String raw, String key) {
        try {
            String q = URI.create(raw).getRawQuery();
            if (q == null) return null;
            for (String p : q.split("&")) {
                int eq = p.indexOf('=');
                String k = URLDecoder.decode(eq >= 0 ? p.substring(0, eq) : p, StandardCharsets.UTF_8);
                if (key.equals(k)) return eq >= 0 ? URLDecoder.decode(p.substring(eq + 1), StandardCharsets.UTF_8) : "";
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static boolean isCompleteDshUrl(String u) {
        if (u == null || u.isEmpty()) return false;
        try {
            URI uri = URI.create(u);
            if (!"https".equalsIgnoreCase(uri.getScheme())) return false;
            String host = uri.getHost();
            if (host == null || host.isEmpty()) return false;
            String tok = queryParam(u, "token");
            return tok != null && tok.length() >= 10 && tok.matches("[A-Za-z0-9_\\-]+");
        } catch (Throwable t) { return false; }
    }

    private static String canonicalDshUrl(String u) {
        try {
            URI uri = URI.create(u);
            String host = uri.getHost();
            String tok = queryParam(u, "token");
            if (host == null || host.isEmpty() || tok == null || tok.isEmpty()) return u;
            int port = uri.getPort();
            return "https://" + host + (port > 0 ? ":" + port : "") + "/?token=" + tok;
        } catch (Throwable t) { return u; }
    }

    private static String cleanUrlCandidate(String raw) {
        String u = ANSI_CSI_PATTERN.matcher(raw).replaceAll("");
        u = u.replaceAll("[\\x00-\\x1F\\x7F]", "");
        while (u.length() > 0 && ").,;]}".indexOf(u.charAt(u.length() - 1)) >= 0) u = u.substring(0, u.length() - 1);
        return u;
    }

    private static String extractDshUrl(CharSequence text) {
        if (text == null) return null;
        String best = null;
        Matcher m = URL_PATTERN.matcher(text);
        while (m.find()) {
            String c = cleanUrlCandidate(m.group());
            if (isCompleteDshUrl(c)) best = c;
        }
        return best;
    }

    // ══════════════════════════════════════════════════════════════════
    // Token 状态查询（token_agent，只读）
    // ══════════════════════════════════════════════════════════════════
    private void refreshTokenStatus() {
        String sec = tokenAgentSecret;
        if (sec == null || sec.isEmpty()) sec = prefs.get("agent_secret", "");
        final String fsec = sec;
        if (fsec == null || fsec.isEmpty()) { tokenStatusArea.setText("无 token_agent secret：请先连接云DSH。"); return; }
        tokenStatusArea.setText("查询中…");
        new Thread(() -> {
            try {
                JSONObject st = DshTokenAgent.status(DesktopInfo.LOCAL_AGENT_BASE, fsec);
                String out = "state: " + st.optString("state", "?") + "\n"
                        + "hasKey: " + st.optBoolean("hasKey", false) + "   keyFp: " + st.optString("keyFp", "") + "\n"
                        + "spentCny: " + st.optDouble("spentCny", 0.0) + "   threshold: " + st.optDouble("threshold", 0.0) + "\n"
                        + "epoch: " + st.optLong("epoch", 0L) + "\n"
                        + "reason: " + st.optString("reason", "");
                SwingUtilities.invokeLater(() -> tokenStatusArea.setText(out));
            } catch (Throwable t) {
                SwingUtilities.invokeLater(() -> tokenStatusArea.setText("查询失败: " + t.getMessage()));
            }
        }, "token-status").start();
    }

    // ══════════════════════════════════════════════════════════════════
    // OTA（/latest 的 windows* 字段，app-image zip）
    // ══════════════════════════════════════════════════════════════════
    private void checkOta(final boolean manual) {
        if (otaBusy) { if (manual) setStatus("正在检查或下载更新…"); return; }
        otaBusy = true;
        if (otaStatusVal != null) otaStatusVal.setText("检查中…");
        log("[ota] 检查更新 manual=" + manual);
        new Thread(() -> {
            try {
                OtaUpdater.Release r = OtaUpdater.check();
                SwingUtilities.invokeLater(() -> {
                    otaBusy = false;
                    if (r == null) {
                        if (otaStatusVal != null) otaStatusVal.setText("已是最新版本");
                        log("[ota] 已是最新版本（window latest <= " + DesktopInfo.VERSION_CODE + "）");
                        if (manual) info("检查更新", "已是最新版本");
                        return;
                    }
                    if (otaStatusVal != null) otaStatusVal.setText("发现新版本 v" + r.versionName + " (" + r.versionCode + ")");
                    log("[ota] 发现桌面新版 v" + r.versionName + " (" + r.versionCode + ")");
                    String msg = "当前：CloudDSH v" + DesktopInfo.VERSION_NAME + " (" + DesktopInfo.VERSION_CODE + ")\n"
                            + "新版本：v" + r.versionName + " (" + r.versionCode + ")"
                            + (r.notes.isEmpty() ? "" : "\n\n" + (r.notes.length() > 800 ? r.notes.substring(0, 800) : r.notes));
                    int ans = JOptionPane.showOptionDialog(DesktopApp.this, msg, "发现新版本",
                            JOptionPane.DEFAULT_OPTION, JOptionPane.INFORMATION_MESSAGE, null,
                            new String[]{"更新", "以后再说"}, "以后再说");
                    if (ans == 0) startOtaDownload(r);
                });
            } catch (Throwable t) {
                SwingUtilities.invokeLater(() -> {
                    otaBusy = false;
                    if (otaStatusVal != null) otaStatusVal.setText("检查失败（需家中内网）");
                    log("[ota] 检查失败: " + t);
                    if (manual) error("检查更新", "检查更新失败: " + t.getMessage());
                });
            }
        }, "ota-check").start();
    }

    private void startOtaDownload(final OtaUpdater.Release r) {
        if (otaBusy) return;
        otaBusy = true;
        final JDialog d = new JDialog(this, "正在下载更新 v" + r.versionName, false);
        JProgressBar bar = new JProgressBar(0, 100); bar.setStringPainted(true); bar.setValue(0);
        JLabel lab = new JLabel("下载中… 0%");
        JPanel p = new JPanel(new BorderLayout(10, 10));
        p.setBorder(new EmptyBorder(16, 18, 16, 18));
        p.add(lab, BorderLayout.NORTH); p.add(bar, BorderLayout.CENTER);
        d.setContentPane(p);
        d.setSize(440, 120); d.setLocationRelativeTo(this); d.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        otaDialog = d; otaBar = bar; otaText = lab;
        d.setVisible(true);
        log("[ota] 开始下载 v" + r.versionName + " (" + r.versionCode + ")");
        new Thread(() -> {
            try {
                File zip = OtaUpdater.download(r, pct -> SwingUtilities.invokeLater(() -> {
                    if (otaBar != null && otaText != null) {
                        otaBar.setValue(pct);
                        otaText.setText("下载中… " + pct + "%");
                    }
                }));
                SwingUtilities.invokeLater(() -> finishOtaDownload(r, zip));
            } catch (Throwable t) {
                SwingUtilities.invokeLater(() -> {
                    closeOtaDialog();
                    otaBusy = false;
                    if (otaStatusVal != null) otaStatusVal.setText("更新失败");
                    log("[ota] 下载/校验失败: " + t);
                    error("更新失败", "下载/校验失败: " + t.getMessage());
                });
            }
        }, "ota-download").start();
    }

    private void finishOtaDownload(OtaUpdater.Release r, File zip) {
        closeOtaDialog();
        otaBusy = false;
        if (otaStatusVal != null) otaStatusVal.setText("下载完成，准备安装");
        log("[ota] 下载/SHA校验完成: " + zip);
        int c = JOptionPane.showConfirmDialog(this,
                "新版本 v" + r.versionName + " 已下载并通过 SHA-256 校验。\n是否立即退出、替换程序并重启？",
                "安装更新", JOptionPane.YES_NO_OPTION);
        if (c == JOptionPane.YES_OPTION) {
            try {
                OtaUpdater.applyUpdate(zip);
                log("[ota] 已启动更新脚本，退出当前进程");
                saveBounds();
                dispose();
                System.exit(0);
            } catch (Throwable t) {
                log("[ota] 启动更新失败: " + t);
                error("更新失败", "无法启动更新: " + t.getMessage());
            }
        } else {
            log("[ota] 用户稍后安装，已下载: " + zip);
        }
    }

    private void closeOtaDialog() {
        JDialog d = otaDialog;
        otaDialog = null; otaBar = null; otaText = null;
        if (d != null) { try { d.dispose(); } catch (Throwable ignored) {} }
    }
}
