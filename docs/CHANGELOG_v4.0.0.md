# Hinge 4.0.0 · Android 和 Windows

2026-12-28 · [上一正式版 3.14.1](https://github.com/Chengeeker/Hinge/releases/tag/v3.14.1)

Android 和 Windows 本次统一升级为 **4.0.0**（Android 构建号 **275**）。以下汇总自 [3.14.1](https://github.com/Chengeeker/Hinge/releases/tag/v3.14.1) 以来的更新，涵盖栖历日历完整内置、Markdown 笔记编辑器增强、统一 Cloud Relay 3.x、UU 风格电脑卡片与远控手势、全屏相册预览与双端搜索，以及多项排版与交互修复。建议两端一起升级以获得一致体验。

## 日历与栖历集成

双端直接内置自建 [栖历（Qili）](https://github.com/Chengeeker/Qili)（CalDAV 日历服务）能力，无需额外依赖独立栖历应用即可完成日常操作。

- 支持在手机和电脑端直接登录栖历、拉取个人日历与 Google 订阅，并统一整理来源分类与三级去重关系（避免栖历本地副本、系统日历重复显示）。
- 加入本地缓存机制，进入日历后先显示已有日程再后台刷新；精简日程卡片，突出标题、时间、地点与备注。
- 补齐双端完整的日程增删改查、重复规则、提醒、离线待同步队列以及 `.ics` 导入与导出备份（个人日历 / 订阅副本）。
- 支持在临时验证栖历网页密码（不持久化保存）后管理 Google 日历订阅与已授权设备；针对服务端加密保存的订阅网址，界面明确显示「已订阅 / 上次同步时间 / 不回传原网址」，并修复 Android 读取无错误订阅状态时显示字面量 `null` 的问题。
- Android 将「日历管理」改为独立页面，解决原弹窗滑动抽搐与误关闭问题；「新建 / 编辑日程」改为固定底栏的全屏编辑界面，消除滚动边缘与键盘弹出时的按钮跳动。
- 双端月历标题拆分为可点击的年份（`1970–2100`）与月份（`1–12 月`）快捷选择器，不必逐月翻页。
- Android 调整月历标题排版与字号层级，防止窄屏下月份文字竖排换行；Windows 移除设置页冗余的「日历与栖历」入口，统一从日历页右上角「来源」进入。

## Markdown 笔记增强

- 补齐双端 Markdown 写作工具与模板：支持多级标题（H1–H3）、行内格式、有序列表与引用续行、缩进/反缩进、撤销/重做、代码块复制、表格插入与「待办模板」。
- 新增 `#标签` 筛选、排序、去除 Markdown 标记的干净预览以及导出 `.md` 文件。
- 富文本预览支持直接勾选清单项，并在双端保持一致的解析行为。

## 统一 Cloud Relay 3.x 与公网远控

- 集成统一 Hinge Relay 3.0 协议，统一在线状态、信令、文件传输与公网桌面隧道，提供三态连接状态显示及配置包复制/导入。
- 支持一键部署与原地升级 Cloudflare Worker（含 Relay 3.2 Web UI 与 3.3.0 单次票据「打开 Web 面板」按钮）。
- 引入对称式一次性邀请授权（无需额外填写管理员令牌），并支持查看、重新复制与重新生成邀请包。
- Windows 与 Android 记住已填写的 Cloudflare 账户 ID 与受保护的 API Token（Windows 使用 DPAPI），并新增已保存令牌的显示/隐藏切换与复制按钮。

## 首页电脑卡片、远控手势与设置

- Android 首页新增 UU 风格「我的电脑」卡片（支持显示电脑壁纸与应用图标）以及独立「电脑详情」页，支持 Windows 快捷启动与电脑文件传输。
- 点击首页电脑卡片**左侧缩略图 / 在线状态区域**可直接进入「电脑桌面」（已连接或公网中继就绪时直达，附近可连时自动连接）；点击**右侧名称与箭头**仍进入「电脑详情」。
- 对齐 UU 远程的 Android 远程桌面触控手势与拖拽表现，修复直接触控拖拽启动时的重复移动与游戏模式横屏问题。
- 重组 Android 设置项：新增「远程开机」快捷磁贴，移除旧版待命磁贴及对应冗余偏好。
- 修复 Android 未开启 VPN 时因双 Wi-Fi / 重复接口（或 `WIFI_P2P`）误报「多个局域网与电脑地址匹配」导致无法远程开机的问题：过滤 `NET_CAPABILITY_WIFI_P2P`、按 `(network, local, prefix)` 去重、优先选择 `activeNetwork`，同广播子网下允许正常发送魔术包（不同前缀的重叠子网仍保留歧义保护）。
- Windows 修复并持久化编辑/配对后的无线 ADB 地址，文件筛选分类中将安装包入口放在 QQ 下方并调整文档筛选顺序，修复删除最后一个安装包后可能卡住的问题并新增「全选」按钮。

## 相册预览与双端搜索

- Android 1:1 复用 Lucent Player 的 `ReviewGallery` 图片播放器，挂载至根层实现真正全屏预览（不再被顶栏与悬浮底栏遮挡），支持在分享面板暂停/恢复期间保持预览状态。
- 移除相册内多余的多重顶栏与图片文件名显示；在相册顶栏右侧加入搜索按钮，进入相册集时搜索全部图片，进入具体相册时搜索当前相册。
- 精简播放器操作栏（移除无用的收藏与打开方式按钮，替换为 Hinge 发送按钮，删除操作增加二次确认并加固分享 Intent）。
- Windows 相册顶栏补齐 `AutoSuggestBox` 搜索框：在相册集根目录输入关键词时自动切换至图片网格并分页扫描**全部图片**实时展示结果，清空即恢复相册集视图；在具体相册内搜索当前相册。

## 界面、排版与交互修复

- **Android**：修复点击空白处也会触发全局震动反馈的问题，确保仅交互控件触发触感；统一工作区 5 项入口字体大小（`bodyLarge`）与图标配色；去掉相册集等页面无必要的引导废话文字；补齐 API 24 `window.colorMode` 兼容保护。
- **Windows**：统一全应用弹窗与页面按钮高度为 **`40px`**（修复 WinUI 3 因 `DefaultButton` 覆盖导致弹窗主按钮变成 `32px` 的问题，统一 `HingeM3TextButtonStyle` 字号字重，并移除多处硬编码 `36px` 按钮）；统一 Windows 全部 `ContentDialog` 与强调色为 Material 3 风格；修复 WinUI 文件选择器缺少窗口句柄的问题；修复 `CloudRelaySettingsPage` 缺失的 `HingeCardTitleStyle` 资源。

## 许可与升级说明

- 项目许可证切换为 **MITNC-1.0**（MIT + NO CLAUDE）。
- Android 仅提供 ARM64 安装包，沿用原包名与原签名，可直接覆盖升级，不要先卸载。
- Windows 提供 x64 安装版与便携版。需要资源管理器右键菜单时推荐使用安装版；使用便携版请完整解压到独立目录后运行 `Hinge.exe`。

## 下载

| 平台 | 下载 | 使用方式 |
| --- | --- | --- |
| Android 4.0.0（275） | [arm64-v8a](https://github.com/Chengeeker/Hinge/releases/download/v4.0.0/Hinge-4.0.0-Android-arm64.apk) | 覆盖安装 |
| Windows 4.0.0 | [x64 安装版](https://github.com/Chengeeker/Hinge/releases/download/v4.0.0/Hinge-4.0.0-Windows-x64-Setup.exe) | 使用安装器升级 |
| Windows 4.0.0 | [x64 便携版](https://github.com/Chengeeker/Hinge/releases/download/v4.0.0/Hinge-4.0.0-Windows-x64-Portable.zip) | 完整解压到独立目录，运行 Hinge.exe |

构建记录：[Android ARM64（52335545896）](https://github.com/Chengeeker/Hinge/actions/runs/52335545896) · [Windows x64（52218101294）](https://github.com/Chengeeker/Hinge/actions/runs/52218101294)

## 文件校验

| 文件 | SHA-256 |
| --- | --- |
| `Hinge-4.0.0-Android-arm64.apk` | `d1607f33a8521d76f0e1cc93a2558e0558c900d46ed5d52a8c7b9c241f32bc08` |
| `Hinge-4.0.0-Windows-x64-Setup.exe` | `d9bb137c5b35dda5261f1a402a32f3ceea44a72cb86797dfed6bc700f67d2d37` |
| `Hinge-4.0.0-Windows-x64-Portable.zip` | `d9bc7de4c0d373fb64feebe9e0ec3ae8a54548bc85eb0d4678024ef56f62a803` |
