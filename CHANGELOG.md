# 更新日志

独立仓库起始版本为 0.5.0（versionCode 107）；此前的开发历史不在本仓库内。

## 0.5.1 — 2026-12-23

- OTA 自更新验证版：功能与 0.5.0 相同，versionCode 108 / versionName 0.5.1；用于给已安装的 0.5.0（107）提供“有新版”目标，走一遍 OTA 下载、SHA-256/包名/versionCode 校验和系统安装器。

## 0.5.0 — 2026-12-23

- 从 PicoPhone `_agents\hand1216\claws-android` 的当前快照迁出，建立独立 CloudDSH 仓库（Android 主程序，`versionName=0.5.0`、`versionCode=107`）。
- 新增 `README.md`、`.gitignore`、`CHANGELOG.md`。
- `build-apk.ps1` 的仓库根改为 `$PSScriptRoot`，不再硬编码旧目录。
- APK、`.idsig`、`gecko-libs/*.so`、`out/`、`debug.keystore` 只留本地，不进入 git。
