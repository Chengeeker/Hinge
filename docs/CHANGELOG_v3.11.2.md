# Hinge · Android 3.11.2 / Windows 3.4.1

2026-12-18 · [正式发行页](https://github.com/Chengeeker/Hinge/releases/tag/v3.11.2) · [上一正式版 3.1.0](https://github.com/Chengeeker/Hinge/releases/tag/v3.1.0)

建议手机和电脑一起更新，以便在两端编辑同一条笔记或待办时及时发现冲突。工作区数据保存在手机上。本次不包含待命助手。

## 笔记与待办

- 笔记可以按笔记本分类、置顶和搜索，也可以把多行文字变为可勾选的清单。手机切换单栏和分栏后会保留搜索词与筛选条件。
- 待办新增「今天」和「重要」视图，支持设置截止日期、填写备注和拆分步骤。勾完所有步骤后，仍由你决定何时完成整项待办。
- 新建后直接显示刚保存的记录。例如在「已完成」里新建一条未完成待办，保存后会自动切到「未完成」。
- 修复带缩进的清单重复添加标记、无标题空清单也能保存等问题。电脑保存失败时会保留草稿，重新连接同一台受信手机后可重试。如果原记录已在另一端修改或删除，可以另存副本。

## 文件互传与待命

- 两部 Android 手机可通过「Hinge 互传」快捷开关或系统分享面板互传文件。首次收发请核对两边的六位数字。设备支持时可通过 Wi-Fi Direct 直连。
- 在 Windows 资源管理器中，可以右键选择目标手机发送文件。改进了传输进度显示和无线调试重连。
- 手机主应用可独立处理已绑定电脑的蓝牙唤醒和断线重连。长时间锁屏后的收件仍受设备、权限和系统省电策略影响。

## 电脑远控

- 手机可以在局域网唤醒支持网络唤醒的电脑。关机后能否唤醒取决于网卡及主板设置。
- Windows 可将公网远控服务部署到自己的 Cloudflare 账户。手机在局域网连接一次电脑桌面即可同步配置。外出访问时电脑需开机、联网并运行 Hinge。详见[配置与流量说明](https://github.com/Chengeeker/Hinge/blob/v3.11.2/docs/REMOTE_ACCESS.md)。

## 下载与安装

| 平台 | 下载 | 适用场景 |
| --- | --- | --- |
| Android 3.11.2（248） | [ARM64 安装包](https://github.com/Chengeeker/Hinge/releases/download/v3.11.2/Hinge-3.11.2-Android-arm64.apk) | 沿用原包名和签名，可直接覆盖安装 |
| Windows 3.4.1 | [x64 安装版](https://github.com/Chengeeker/Hinge/releases/download/v3.11.2/Hinge-3.4.1-Windows-x64-Setup.exe) | 推荐使用，支持资源管理器集成 |
| Windows 3.4.1 | [x64 便携版](https://github.com/Chengeeker/Hinge/releases/download/v3.11.2/Hinge-3.4.1-Windows-x64-Portable.zip) | 解压到独立目录后运行 Hinge.exe |

两端构建及定向测试通过。Android 已验证覆盖安装，并在模拟器复测工作区交互。Windows 端的断线重试和编辑冲突已通过自动化测试，尚未完成双端联机实测。

## 文件校验

| 文件 | SHA-256 |
| --- | --- |
| `Hinge-3.11.2-Android-arm64.apk` | `357fb0cfd6e4a82a1341fb5b50c7696f932d451a9b4d0c51119566e805226066` |
| `Hinge-3.4.1-Windows-x64-Setup.exe` | `522411663360edca96d256bcf67efdf4f0d3269ed67c3b8953a4e1c1b97e6754` |
| `Hinge-3.4.1-Windows-x64-Portable.zip` | `4a39f963483e16144fe6c28ec44b9d01bebf38dfdc919a03dab5791a0036d1e4` |
