# 第三方依赖许可证审核表 (Third-Party Licenses)

本项目采用 **MITNC-1.0 License**，执行 **MIT First** 依赖准入原则。

## 依赖审核标准
1. **原生系统能力优先**（Android Framework / WinRT / Windows App SDK 系统 API 满足时不引入外部三方库）。
2. **许可证优先等级**：
   - 第一梯队：MIT（优先采纳）
   - 第二梯队：BSD-2-Clause / BSD-3-Clause / ISC / Apache-2.0（需审查 NOTICE 文件）
   - 默认不引入 GPL / AGPL / MPL 源码；LGPL 不静态链接进 Hinge。用户要求集成的 scrcpy 独立进程及其未修改的 LGPL 动态库，按下方专项记录保留许可、对应源码及替换能力。

## 当前完整依赖登记表 (Phase 10 Release Audit)

| 依赖名称 | 适用平台 | 类型 | 版本 | 许可证 | 引入用途 | 合规状态 |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| [ZXing Core](https://github.com/zxing/zxing/tree/zxing-3.5.3) | Android | 运行时 | 3.5.3 | Apache-2.0 | 在本机生成临时热点二维码 | 仅使用编码器 |
| [OkHttp TLS](https://github.com/square/okhttp/tree/parent-4.12.0/okhttp-tls) | JVM | 测试 | 4.12.0 | Apache-2.0 | 回环测试生成临时证书 | 不打入 APK |
| [OkHttp](https://github.com/square/okhttp/tree/parent-4.12.0) 和 [Okio](https://github.com/square/okio) | Android | 运行时 | OkHttp 4.12.0 及其传递依赖 Okio | Apache-2.0 | 自建桌面中继 WSS 连接及二进制读写 | 随包许可见 `licenses/desktop-network.txt` |
| [Easy Share](https://github.com/HotKids/EasyShare) 与 [CatShare](https://github.com/kmod-midori/CatShare) | Android | 协议参考 | [Easy Share 1.0.7](https://github.com/HotKids/EasyShare/tree/775dbc0ae9fd8441016000a086888addd0a6781b)、[CatShare 034a52b](https://github.com/kmod-midori/CatShare/tree/034a52b67fd1a5834c9cb3de2656dc244f3c3b3b) | MIT | 参考设备发现、品牌编号和会话协商，Hinge 自行实现互传兼容 | 两个项目沿用同一份[版权声明与许可](app/src/main/assets/licenses/easy-share.txt)，随 Android 应用分发 |
| [anDrop](https://github.com/TakeruF/androp) | Android | 协议参考 | [1207776](https://github.com/TakeruF/androp/tree/1207776a3344837816b365779c1d8c1340d74344) | [GPL v3](https://github.com/TakeruF/androp/blob/1207776a3344837816b365779c1d8c1340d74344/LICENSE) | 对照同一 Wi-Fi 下的公开协商字段 | Hinge 自行实现，不打包 anDrop 代码或二进制文件 |
| **.NET 8 BCL** | Windows | 运行时 | 8.0+ | MIT | 核心协议栈、Socket 网络、多线程、SHA-256、PDF 生成 | **已核验 (合规)** |
| **Win32 Platform API** | Windows | 系统原生 | System | N/A (Windows OS) | user32/gdi32/shell32 模拟键鼠输入、托盘管理、系统通知 | **已核验 (合规)** |
| **Microsoft.WindowsAppSDK** | Windows | 运行时 NuGet | 2.4.0 | Microsoft Software License Terms | WinUI 3、窗口、默认应用和 Windows App SDK 平台能力 | 客户端内提供 NuGet 包的 license.txt 和 NOTICE.txt |
| **WebDav.Client** | Windows | 运行时 NuGet | 2.9.0 | MIT | 访问指定的 WebDAV 服务器 | 客户端内提供 NuGet 包的 LICENSE.txt |
| **Net.Codecrete.QrCodeGenerator** | Windows | 运行时 NuGet | 3.2.1 | MIT | 本地生成无线 ADB 配对二维码 | 许可随安装包分发 |
| **Microsoft vscode-explorer-command** | Windows | 源码参考 / 部分改编 | 2026-09-13 获取的默认分支 | MIT | Windows 11 `IExplorerCommand` COM 激活框架；Hinge 自行实现动态设备子菜单和发送逻辑 | **已核验 (合规，保留版权头)** |
| **Jetpack Compose / AndroidX** | Android | 运行时 | Compose BOM 2026.09.00 | Apache-2.0 | Compose 界面、Material 3、Activity 和 Core | 见 Gradle 配置 |
| **Kotlin Coroutines Android** | Android | 运行时 | 1.10.2 | Apache-2.0 | 异步任务与主线程调度 | 见 Gradle 配置 |
| **desugar_jdk_libs** | Android | 构建与兼容运行时 | 2.1.5 | GPL-2.0 with Classpath Exception | 在旧版 Android 支持 Java 标准库 API | 见 Gradle 配置 |
| **Material Icons / Symbols** | Android | 随包字体 | 随项目资源 | Apache-2.0 | 应用与导航图标 | 随包许可见 `material-symbols-LICENSE.txt` |
| **xunit** | Windows | 开发测试 | 2.5.3 | Apache-2.0 | xUnit 单元与集成测试框架 (开发时依赖，不打包入发布二进制) | **已核验 (合规)** |
| **Microsoft.NET.Test.Sdk** | Windows | 开发测试 | 17.8.0 | MIT | .NET 测试运行时工具集 | **已核验 (合规)** |
| **coverlet.collector** | Windows | 开发测试 | 6.0.0 | MIT | 代码覆盖率分析收集器 | **已核验 (合规)** |
| **xunit.runner.visualstudio** | Windows | 开发测试 | 2.5.3 | Apache-2.0 | Visual Studio / VSTest xUnit 适配器 | **已核验 (合规)** |
| **JUnit** | Android | 开发测试 | 4.13.2 | EPL-1.0 | JVM 单元测试 | 仅测试使用 |

## Windows 设备品牌标识

Windows 首页的设备品牌标识采用 Wikimedia Commons 中对应品牌的 SVG 商标资源，
不在项目内重绘 Logo。透明 SVG 统一放在白色容器中显示。资源来源与页面如下：

- vivo：Wikimedia Commons `Vivo logo 2019.svg`，来源标注为 vivo 官方网站。
- Xiaomi：Wikimedia Commons `Xiaomi logo (2021-).svg`，来源标注为 Xiaomi 官方网站。
- Samsung：Wikimedia Commons `Samsung logo.svg`，来源标注为 Samsung 官方品牌页，CC BY 4.0。
- Huawei：Wikimedia Commons `Huawei wordmark.svg`，来源标注为 Huawei。
- OPPO：Wikimedia Commons `OPPO logo.svg`，来源标注为 OPPO 官方网站。
- HONOR：Wikimedia Commons `Honor Logo (2020).svg`，来源标注为 HONOR 官方网站。

这些标识仍属于各品牌商标；项目只将其用于连接设备的品牌识别展示，不表示与品牌存在合作或背书关系。

## vivo 开源声明审查记录

为改善文件分类和媒体信息展示，曾对 vivo 办公套件声明中的 `file-type`、`mediainfo.js`/MediaInfo、`ExifReader`、`fflate`、`pako` 和 `Jimp` 做过适用性审查。当前版本没有引入这些组件，也没有复制它们的源码：

- MIME/文件头识别：Hinge 自有 Kotlin 小型实现；
- 音视频信息：Android Framework `MediaMetadataRetriever`；
- 图片尺寸和 EXIF：Android Framework `BitmapFactory` 与 `android.media.ExifInterface`；
- Windows 默认应用和文件处理：WinRT / .NET BCL。

Android Cloud Relay 使用 Android/JVM 的加密 API。独立的 `Hinge-Relay` Worker 依赖在其自己的 `package-lock.json` 和许可证文件中维护，不随 Hinge 客户端打包。若未来改为直接使用上述任一项目，必须在引入同一提交中补充精确版本、许可证文本和对应 NOTICE，并同步修改 README。

Android 的液态玻璃底栏使用改编自 `liquid_glass_widgets` 1.13.0（MIT）的着色器，保留上游源文件及[许可证](tools/reference/glass-upstream/LICENSE)。随包版权声明见 `app/src/main/assets/glass/LICENSE.txt`。

## Electron 托盘兼容参考

Windows 端 QQ/微信托盘唤醒兼容逻辑参考了 [Electron](https://github.com/electron/electron) 的 `NotifyIconHost`/`NotifyIcon` Windows 实现（MIT License）。Hinge 仅使用 Windows 消息和系统 API 与已安装的第三方客户端交互，没有复制、链接、修改或随包分发 Electron 源码及运行时；因此 Electron 登记为实现参考，不计入 Hinge 的直接或间接发布依赖。

## Microsoft Explorer Command 改编说明

`windows/Hinge.ShellExtension/HingeShellExtension.cpp` 的 WRL COM 激活框架改编自 Microsoft [vscode-explorer-command](https://github.com/microsoft/vscode-explorer-command)（MIT License），并保留 Microsoft 版权与 MIT 声明。Hinge 没有随包分发该仓库或其 WIL/Chromium 依赖；动态机型枚举、当前用户注册表快照、参数转义和 Hinge 进程启动由本项目独立实现。

上游版权声明：Copyright (c) Microsoft Corporation. Licensed under the MIT License.

> Permission is hereby granted, free of charge, to any person obtaining a copy
> of this software and associated documentation files (the "Software"), to deal
> in the Software without restriction, including without limitation the rights
> to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
> copies of the Software, and to permit persons to whom the Software is
> furnished to do so, subject to the following conditions:
>
> The above copyright notice and this permission notice shall be included in all
> copies or substantial portions of the Software.
>
> THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
> IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
> FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
> AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
> LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
> OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
> SOFTWARE.

## 随包投屏组件 scrcpy（2.1.1 起）

按用户“把需要的内容集成到 Hinge”要求，Windows 安装器和便携 ZIP 随包携带官方 [scrcpy 5.0.1](https://github.com/Genymobile/scrcpy/releases/tag/v5.0.1)（Apache-2.0）的未修改运行文件，放在 `tools/scrcpy/`。Hinge 以独立进程启动；不复制 UU 的 GPL 代码，不接入网易云端服务。原始 ZIP SHA-256 固定为 `b12a2c4ee8be317422451fc7dcf8ee20a71b5ea7ef9ad73ddd825a25316227a5`。

随包组件包括 ADB 37.0.1、SDL 3.4.18（zlib）、FFmpeg 9.0.2（LGPL-2.1-or-later）与 libusb 1.0.30（LGPL-2.1-or-later）。FFmpeg 还包含 dav1d 1.5.4（BSD-2-Clause）与 zlib。已通过官方 DLL 的 `avutil_license()` 确认实际构建报告 LGPL，未启用 GPL。FFmpeg/libusb 以未修改共享 DLL 形式保留，允许以兼容版本替换；不对为调试这些库的修改而进行的逆向工程施加限制。

`tools/scrcpy/LICENSE.txt` 保留 scrcpy 原始许可；`licenses/` 包含 SDL/dav1d/zlib/LGPL、Google Platform-Tools NOTICE、上游构建脚本和来源说明；`sources/` 随包提供与上游版本和 SHA-256 对应的 FFmpeg、libusb、dav1d 源码压缩包。构建准备脚本 `scripts/prepare_screen_tools.ps1` 对各下载档案验证固定 SHA-256，准备完成后可离线复用缓存；应用运行不下载组件。旧版“用户另外安装 scrcpy、不捆绑任何相关库”说明已由本节替代。

## 审计结论 (License Audit Verdict)
- Windows 客户端直接使用 Microsoft.WindowsAppSDK、WebDav.Client 和 Net.Codecrete.QrCodeGenerator。随包的投屏工具、字体和资源保留各自条款。
- Android 端使用 Jetpack Compose、AndroidX、Kotlin、ZXing、OkHttp 及玻璃控件等组件。各端可在应用内查看许可。
- **许可边界**：Hinge 自有代码保持 MIT；未引入 UU 的 GPL 源码。随包的 LGPL 共享库按独立许可保留源码、声明与替换能力，不应再描述成“无任何 LGPL 依赖”。

## Device marketing-name reference data

The offline device-name table is derived from the factual brand, model, device and marketing-name fields in the [Google Play supported devices list](https://storage.googleapis.com/play_public/supported_devices.html). Snapshot downloaded 2026-11-11. Provenance and source SHA-256 are in `app/src/main/assets/device-names/source.json`; regenerate with `tools/generate_device_names.py`. Ambiguous matches are not assigned a name. Product names remain the property of their respective owners.
