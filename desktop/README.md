# CloudDSH Desktop (Windows)

Java 17 + Swing 的 CloudDSH 桌面版（首版沿用 v0.5.3 / versionCode 110）。
纯桌面 `.exe`，不含 Android / 模拟器 / 内置浏览器；打开网页走系统默认浏览器。

## 目录

- `src/main/java/com/claws/dsh/desktop/`：桌面 UI 与核心逻辑（`DesktopApp` / `OtaUpdater` / `ResponsiveLayout` / `DshTokenAgent`）
- `lib/`：`json-20240303.jar`、`okhttp-3.14.9.jar`、`okio-1.17.5.jar`
- `tests/DesktopCoreTest.java`：不联网的 URL/内网限制/四档断点 smoke
- `build.ps1`：javac → fat jar →（jpackage app-image，失败则 jlink+C# launcher 回退）→ `dist/CloudDSH-Desktop-v0.5.3-20261225.zip`

## 构建

```powershell
pwsh -NoProfile -File .\build.ps1
```

输出 app-image：`out/appimage/CloudDSH/CloudDSH.exe`（或 jpackage 可用时的 `out/jpackage-<stamp>/CloudDSH/CloudDSH.exe`）。
最终 OTA zip：`dist/CloudDSH-Desktop-v0.5.3-20261225.zip`，zip 根有 `version.json`
`{"versionCode":110,"versionName":"0.5.3"}`，以及 app-image 目录。

## 行为

- 主页三状态：云主机是否连接 / 云主机 DSH 是否连上 / 家中 DSH 是否连接；云DSH / 本地DSH 切换；连接；打开网页；设置（Token 分配、版本号、云主机号、日志上传网址、检查更新）。
- 自动登录（`BrowserLogin.java`，无内置浏览器）：点「登录 ClawsGo」/「登录 DeepSeek 平台」→ 用临时浏览器配置启动系统 Edge（Chrome 兜底）并带 `--remote-debugging-port` → 在弹出来的独立窗口里正常登录（手机号+短信验证码/密码/平台登录）→ 桌面端通过 CDP `Runtime.evaluate` 轮询 `localStorage` → 自动读出 `clawsgo_token` / platform `userToken`（`userToken` 为 JSON 时拆出 value/token）→ 自动回填字段、存 prefs、关闭登录窗口并清理临时配置 → 自动连接。全程无需 F12、Console 或粘贴。
- 打开网页：桌面端用 `client=pc` 向 3300 前门取滚动码，再走 `/__door/enter?client=pc&code=…&next=…`，与手机端相同的取码流程（不直接贴 token 链接，否则 DOOR_DENIED）。
- 四档按窗口宽高比：`WIDE / STANDARD / SQUARE / TALL`；组件顺序不变，仅改宽度、边距、垂直位移。`F11` 全屏。
- 切换模式若正在连接，先询问「是否打断当前连接？」；确认后旧连接作废、转圈停止。
- OTA：`3600` → LAN `/latest` 的 `windowsVersionCode/windowsVersionName/windowsUrl/windowsSha256` → 只允许私网 → 下载 zip → SHA-256 → 退出后 cmd/robocopy 替换 app-image 并重启。
- **2026-12-24/25 云主机保护窗口**：禁用 `rebuildHost` 自愈；连接时不发送 `bash ~/up.sh`，改只读 `cat /tmp/dsh_token.txt`。

## 配置

默认 `%LOCALAPPDATA%\CloudDSH\desktop.properties`：`clawsgo_token`、`platform_token`、`agent_secret`、`local_mode`、`log_url`、窗口 bounds。
日志优先：**程序同目录（exe 所在目录）的 `desktop.log`**；失败才按 prefs 目录、`user.home\.clouddsh`、`java.io.tmpdir\clouddsh-desktop.log` 回退，并尝试把诊断 append 到 `C:\Users\Chen\Desktop\clouddsh-log.txt` / `%TEMP%\clouddsh-log.txt`。日志含 `[boot]`、`[env]`（java.io.tmpdir/TEMP/TMP/LOCALAPPDATA/APPDATA/user.dir/jpackage.app-path/java.version）、prefs 目录、每次写探针失败异常类+全 stack。设置页顶部显示配置目录写入探针结果（成功/失败 + 实际目录），错误对话框也显示日志路径。
启动时 `DesktopPrefs.ensureWritable()` 会先 `createDirectories` 并用写探针验证；默认目录不可写则按 `APPDATA%\CloudDSH` → `user.home\.clouddsh` → `java.io.tmpdir\CloudDSH` 回退，并把每一步失败的异常类+stack 写入日志。`BrowserLogin` **不再用 Java 建 profile 目录**：直接给 Edge 一个 `%TEMP%\clouddsh-login-<provider>-<ts>` 新路径，由 Edge 自己创建 user-data-dir（另用外部 `cmd.exe /c mkdir` 试探）。Java 日志写入失败时用外部 PowerShell `Add-Content` 兜底写诊断文件。
**重要**：若从 DSH 沙箱/受限执行器启动 exe，限制来自进程令牌而非 NTFS ACL（即使给 Everyone FullControl 仍会 `AccessDeniedException`；同一进程里 Edge 也会因 `mojo platform_channel 拒绝访问` 自退）。请从资源管理器双击 `CloudDSH.exe` 在普通桌面会话中运行。

## 备注

- 本机 DSH 沙箱对 Java 汇报 `Files.isWritable=false`，`jpackage` 无法写目标目录；`build.ps1` 已自动回退为 `jlink` 精简体 + C# 小 launcher（同为原生 `CloudDSH.exe`，带 `jpackage.app-path` 供 OTA 定位安装目录）。在正常权限的 Windows 上会直接使用 `jpackage --type app-image`。
