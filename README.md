# Hinge

Hinge 是一个局域网优先的 Android + Windows 跨设备工作台，支持文件传输、双向远控，以及在电脑上查看手机工作区数据。

- 项目地址：[github.com/Chengeeker/Hinge](https://github.com/Chengeeker/Hinge)
- Windows `4.0.0` · [x64 安装版](https://github.com/Chengeeker/Hinge/releases/download/v4.0.0/Hinge-4.0.0-Windows-x64-Setup.exe) · [x64 便携版](https://github.com/Chengeeker/Hinge/releases/download/v4.0.0/Hinge-4.0.0-Windows-x64-Portable.zip)
- Android `4.0.0`（275） · [arm64-v8a 安装包](https://github.com/Chengeeker/Hinge/releases/download/v4.0.0/Hinge-4.0.0-Android-arm64.apk)
- Android 使用 Kotlin / Jetpack Compose。[版本约定](docs/VERSIONING.md)说明两端如何统一版本号和分别管理内部构建号。
- 许可证：[MITNC-1.0](LICENSE)
- [中文更新日志与文件校验](docs/CHANGELOG_v4.0.0.md) · [正式发行页](https://github.com/Chengeeker/Hinge/releases/tag/v4.0.0)
- 历史版本：[v3.14.1](docs/CHANGELOG_v3.14.1.md) · [v3.0.0](docs/CHANGELOG_v3.0.0.md)

Android 和 Windows 从 3.14.0 起共用一个版本号，在同一发行页下载。在 Android 的「设置 → 关于与支持」或 Windows 的「设置 → 应用信息」中，可以检查正式版或预发行版，也能离线阅读开放源代码许可和隐私政策。

## 4.0.0 主要变化

- **日历与栖历完整内置**：双端直接登录自建 [栖历（Qili）](https://github.com/Chengeeker/Qili)（CalDAV 日历服务），统一来源分类、三级去重与本地缓存，支持日程增删改查、重复规则、提醒、离线待同步队列、`.ics` 导入导出、Google 订阅与已授权设备管理；Android「日历管理」为独立页面，双端支持点击年份（`1970–2100`）与月份（`1–12 月`）快捷跳转。
- **Markdown 笔记增强**：双端补齐多级标题（H1–H3）、行内格式、续行、缩进/反缩进、撤销/重做、代码块复制、表格、待办模板、`#标签` 筛选、排序、去除标记预览、可勾选清单与 `.md` 导出。
- **统一 Cloud Relay 3.x**：统一在线状态、信令、文件传输与公网桌面隧道，支持一键部署与原地升级 Cloudflare Worker（含 Web 面板单次票据跳转）、对称式一次性邀请授权与已保存令牌查看/复制。
- **首页电脑卡片与远控体验**：Android 首页新增 UU 风格「我的电脑」卡片与「电脑详情」页，点击左侧缩略图直达「电脑桌面」、点击右侧进入「电脑详情」，并对齐 UU 远程触控手势。
- **全屏相册预览与双端搜索**：Android 1:1 复用 Lucent Player `ReviewGallery` 全屏播放器并支持相册顶栏搜索；Windows 相册根目录补齐「搜索全部图片」，相册内搜索当前相册。
- **排版与交互统一**：Android 修复空白处误震动与月历窄屏换行，统一工作区字号；Windows 统一全应用弹窗与页面按钮高度为 `40px`，统一 M3 弹窗风格，并移除设置页冗余的「日历与栖历」入口。

完整变更与文件校验见 [v4.0.0 中文更新日志](docs/CHANGELOG_v4.0.0.md)。

## 这是什么

Hinge 不依赖账号或 Hinge 官方云服务。设备发现、会话和文件传输默认发生在同一局域网中。用户也可以自行部署 Cloud Relay，让已信任的设备异步收发加密文件。Windows 端负责桌面文件管理和系统集成，Android 端负责手机数据、后台连接与移动端工作区。

项目的设计原则是：

- LAN-first：局域网直连优先，不把用户数据上传到项目服务器；
- 可选 Cloud Relay：仅在用户开启自己的中转服务且局域网不可用时上传加密文件。Hinge 不托管 Relay，也不支持互联网首次配对。
- 原生体验：Windows 桌面端与系统文件、托盘和资源管理器集成，媒体文件交给 Windows 默认关联应用打开；Android 使用 Kotlin、Jetpack Compose 和 Android 原生服务；
- 事实优先：Mock、回环测试和真实手机验收分开记录，不把自动化测试当作所有机型都已验证。

## 发送文件

从手机首页、相册或系统分享进入「发送到」，都能查看清单、添加或移除文件、选择收件人。已发现的常用电脑可直接点名称连接并发送，也可以单独排队。首次传给新电脑时，点「连接电脑」后在目标旁选「连接并发送」。从连接页返回或取消输码会保留已选文件。电脑向手机发送可用设备卡、托盘、资源管理器右键或拖放。已连接电脑传文件无需打开附近接收。电脑搜不到手机时，可点「按 IP 查找」，输入手机 Wi-Fi 详情里的 IPv4 地址，找到后核对名称再连接。

**局域网配对码可选，默认关闭。** 两端都更新后，点「连接」时只需填写目标设备主动设置的码。双方都设了码，也只填正在连接的那一台。同一连接里可以连续收发，不用每次填。自动重连不会弹框，重新启动后如需验证，点目标旁的「连接」再输入。设置、更换或关闭本机配对码会断开原连接。无线 ADB 配对只用于相关扩展功能。

目标离线时，手机、Windows 托盘、右键和拖放都能等原设备上线发送。配置中转后，可主动选择「尝试云中转」。资源管理器右键只有带「离线，尝试云中转」的选项允许上传。普通在线目标临时掉线时仍等原设备，不会自动转交其他设备。

两端都更新后，电脑在局域网前台向指定的手机文件夹发送时，遇到同名文件可选保留两份、替换或跳过。未指定文件夹的收件按手机设置分类保存。云中转无法指定手机上的目标目录。

手机前台连续收件时可在一张清单里逐个预览、打开或查看位置。传输记录可按文件名和时间区分批次，展开后逐项查看。排队的文件还在发送端，已上传的文件等待对方接收，无法撤回。收到保存回执才显示「对方已保存」。两部手机传输中断后，可在本次面板补发未完成的文件。中断的文件从头传，已保存和待核对的文件会跳过。两端更新后，普通收件同名默认保留两份。

## 两部 Android 手机互传

两部手机都安装了 Hinge 时，可按下面的步骤互传，无需电脑、账号、Google 服务或待命助手。如果对方使用手机自带的互传或 Easy Share，可尝试下方的「厂商互传（实验）」。

1. 在收件手机的 Hinge 首页点「接收附近文件」（旧版为「接收文件」）并保持页面打开，或点亮控制中心的「Hinge 互传」。一次最多可见 10 分钟。
2. 在另一部手机的相册或文件管理器中分享给 Hinge，或从 Hinge 首页点「发送文件」。点选目标手机。同名时可对照设备码。电脑也会单独列出。
3. 收件人查看来源和文件清单，点「接收」。需要确认对方身份时可当面比对两屏的六位数字，无需输入。双方通过加密连接传输文件，逐个校验并确认保存。同名文件另存。仅本次分享生效。

主线 3.4.0 起，支持低功耗蓝牙和 Wi-Fi Direct 的 Android 10 及以上手机可以开启蓝牙和 Wi-Fi，并按提示授权附近设备或旧系统的位置权限。两部手机无需连同一 Wi-Fi，点选对方后 Hinge 会尝试自动建组。已在同一局域网时优先用现有连接。旧机型或直连受限时可使用同一 Wi-Fi 或临时热点。访客网络的设备隔离或广播限制可能影响发现。手机互传不使用云中继。

主线 3.5.0 起，可在「设置 → 手机互传」按提示添加「Hinge 互传」磁贴，也可从控制中心编辑区添加。单击开始搜索并向附近设备广播，切换应用仍可被发现，再点关闭。长按进入手机互传设置。启用时请允许通知，收到分享请求后点通知核对。开始接收后停止发现，点磁贴可查看进度。

第一次收件时核对两屏数字后可选择以后开启接收时自动收取这台手机的文件。接收页打开或主动点亮互传磁贴且手机已解锁时，验证通过的可信手机可免确认发送。可在「设置 → 手机互传」改为每次询问，也可单独移除系统分享快捷方式。手机信任与电脑配对相互独立。

Android 10 及以上支持系统直接分享。新版 Hinge 手机之间成功传输后，系统分享栏可显示最近互传过的机型和 Hinge 图标。点选机型会直接定位该手机，确认发送即可。快捷目标与免确认接收分别管理。Android 和厂商系统决定实际展示与排序。首次分享仍可从 Hinge 入口查找附近手机。

<a id="兼容厂商互传实验"></a>

### 厂商互传（实验）

此功能默认关闭。在「设置 → 手机互传」开启「附近直连」，再到「厂商互传（实验）」打开「兼容系统互传」。开启后，发送页会查找兼容设备。要接收文件，先点「接收附近文件」或点亮「Hinge 互传」磁贴，再让对方在手机自带的互传或 Easy Share 中选择以 Hinge 开头的设备名。请当面核对来源，互传联盟收件每批都需手动确认。

发送时点选对方设备即可，无需安装辅助应用或填写直连地址。系统未提供地址时，Hinge 会尝试让对方按临时网络名连接，部分机型不支持这种方式。使用同网络互传时，双方需连接同一 Wi-Fi。无法建立连接时，可点「用系统分享」，再从系统面板选择可用的分享方式。

## 跨设备工作台

### 跨设备基础能力

- UDP 局域网发现和手动设备发现；
- 已知设备快速重连、心跳和断线状态恢复；已经建立过会话且仍在信任库中的设备，在更新或短暂断线后重新上线时自动恢复连接，新设备仍需手动连接；
- 文本消息与文件传输；支持无线 ADB 纯文本剪贴板同步，不使用 Shizuku 或 Cloud Relay；安卓设置提供独立的无线 ADB 配对与剪贴板同步入口，连接 ADB 且双端允许同步后生效；
- Android 首页的传输记录按收件人和批次展示文件。可取消单项或整批中尚在排队的文件。清理已结束的记录会保留排队、传输中和待核对的任务，不删除文件。
- 前台服务、通知和厂商后台保活设置引导；
- Android 支持低功耗待命，Windows 右键发送时可通过 BLE Companion presence 请求恢复局域网连接。BLE 只负责唤醒。Android 从系统分享进入时先选接收设备，选中离线电脑后可等待上线，已配置中转时也能选择尝试上传。
- 统一的跨端协议、传输模型和测试基线。

### Android

手机端“设置 → 手机服务 → 投屏与远控”提供两个方向的入口：

- **手机控制电脑**：在同一局域网连接 Windows 后，可查看桌面，使用鼠标指针、触控手势、键盘、触控板和按键映射。电脑需开启对应的共享和控制权限，首次查看桌面需核对身份码。
- **电脑控制手机**：在 Android 11 及以上开启无线调试并与 Windows 配对，由电脑发起投屏或远控。可在电脑停止，也可在手机系统中关闭无线调试或撤销电脑授权。

手机可在局域网内唤醒支持网络唤醒的电脑。公网远控可在 Windows 授权后部署到自己的 Cloudflare Workers 账户，手机在局域网打开一次电脑桌面即可同步配置，无需安装 WARP。原有的 Tunnel 私网入口保留在高级连接中。见[部署向导与流量说明](docs/REMOTE_ACCESS.md)。

- 首页、工作区、设置三段式底栏；
- 工作区包含笔记、待办、日历和相册。笔记支持分类、置顶、搜索和清单。待办支持按今天或重要程度筛选，设置截止日期、备注和步骤。
- 读取日历、MediaStore、手机存储和系统统计信息；
- 相册按批次读取，避免大型媒体库一次性阻塞界面；
- Material You / Monet 动态颜色、浅色/深色模式、纯黑深色模式和标准 Material 3 预置色板；
- 自定义存储路径、通知常驻和后台保活设置入口；
- 原生前台服务负责局域网 TCP、心跳、断线重连和待发送队列；息屏静止后进入 `Suspended`/低功耗待命，保留可恢复会话，不把普通第三方应用承诺为永久 TCP 保活；
- Android 3.8.0 起，已绑定电脑的低功耗扫描、文件唤醒优先处理和断线重连由客户端独立执行。常驻通知和 Xposed 模块都可关闭，当前绑定、附近设备授权、可用蓝牙及局域网仍是自动收件的前提。系统可能在传输期间显示必要的前台服务通知。
- [Hinge Xposed](https://github.com/Chengeeker/Hinge-Xposed) 提供可选的伴生设备系统唤醒。在兼容系统中需单独开启，旧版开关不自动授权。已加载应用端、收到系统事件和文件成功落盘是三个不同状态。系统未报告设备出现时，增强不会触发。
- 保活设置支持 Companion Device 绑定、解除绑定和能力状态；常驻通知在活跃和待命阶段使用不同状态文案，并提供点击唤醒入口；
- 可选的短信同步：将新到 SMS 转发到可信 Windows 会话，并使用托盘气泡通知；只有识别为验证码的短信/彩信，点击整条气泡才会复制验证码，普通通知不会复制；默认关闭；可申请接收短信和访问短信/彩信权限，仅观察授权后的新消息，不扫描历史收件箱；
- 工作区“通知历史”：在 Android 系统通知访问权限和采集开关都开启后，按时间记录应用通知、应用图标、应用名称、标题和正文，默认按最新到最早显示，支持切换顺序、按应用筛选；对所有应用通知使用严格的验证码关键词与独立数字码规则，识别到验证码时可在历史条目直接复制；记录保存在应用私有数据库，默认关闭；
- 使用稳定签名库生成可覆盖更新的 ARM64 APK。

### Windows

“设置 → 投屏与远控”统一提供“手机投屏到电脑”和“手机远控电脑”两个并列入口，分别进入各自的连接、控制和画面设置。

Android 首页、工作区和设置使用卡片底色与留白分组，去掉功能行之间的横向分割线。

- Windows 公共样式参考 Review 安卓端：分组面板与内容卡片使用不同表面、轻描边及圆角，设置行采用更清晰的标题/说明层级；主要按钮保留主题色并提供悬停、按下及键盘焦点反馈，浅色/深色共用语义色板。
- 面向 Windows 10/11 的原生桌面客户端，提供文件管理、日历、通知、系统托盘与资源管理器集成；
- 独立的首页、文件管理、笔记、待办、日历、相册、工具和设置页面。
- 可以在电脑上编辑当前手机的笔记与待办。两端都更新后，如果原记录已在另一端修改或删除，可以另存副本。
- 侧边栏“通知”（页面标题仍为“手机历史通知”）：从已连接的 Android 设备分页读取通知历史，默认按最新到最早显示，支持时间顺序、应用筛选和验证码复制；微信/QQ只唤醒已运行的桌面客户端主窗口，避免重复启动到新的登录界面；
- 显示手机设备名称、品牌标识和连接状态；
- “设置 → 传输与连接 → 清理重复历史设备”可清理旧版本或重装留下的同名旧记录。仅勾选你确认属于同一台手机的名称；每组保留最近记录，当前连接及未完成传输目标也会保留。清理前自动备份，不按机型自动合并不同手机，不修改 Relay 配置或文件传输历史。
- Windows 可同时连接多台 Android 手机：文件管理顶部只显示当前已连接手机，每台手机独立成一个标签，与 WebDAV 标签一起拖动排序；各手机分别保留当前浏览目录、分类、视图和筛选。发送时可用手机首页显示的本机标识区分同名手机。Windows 右键“通过 Hinge 发送到”列出当前已连接手机，并额外保留最近一次连接的手机（不重复）；该手机离线时可使用已配置的 Cloud Relay 或原有待发送队列，不列出其他历史手机。信任记录与已有待发送队列仍保留。
- Windows 首页可展开批次，选择停止一项或取消剩余项。提交保存后不再提供撤回。收到的文件可在资源管理器中定位。
- 文件管理支持最近文件、图片、视频、音频、文档、微信相册、QQ 相册和手机存储；
- “设置 → 传输与连接”支持无线 ADB：首次配对后复用主机密钥，保存手机无线调试身份；后续复用该手机现有 ADB 连接，或通过 mDNS 找到新 IP/端口。可导出 Hinge 最近 256 KiB 诊断；本地候选可开启剪贴板同步并自动重连。VPN 需允许局域网；mDNS 被阻断且端口已变时仍需更新连接端口，无需重新配对。已内置 Android Platform-Tools；目标 IP/端口默认展示，ADB 指令区可向当前已配对手机运行单次指令、实时查看输出并停止（60 秒上限，输出最多 64K 字符，不保存指令或输出）；
- Windows 新增 Android 手机投屏与远程控制；“设置 → 投屏与远控 → 手机投屏到电脑”提供仅投屏、投屏并控制、停止及画面性能设置，已从高级诊断移出。无需单独下载 scrcpy，安装包已内置所需组件；复用已配对手机身份、ADB 5038、原主机密钥及安全无线调试。支持 H.264/H.265/AV1、自定义帧率上限 1–240 FPS、码率 1–200 Mbps、最长边 16–7680 或 0 原始分辨率，并可切换硬件优先/软件兼容解码。默认 H.264、60 FPS 上限、8 Mbps、1920、自动硬解。选项自动保存，下次启动生效；显示实际每秒渲染帧率和跳过帧数，上限不保证锁定帧率。H.265/AV1 改变编码，不改变 ADB TLS 传输；H.265 往往改善同带宽画质，不保证更低延迟，AV1 软件编码可能更慢。静止画面或低帧率视频自然减少输出。关闭窗口或停止保留其它 Hinge/ADB 连接；默认关闭音频与自动剪贴板同步，目标不随文件管理标签切换。首次配对由新页面的“无线调试配对设置”进入原授权流程。
- Windows WebDAV 文件管理：“设置 → WebDAV”先显示地址列表，点击“新建 WebDAV 地址”或已保存地址后编辑该地址独立的 URL、账号和密码，可选自定义 UA、相对初始路径与备注名。返回不保存，保存只更新当前地址。文件管理顶部用手机 / 各 WebDAV 独立标签切换；拖动标签仅调整顺序，不发送文件。WebDAV 支持列表/宫格切换，显示名称、修改日期、类型与大小，可按名称、类型、大小或时间排序，并提供选择、全选、刷新、上传、下载、打开、新建目录和删除；不显示手机分类。图片/视频宫格按可见项加载缩略图；文件可拖到 Windows 文件夹，左侧取消区可取消拖出，WebDAV 文件不会误拖回后重新上传。密码由当前 Windows 用户保护；信任所有 HTTPS 证书默认关闭，多线程传输最多 4 路，单文件分段下载需服务器支持 Range 与强 ETag。
- 文件分类不只依赖手机厂商返回的 MIME：对常见文档、压缩包、安装包和媒体扩展名做统一回退识别，未知类型在需要时再读取文件头；
- 大型工作区/同步控制数据支持双方协商的 ZLIB 压缩，旧版本会自动回退到普通控制帧；
- 文件传输沿用 LAN TCP 帧协议，支持时使用边读边校验的 SHA-256、3 个 2 MiB 内部缓冲块有限 read-ahead 和最终帧直写，减少传输前整文件预扫描、重复复制和磁盘/网络空转；这 2 MiB 是内部预读缓冲块，不是协议文件帧大小。Windows v1.4.5 的默认文件数据块为 32 MiB；Android 接收端支持并在握手中公布 payload 上限，旧对端未公布能力时仍按 16 MiB 协议上限兼容；
- Cloud Relay 文件中转可在设置中开启：使用自建的 [Hinge-Relay](https://github.com/Chengeeker/Hinge-Relay)。客户端在上传前用 AES-256-GCM 加密元数据和每个 8 MiB 文件分块。Android 通知栏显示云上传及下载进度。收到对方的确认前，已上传文件会显示为“等待设备接收”。
- Windows 首页传输状态会显示测得的有效字节速率，Android 原生连接诊断会记录耗时、字节数和吞吐，方便区分 Wi-Fi、手机写盘与协议处理瓶颈；
- 宫格/列表视图、类型筛选、排序、多选、保存、删除、目录进入/返回和分页加载；
- 相册和图片缩略图按批次加载，首次只取前 200 项，继续滚动时再读取后续内容；
- WebDAV 宫格按可见项加载图片/视频缩略图，最多 2 路。已挂载网盘的用户可在该地址设置中填写“缩略图挂载目录”：例如 URL 对应盘根目录时填 `Z:\`，对应盘内某个目录时填该目录的完整路径；它对应的是 URL 根目录，不是“初始路径”。预览优先复用挂载盘的 Windows 缩略图，大视频也可以尝试；无需 Hinge 再创建挂载。挂载软件可能按需读取媒体，速度与格式支持仍取决于挂载软件和 Windows 解码器。文件操作仍走 WebDAV。
- 未设置挂载目录或挂载预览不可用时，使用有界网络缓存：图片最多 16 MiB、视频最多 64 MiB；超限或不支持的格式保留图标。预览失败可悬停查看提示，切换列表后再回宫格重试；不在后台反复重试。上传、下载、删除按钮简化命名，选择框适配浅色/深色模式。
- 双击媒体时按需读取图片尺寸、EXIF 相机信息，或音视频时长、分辨率、码率，并将结果反馈到 Windows 状态栏；
- 支持从资源管理器拖入文件，并在拖动过程中预览保存目标；窗口标题栏移动不会误触发文件投放提示；
- 支持在 Hinge 运行且手机已连接时，从 Windows 11 第一层右键菜单的“通过 Hinge 发送到”悬停选择目标机型；支持资源管理器多选，复用同一传输链路并自动保存到 Android `/storage/emulated/0/Download/Hinge/` 下的类型目录。设备快照读取失败时根项仍保留并显示禁用提示；EXE 安装版把 Shell DLL 放入签名稀疏身份包；便携版未注册包身份时使用“显示更多选项”中的兼容菜单；
- Windows 右键发送在手机未连接时会先保存到持久化队列，并尝试通过 BLE 唤醒已关联的 Android 设备；BLE、适配器或厂商后台策略不可用时，用户点击 Android 常驻通知即可恢复连接并继续发送；
- 图片、视频、音频使用当前 Windows 文件关联打开，避免应用内播放器的后台播放和释放问题；
- Material 3 界面主题、窗口材质、背景图、开机启动、静默启动和关闭时最小化到托盘；后台运行提示可在设置中单独控制，默认关闭；
- 推荐使用可选择安装路径的自包含 EXE 安装器，也提供便携 ZIP。

## 当前明确不包含的能力

- 手机查看 Windows 桌面可选自建私网。电脑控制手机仍需局域网、内置组件和系统无线调试。Cloud Relay 用于异步文件中转。
- 通知回复和 OCR 仍属于后续原生能力接入范围；
- Android 厂商的省电、锁屏和后台回收策略无法由应用完全绕过，需要用户按系统引导放行；
- 不保证普通第三方 Android 应用在所有厂商设备上锁屏静置数小时仍保持同一条 TCP；BLE Companion 自动唤醒也受 Windows 蓝牙适配器、Android 系统关联和厂商后台策略影响；Cloud Relay 也不保证 Android 被系统完全停止时立即下载；
- 大型微信/QQ 媒体库、文档目录、多网卡、弱网和不同厂商后台策略仍需要更多真实设备验收。

## 安装

### Android

下载 [Hinge-4.0.0-Android-arm64.apk](https://github.com/Chengeeker/Hinge/releases/download/v4.0.0/Hinge-4.0.0-Android-arm64.apk) 覆盖安装。首次运行时按系统提示授予日历、照片/视频、通知和后台运行相关权限；“通知历史”还需要在 Android 系统的“通知访问”设置中明确允许 Hinge，并在工作区内开启采集；短信转发会额外引导申请 `RECEIVE_SMS` 和 `READ_SMS`，彩信还需要对应的 MMS/WAP 权限。Hinge 只观察授权之后的新消息，不扫描历史收件箱；通知历史正文只保存在应用私有数据库。若要使用 Windows 右键发送的自动唤醒，请先在 Windows 设置中开启 BLE 配对广播，再在 Android“保活设置”中完成 Companion 设备关联；未完成关联时仍可点击常驻通知手动唤醒。部分 Android/厂商/安装来源可能拒绝高敏感短信权限，此时仍会保留系统允许的实时广播路径。若设备使用严格的电池策略，还需要把应用加入后台高耗电或锁定后台清单。

### Windows

推荐下载 [Hinge-4.0.0-Windows-x64-Setup.exe](https://github.com/Chengeeker/Hinge/releases/download/v4.0.0/Hinge-4.0.0-Windows-x64-Setup.exe)。这是自包含 EXE 安装器，安装时可以选择目标目录；为了注册 Windows 11 第一层资源管理器菜单，首次安装会请求一次管理员确认，仅把随安装器提供的 Hinge 公钥证书加入本机受信任人，签名私钥不会随包分发。

若要启用右键发送时的 BLE 自动唤醒，请在 Hinge 设置中开始 BLE 配对广播，并在 Android“保活设置”中完成 Companion 关联。BLE 自动唤醒不是文件传输通道；Windows 和 Android 仍通过局域网 TCP 传输文件，BLE 不可用时可使用 Android 常驻通知作为兜底。

### 可选 Cloud Relay

先按 [Hinge-Relay 部署指南](https://github.com/Chengeeker/Hinge-Relay/blob/main/docs/HOSTING.md) 自建一个服务。可选 Workers 或 Pages Functions 配合私有 R2，也可在常开主机用 Node.js 24 和 SQLite 独立部署。使用 Pages 需另设定时清理。

Windows 和 Android 先在局域网互相信任。两端填写同一个 HTTPS 服务根地址和同一把文件加密密钥，使用管理员令牌分别注册。加密密钥只留在设备上。更换服务前请先收完旧文件，换地址后重新注册。新存储不会自动带入旧任务。

客户端遇到临时网络错误会有限重试。上传中断后，向相同设备重新发送未修改的同一文件，Relay 2.0 可跳过已确认的分块。空闲时收件检查会逐步放慢，最长间隔通常为五分钟。剪贴板同步仍走无线 ADB 本地通道。

Cloud Relay 只做异步文件中转：当 LAN 会话可用时仍走原有 TCP；没有 LAN 时，文件等待接收端轮询，Android 被系统完全停止时不会承诺即时唤醒。部署、API、更新同步和密钥边界见独立项目的 [README](https://github.com/Chengeeker/Hinge-Relay#readme) 与 [协议说明](protocol/cloud-relay.md)。

另外提供：

- `Hinge-Windows.zip`：解压即用的便携版；

Windows 发布只提供上面的 EXE 安装器和便携 ZIP，不单独提供 MSIX 资产。EXE 内部携带签名的稀疏身份组件；便携 ZIP 不自动修改本机证书或包注册，因此它的右键菜单属于兼容模式。

Hinge 不会修改 `EnableLUA`，也不要求用户把它改成 `1`。保持系统原有设置即可；应用同时保留 Win32 文件拖放回退路径，在 `EnableLUA=0` 的环境下也能接收普通资源管理器文件拖放。若应用被“以管理员身份运行”而资源管理器不是管理员权限，Windows 仍可能按系统权限规则拒绝拖放，此时应让两者处于相同权限级别，而不是修改注册表。可参考 [Windows drag-and-drop 文档](https://learn.microsoft.com/en-us/windows/apps/develop/data/drag-and-drop)。

## 本地开发

### Android

需要 JDK 21 和 Android SDK 37.2。用 Android Studio 打开 `` 可进行开发，或在项目根目录运行：

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:lintRelease
.\scripts\build_release_android.ps1
```

首次构建时，在本机将 `key.properties.example` 复制为 `key.properties`，填入自己的签名配置。签名库、口令及临时转换文件应保存在本机。

发布脚本运行 Compose 的 JVM 测试、Release Lint 和构建，核验包名、版本、arm64-v8a 架构、原签名及对齐后，再更新 `publish/Hinge.apk`。`app/build/outputs/apk/release/` 内的 Gradle 产物用于构建过程。脚本会在签名完成后清理临时 PKCS12 文件。

### Windows

要求 Windows 10/11 x64、.NET 8 SDK、Windows SDK、Visual Studio C++ 桌面开发工具，以及项目当前使用的 Windows App SDK（WinUI 3）构建环境。

```powershell
dotnet build windows/Hinge.sln --configuration Release
dotnet test windows/Hinge.sln --configuration Release
.\scripts\build_release_windows.ps1
```

输出目录为 `publish/`。该目录和 `tmp/` 已被 `.gitignore` 排除，发布资产通过 GitHub Release 分发，不直接塞进源代码提交。

## 仓库结构

```text
         Kotlin / Jetpack Compose Android 客户端和原生服务
windows/                 Windows 桌面客户端、核心层、平台层和测试
protocol/                跨端协议和专题说明
installer/               EXE 安装器源码
scripts/                 构建、防火墙和卸载脚本
```

## 文档入口

- [第三方许可证登记](THIRD_PARTY_LICENSES.md)：实际随项目发布或参与构建的依赖清单；
- [协议说明](protocol/protocol.md)：跨端帧和传输约定；
- [Cloud Relay 协议说明](protocol/cloud-relay.md)：文件 API、端到端加密格式和信任边界；
- [Hinge-Relay 独立项目](https://github.com/Chengeeker/Hinge-Relay)：部署、GitHub 同步和 Cloudflare 配置；
- [安全策略](SECURITY.md)：局域网边界、报告问题和敏感配置；
- [更新日志](CHANGELOG.md)：面向用户的版本变更。

## 贡献

写代码前先确认功能是否已经存在、系统原生 API 或现成依赖是否能够解决，以及是否真的需要新增实现。跨端功能应同步更新协议、测试和文档；不要把单端 Mock 或回环测试描述成真实设备已经完成。

详见 [CONTRIBUTING.md](CONTRIBUTING.md)。

## 开源组件与合规说明

Hinge 的业务代码采用 [MITNC-1.0 License](LICENSE)。下面列出的是 Hinge 直接声明、参与构建或随运行时使用的主要开源组件；精确版本以 `app/build.gradle.kts`、各 `.csproj` 和构建工具解析结果为准。间接依赖由 Gradle 与 NuGet解析，不在 README 中重复抄录，审查入口见 [第三方许可证登记](THIRD_PARTY_LICENSES.md)。

Windows 端 QQ/微信托盘唤醒兼容逻辑参考了 [Electron](https://github.com/electron/electron)（MIT）公开的 `NotifyIconHost` 消息分发实现，用于识别 `Electron_NotifyIconHostWindow`、通知图标 ID 和托盘单击回调。Hinge 没有复制或打包 Electron 源码，也没有新增 Electron 运行时依赖；详细边界见 [第三方许可证登记](THIRD_PARTY_LICENSES.md)。

Windows 11 第一层资源管理器菜单的 COM 激活框架改编自 Microsoft 的 [vscode-explorer-command](https://github.com/microsoft/vscode-explorer-command)（MIT）。Hinge 在此基础上自行实现本地连接快照、动态机型子菜单、多文件参数传递和单实例发送；对应版权与使用边界已登记在 [第三方许可证登记](THIRD_PARTY_LICENSES.md)。

### 随应用使用的直接组件

| 组件 | 平台与版本 | 许可证 | 在 Hinge 中的用途 |
| --- | --- | --- | --- |
| [Jetpack Compose](https://developer.android.com/jetpack/compose) / AndroidX | Android / Compose BOM `2026.09.00` | Apache-2.0 | 原生界面、Material 3 与系统集成 |
| [Kotlin Coroutines](https://github.com/Kotlin/kotlinx.coroutines) | Android `1.10.2` | Apache-2.0 | 异步任务 |
| [Material Icons / Symbols](https://github.com/google/material-design-icons) | Android / 随包字体 | Apache-2.0 | 界面图标 |
| [liquid_glass_widgets 着色器](tools/reference/glass-upstream/LICENSE) | Android / 上游 `1.13.0` 衍生资产 | MIT | 可选液态玻璃的着色器 |
| [Microsoft.WindowsAppSDK](https://github.com/microsoft/WindowsAppSDK) | Windows / NuGet `2.4.0` | MIT | Windows 桌面客户端界面、窗口和系统集成基础能力 |
| [.NET Runtime / BCL](https://github.com/dotnet/runtime) | Windows / .NET `8` | MIT | Socket、压缩、加密、文件和系统集成基础能力 |

### 仅用于开发和测试的组件

Windows 测试使用 [xUnit](https://github.com/xunit/xunit) `2.5.3`、[Microsoft.NET.Test.Sdk](https://github.com/microsoft/vstest) `17.8.0`、[coverlet.collector](https://github.com/coverlet-coverage/coverlet) `6.0.0` 和 `xunit.runner.visualstudio` `2.5.3`；Android 使用 JUnit 和 Android Lint。这些组件不会被打包进最终用户运行时。

### 依赖选型说明

在做文件类型、媒体信息和压缩功能的技术选型时，我们参考过一些公开的项目清单，其中包括 vivo 办公套件公开页面列出的组件。这些材料只用于了解可选方案，不代表 Hinge 使用了 vivo 办公套件的实现。当前版本没有引入 `file-type`、`mediainfo.js`/MediaInfo、`ExifReader`、`fflate`、`pako` 或 `Jimp`，也没有复制它们的源码、打包文件或依赖配置：

- MIME/文件头识别使用 Hinge 自有的 Kotlin 小型实现；
- 音视频信息使用 Android Framework `MediaMetadataRetriever`；
- 图片尺寸与 EXIF 使用 Android Framework `BitmapFactory` / `ExifInterface`；
- Windows 媒体打开、文件属性和压缩使用 WinRT / .NET BCL。

如果后续确实引入新的第三方组件，会在提交中固定版本，并在 `THIRD_PARTY_LICENSES.md` 中记录许可证和 NOTICE 要求。

### 品牌 SVG 与签名材料

Windows 和 Android 使用的本地品牌 SVG 来自 Wikimedia Commons 对应条目，具体来源在 [第三方许可证登记](THIRD_PARTY_LICENSES.md) 中列出。它们属于各品牌商标，仅用于连接设备时的品牌识别，不表示 Hinge 与品牌存在合作或背书关系。

Android 发布包必须由发布者自行提供签名库、别名和密码。签名库、密码、临时转换文件和个人设备信息不进入 Git，也不会写入 README、发行版或构建日志；构建脚本只读取调用者提供的环境变量或参数。

## 手机互传的开源致谢与许可

感谢以下项目公开互传协议和实现细节。Hinge 的 Android 端自行实现了设备发现与文件传输。

| 参考项目 | 用途 | 上游许可 |
| --- | --- | --- |
| [Easy Share 1.0.7](https://github.com/HotKids/EasyShare/tree/775dbc0ae9fd8441016000a086888addd0a6781b) | 品牌编号、增强会话协商和短文字传输 | [MIT](https://github.com/HotKids/EasyShare/blob/775dbc0ae9fd8441016000a086888addd0a6781b/LICENSE) |
| [CatShare](https://github.com/kmod-midori/CatShare/tree/034a52b67fd1a5834c9cb3de2656dc244f3c3b3b) | 互传联盟的蓝牙发现、直连邀请和文件收发流程 | [MIT](https://github.com/kmod-midori/CatShare/blob/034a52b67fd1a5834c9cb3de2656dc244f3c3b3b/LICENSE) |
| [anDrop](https://github.com/TakeruF/androp/tree/1207776a3344837816b365779c1d8c1340d74344) | 同一 Wi-Fi 下的连接协商字段 | [GPL v3](https://github.com/TakeruF/androp/blob/1207776a3344837816b365779c1d8c1340d74344/LICENSE) |

Easy Share 和 CatShare 沿用同一份版权声明 `Copyright 2025 Midori Kochiya`。Hinge 随 Android 应用附带[完整版权声明与 MIT 许可原文](app/src/main/assets/licenses/easy-share.txt)，可在「设置 → 关于与支持 → 开放源代码许可」中查看。

收件确认和临时配对的交互还参考了 [LocalSend 协议](https://github.com/localsend/protocol)和 [PairDrop](https://github.com/schlagmichdoch/PairDrop)。更多组件及许可见[第三方许可清单](THIRD_PARTY_LICENSES.md)。
