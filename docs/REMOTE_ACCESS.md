# 远程开机与公网远控

适用于 Android 3.9.0 和 Windows 3.2.0 主线。局域网开机由手机直接发包。公网远控需要电脑已开机、Hinge 正在运行，并配置你自己的私网隧道。

## 第一次先在局域网配对

1. 在 Windows「设置 → 投屏与远控 → 手机远控电脑」开启桌面共享。要用鼠标、键盘和系统操作，还需允许手机控制。
2. 手机上连接这台电脑，在「设置 → 投屏与远控 → 手机控制电脑」开启远控，打开「电脑桌面」。
3. 当面核对两端身份码，完全一致再确认。看到桌面后退出。更换设备、重装或清除桌面身份后，回到局域网重新核验。

## 在家用手机开机

电脑用网线接入路由器并保持供电。在主板固件中查找 Wake on LAN 或 PCIe 唤醒，在以太网卡的驱动及电源管理中允许魔术包唤醒。启用方式因机型而异，建议先从睡眠测试。[微软的电源状态说明](https://learn.microsoft.com/en-us/windows/win32/power/system-power-states)指出，快速启动关机和 S5 完全关机后的唤醒取决于硬件及固件。

手机连接同一局域网，在「连接设备」找到离线电脑，点「远程开机」。也可以在「手机控制电脑」底部找到未连接的电脑。确认有线网卡地址和私网 IPv4 后发送。若没有自动填入，请在 Windows 运行 `ipconfig /all`，使用以太网的物理地址和 IPv4。

发送提示只说明手机发出了广播。请等电脑确实上线。访客网络、无线隔离、跨子网、断电或关机后网卡不再供电都可能使广播无效。部署在这台电脑上的 Tunnel 会随关机停止，外网唤醒另需局域网内的常在线设备，本版只提供局域网开机。

## 在外用手机控制电脑

1. 在 Windows 的「手机远控电脑」页打开「允许公网远控」。开关默认关闭，打开后可查看这台电脑的候选私网地址。建议在路由器上给它保留固定地址。
2. 使用自己的 [Cloudflare Zero Trust](https://developers.cloudflare.com/cloudflare-one/setup/) 组织，选择 Free。按[私网路由指南](https://developers.cloudflare.com/cloudflare-one/networks/connectors/cloudflare-tunnel/private-net/cloudflared/connect-cidr/)创建命名 Tunnel，在电脑上按控制台指引安装并运行 cloudflared。将连接器令牌留在电脑本地。
3. 添加电脑私网 IP 的单主机路由，例如 `192.168.1.21/32`。启用 Gateway 的 TCP 代理，限制组织注册，按策略优先级先放行本人到该 IP 的 TCP 52839，再阻止对该主机的其余访问。默认组织内设备可能访问已路由的私网，务必设置限制。无需公开主机名、端口映射或转发整个局域网。不要放行普通工作区、ADB 或文件共享端口。
4. 手机安装 [Cloudflare One Client](https://developers.cloudflare.com/cloudflare-one/team-and-resources/devices/cloudflare-one-client/deployment/manual-deployment/)，加入同一组织。设置 [Split Tunnels](https://developers.cloudflare.com/cloudflare-one/team-and-resources/devices/cloudflare-one-client/configure/route-traffic/split-tunnels/) 让目标 IP 走 WARP。默认排除的私网段需要调整，使用包含模式时按官方说明保留组织运行所需的地址。
5. 连接 WARP。在手机「手机控制电脑 → 公网远控」选择电脑，填写私网 IP，例如 `192.168.1.21`，确认流量提醒。手机检查系统 VPN 路由和电脑证书，无法代你验证 VPN 服务商。切换网络或断开后请重新确认。关闭电脑端「允许公网远控」即可停止此入口。

无法连接时依次核对本地桌面配对、两端开关、Tunnel 在线状态、同一组织、目标 IP、分流和 Gateway 策略。电脑提示端口被占用时先处理冲突。局域网桌面不依赖此端口。

## 流量如何计算

默认关闭电脑声音并启用省流画质。视频目标 2 Mbps 约 0.9 GB/小时，8 Mbps 约 3.6 GB/小时。实际用量受内容、声音、封装和重传影响。手机显示本次流量，在「公网远控」按本地自然月累计本机发送及接收的桌面应用数据。月预算由你填写，达到后提醒，连接会继续。此统计不含 TLS 和 VPN 等额外开销，也不含其他设备或应用。

截至 2026-12-15，[Free 计划](https://www.cloudflare.com/plans/#sase)列出 50 个用户席位，开通可能要求填写付款资料。[Tunnel 限制](https://developers.cloudflare.com/cloudflare-one/account-limits/#cloudflare-tunnel)未列出固定月度 GB 流量包。[私网路由与公开主机名的流媒体条件不同](https://developers.cloudflare.com/cloudflare-one/faq/cloudflare-tunnels-faq/#large-file-and-streaming-traffic-through-tunnel)。[Realtime TURN 与 SFU 的每月 1,000 GB](https://developers.cloudflare.com/realtime/sfu/platform/pricing/)不适用于这条链路。接入效果和费用请结合当地线路、运营商及账户方案判断。
