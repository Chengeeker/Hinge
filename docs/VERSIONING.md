# 版本约定

从 [v3.14.0](https://github.com/Chengeeker/Hinge/tree/v3.14.0) 起，Android 和 Windows 主应用使用相同的版本号，在同一个 GitHub Release 中发布。两端本次都显示 **3.14.1**，内部构建号可以不同。

[发行说明与文件校验](CHANGELOG_v3.14.1.md)列出了 Android ARM64 安装包、Windows x64 安装版和便携版的下载链接与 SHA-256。检查更新时，两个客户端各自匹配适合本机的附件。

## 发布新版本

- Android 的版本名和内部 `versionCode` 由 `app/build.gradle.kts` 定义。本次内部构建号为 274，以后继续递增。GitHub Actions 构建 ARM64 产物后，使用 `scripts/build_release_android.ps1 -SkipBuild` 完成原签名。
- Windows 的 `windows/Hinge.Core/Constants.cs`、应用和安装器使用相同的产品版本。程序集和文件版本为 `3.14.1.0`。GitHub Actions 构建 x64 安装器及便携 ZIP，关于页和设备发现读取公共版本常量。
- Windows 稀疏包源码版本与产品版本保持一致。实际构建的集成包使用独立递增的身份版本，保留原包身份、签名和按内容生成的 Shell DLL 路径。
- 发版前核对两端运行界面、安装包、便携 ZIP 和发行标签。标签使用 `v` 加统一版本号，附件名标明平台和架构。

Android 主应用自带待命功能。可选的[待命助手](https://github.com/Chengeeker/Hinge-Xposed)独立发布。本次主应用沿用待命协议 1。

## 验证浏览器下载

从 Actions 手动运行 [Android update browser check](../.github/workflows/android-update-ui.yml)。流程在隔离环境中用当前代码构建一个旧版本号的调试包，访问公开发行记录。检测到新版后断开模拟器网络，点「下载更新」，确认系统浏览器进入前台。仅保留截图。正式包的版本和签名不受影响。

## 历史版本

[旧版记录](CHANGELOG_v3.11.2.md)中的 Android 3.11.2 和 Windows 3.4.1 使用各自的版本号。[历史源码](https://github.com/Chengeeker/Hinge/tree/v3.11.2)仍可查阅。
