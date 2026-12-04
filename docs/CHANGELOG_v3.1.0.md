# Hinge 3.1.0

本次正式版以 [3.0.2](https://github.com/Chengeeker/Hinge/releases/tag/v3.0.2) 为基线，汇总 3.1.0 的八轮预发行及之后的修复。

## 多设备工作空间

- Windows 可同时管理多台 Android 手机。笔记、待办、日历和相册随当前工作设备切换；每张已连接设备卡片可独立发送文件或打开文件管理，切换浏览设备不会更改其他功能的目标。
- 通知按手机来源显示并路由，支持向指定手机发送文件和跨手机复制。剪贴板同步遵循当前工作设备；投屏和无线 ADB 按设备身份匹配。
- Windows 首页调整「我的设备／附近设备」及传输记录的排版，整理当前工作设备和历史设备列表，隐藏无用的 `local` 标签。隐藏过时的同型号离线条目时保留信任记录和不同手机在线身份。本机服务信息移到「设置 → 传输与连接」。

## 连接与无线 ADB

- Android 回前台先验证旧会话。受信任的 Windows 电脑可通过 BLE 请求手机短时唤醒并恢复局域网连接。在蓝牙地址会变化的环境，可在手机「保活设置 → Windows 自动唤醒」授权附近设备，启用按电脑标识过滤的扫描。Windows 可手动开启 10 分钟无线 ADB 辅助重连。
- Android 修复状态先于设备身份到达时的误断线，重复会话优先保留可用连接。Windows 防止已被替换的会话覆盖当前状态，并在窗口关闭时停止处理相关回调。
- Android 在有多条物理网络时优先保留当前可用局域网，减少不必要的重连。触控板短暂断开后留在当前页面，同一台电脑重新连上即可恢复输入，并保留灵敏度。
- Windows「传输与连接」新增无线 ADB 设备列表及刷新，区分已连接和仅发现的设备，同一手机的多个通道按身份合并。优化二维码和六位码配对，区分配对成功和连接成功，新设备接入时保留已有配对及连接。

## 手机查看与控制电脑

- 「电脑桌面 → 显示」新增串流画质选择，提供「使用电脑设置／清晰／均衡／流畅」。性能信息显示接收、解码与输出帧率、视频码率、解码耗时及会话往返，方便判断卡顿出在哪一步。
- 支持在手机收听电脑系统声音。需先在 Windows 的「手机远控电脑」设置中允许，再在手机的显示面板开启；默认关闭。
- 长电脑名在设备列表及配对页中使用单行省略，远控页以功能名作为标题。退出远控、全屏和仅观看保持一行，系统快捷操作排为两行三列；返回按钮改为左箭头，并修复文件传输记录和按键编辑器里的同类图标问题。

## 文件传输

- Android 在前台收到文件后显示接收完成弹窗，可预览文件、查看保存位置，或交给系统打开 APK。
- 双端更新后，Windows 等 Android 校验并保存完成才显示发送成功；保存失败会回传原因。兼容旧版客户端互传。
- 局域网传输增加无进展超时。首个数据块发送前若中断，同一设备重新完成认证后会自动重试一次。Android 断线时结束对应接收任务并清理空临时文件，前台保活探测会等待仍有进展的数据块。

## Windows 界面与系统集成

- 修复任务栏图标显示为空白占位、深色模式下首页设备卡片的「文件管理」按钮边框，并恢复 Windows 主窗口的完整源码。
- Windows 开始关机时提前暂停 Hinge 的 ADB 和投屏子进程启动。退出或系统关机时通过本地协议关闭 Hinge 自己的 ADB 服务，避免关机过程中再启动 `adb.exe`。
- 安装器核对已安装的资源管理器右键菜单身份包，目录和清单一致时跳过重复注册。

## 安装与验证

- Android 为 3.1.0（225），仅提供 arm64-v8a，沿用原包名及签名。Windows 为 3.1.0，提供 x64 安装版和便携版。
- Android 和 Windows 的 GitHub Actions 构建及定向测试通过。已在 OPPO 与 Windows 上验证桌面串流、切换画质、播放电脑声音和远控界面。触控板多网络切换及会话恢复通过定向回归，长时间实机使用与断线恢复待复测。
- ColorOS 后台唤醒受系统调度影响。长时间息屏后台保活、真实 Windows 关机流程以及个别平板的无线 ADB 配对仍需场景复测。

## 预发行记录

[pre1](https://github.com/Chengeeker/Hinge/releases/tag/v3.1.0-pre) · [pre2](https://github.com/Chengeeker/Hinge/releases/tag/v3.1.0-pre2) · [pre3](https://github.com/Chengeeker/Hinge/releases/tag/v3.1.0-pre3) · [pre4](https://github.com/Chengeeker/Hinge/releases/tag/v3.1.0-pre4) · [pre5](https://github.com/Chengeeker/Hinge/releases/tag/v3.1.0-pre5) · [pre6](https://github.com/Chengeeker/Hinge/releases/tag/v3.1.0-pre6) · [pre7](https://github.com/Chengeeker/Hinge/releases/tag/v3.1.0-pre7) · [pre8](https://github.com/Chengeeker/Hinge/releases/tag/v3.1.0-pre8)
