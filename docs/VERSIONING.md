# 版本约定

[v3.11.2](https://github.com/Chengeeker/Hinge/releases/tag/v3.11.2) 同时提供 Android **3.11.2（248）** 和 Windows **3.4.1**。两端各自维护版本号，下载时请以附件名中的平台与版本为准。

当前主线为 Android **3.13.17（270）** 和 Windows **3.6.7**，尚未发布。

Android 主应用自带待命功能。可选的[待命助手](https://github.com/Chengeeker/Hinge-Xposed) 独立发布。本次主应用沿用待命协议 1。

- Android 的版本名和内部 `versionCode` 由 `app/build.gradle.kts` 定义。GitHub Actions 构建 ARM64 产物，使用 `scripts/build_release_android.ps1 -SkipBuild` 完成原签名。内部版本号继续单调递增。
- Windows 的 `windows/Hinge.Core/Constants.cs`、应用及安装器的产品版本一致。主线程序集和文件版本为 `3.6.7.0`。GitHub Actions 构建 x64 安装器及便携 ZIP，关于页和设备发现继续读取公共常量。
- Windows 稀疏包源码版本保持与产品版本校验一致；实际构建的集成包沿用独立递增身份版本，保留原包身份、签名和内容寻址的 Shell DLL 路径。

新建发行版时，版本名按功能和修复递增，Android 内部构建号继续递增。版本调整需要同时核对运行界面、主 APK、Windows 安装器与便携 ZIP，不只修改源码文字。
