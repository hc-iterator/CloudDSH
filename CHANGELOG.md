# 更新日志

独立仓库起始版本为 0.5.0（versionCode 107）；此前的开发历史不在本仓库内。

## 0.5.2 — 2026-12-23

- OTA 真机/模拟器实测修复：授权“安装未知应用”会杀进程重启，下载完的 pending APK 路径改为落 prefs（`ota_pending_apk_path`）；返回 App 后 onResume 自动继续拉起系统安装器，不丢下载、不重复弹更新。
- OTA HTTP 请求加 `Connection: close`，避免 Android HttpURLConnection 复用已被 LAN 服务端关闭的连接造成 `unexpected end of stream`；下载失败自动重试一次。
- 下载时显示 ProgressDialog 进度条（`正在下载更新 v…`，0-100%）；待授权期间手动检查不再重复弹更新框。

## 0.5.1 — 2026-12-23

- OTA 自更新验证版：功能与 0.5.0 相同，versionCode 108 / versionName 0.5.1；用于给已安装的 0.5.0（107）提供“有新版”目标，走一遍 OTA 下载、SHA-256/包名/versionCode 校验和系统安装器。

## 0.5.0 — 2026-12-23

- 从 PicoPhone `_agents\hand1216\claws-android` 的当前快照迁出，建立独立 CloudDSH 仓库（Android 主程序，`versionName=0.5.0`、`versionCode=107`）。
- 新增 `README.md`、`.gitignore`、`CHANGELOG.md`。
- `build-apk.ps1` 的仓库根改为 `$PSScriptRoot`，不再硬编码旧目录。
- APK、`.idsig`、`gecko-libs/*.so`、`out/`、`debug.keystore` 只留本地，不进入 git。
