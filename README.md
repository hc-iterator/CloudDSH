# CloudDSH

CloudDSH 是 DeepSeek Harness（DSH）多端客户端与生态项目的独立仓库（按手稿 P34 立项）。
本仓库保存从 PicoPhone `_agents\hand1216\claws-android` 迁出的 **Android 主程序源码快照**；
独立仓库的起始版本为 **0.5.0 / versionCode 107**。电脑端与 DSH 插件等其他部分按 P34 后续另行推进，目前不在本仓库内。

## 目录

| 路径 | 说明 |
|---|---|
| `app/` | Android 工程：Java 源码、资源、assets、`AndroidManifest.xml` |
| `libs/` | 编译依赖 jar |
| `tools/` | 编译工具（r8） |
| `tests/` | URL 解析单测 |
| `build-apk.ps1` | Windows 打包脚本（aapt2 → javac → d8 → zipalign → apksigner） |
| `CHANGELOG.md` | 版本记录 |

以下大文件只保留在本地，已写入 `.gitignore`，**不在 git 中**：

- `gecko-libs/`（GeckoView 的 `.so`，按 ABI 分目录）
- `out/`（中间产物）
- 根目录 `CloudDSH-*.apk`、`*.apk.idsig`
- `debug.keystore`（签名密钥）

新克隆本仓库后若要出 APK，需要先把 `gecko-libs/` 和 `debug.keystore` 放回仓库根目录；`out/` 会自动重建。

## 构建

```powershell
pwsh -File .\build-apk.ps1 -NoBump    # 保持当前 versionName / versionCode
pwsh -File .\build-apk.ps1            # 功能更新：minor +1，patch 归 0，versionCode +1
pwsh -File .\build-apk.ps1 -Patch     # 补丁：patch +1，versionCode +1
pwsh -File .\build-apk.ps1 -Major     # 不兼容：major +1，minor/patch 归 0，versionCode +1
pwsh -File .\build-apk.ps1 -Variant notoken
```

本机依赖：Windows + PowerShell 7、JDK 17、Android SDK（platforms android-33、build-tools 33.0.2）、Python。
脚本中的 JDK / SDK 路径目前指向本机 PicoPhone 下的现有工具链（`DeepSeekCode\tools\android\...`）；换机器时需按实际位置修改 `build-apk.ps1` 中的 `$sdk`、`$jdkDir`。`$root` 已改为 `$PSScriptRoot`，不再依赖旧目录。

## 版本

- 版本号统一用 `a.b.c` 三段式，`a` 大版本（不兼容变更）、`b` 小版本（功能/接口调整）、`c` 补丁。
- `app/AndroidManifest.xml` 的 `android:versionName` 是版本号来源；`android:versionCode` 为单调递增整数（当前基线 107）。
- 独立仓库起点打 tag `v0.5.0`；之后每个发布版本在 `CHANGELOG.md` 记一条并打同名 tag。
- 构建默认递增版本（见上）；`-NoBump` 仅用于同一版本的多 ABI 构建。

## 远端

`origin` = `https://github.com/hc-iterator/CloudDSH.git`（独立仓库，非 fork）。
