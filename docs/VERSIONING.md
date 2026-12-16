# 版本约定

已发布的 [v3.1.0](https://github.com/Chengeeker/Hinge/releases/tag/v3.1.0) 提供 Windows **3.1.0** 与 Android **3.1.0**。

主线 Android 3.10.0+245 和 Windows 3.3.0 支持局域网开机、内置自建桌面服务与原有私网桌面连接。主应用自带待命。[独立待命助手](https://github.com/Chengeeker/Hinge-Xposed) 0.6.2+17 支持 +245，保留原有授权和作用域。主线构建和 GitHub 发行附件分别核验。

- Android 的版本名和内部 `versionCode` 由 `app/build.gradle.kts` 定义。GitHub Actions 构建 ARM64 产物，使用 `scripts/build_release_android.ps1 -SkipBuild` 完成原签名。内部版本号继续单调递增。
- Windows 的 `windows/Hinge.Core/Constants.cs`、应用及安装器的产品版本一致。程序集和文件版本为 `3.3.0.0`。GitHub Actions 构建 x64 安装器及便携 ZIP，关于页和设备发现继续读取公共常量。
- Windows 稀疏包源码版本保持与产品版本校验一致；实际构建的集成包沿用独立递增身份版本，保留原包身份、签名和内容寻址的 Shell DLL 路径。

新建发行版时，版本名按功能和修复递增，Android 内部构建号继续递增。版本调整需要同时核对运行界面、主 APK、Windows 安装器与便携 ZIP，不只修改源码文字。
