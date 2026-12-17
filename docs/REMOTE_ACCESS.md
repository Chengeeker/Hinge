# 远程开机与公网远控

适用于 Android 3.10.0 和 Windows 3.3.0 及以上版本。局域网开机由手机直接发包。出门后控制电脑，推荐在 Windows 端「公网远控（自建服务）」部署到自己的 Cloudflare 账户。电脑须保持开机、联网并运行 Hinge。手机只需 Hinge。

## 第一次先在局域网配对

1. 在 Windows「设置 → 投屏与远控 → 手机远控电脑」开启「允许手机查看电脑桌面」。要用鼠标、键盘和系统操作，还需开启「允许 Android 手机控制此电脑」。
2. 手机上连接这台电脑，在「设置 → 投屏与远控 → 手机控制电脑」开启远控，打开「电脑桌面」。
3. 当面核对两端身份码，完全一致再确认。看到桌面后退出。更换设备、重装或清除桌面身份后，回到局域网重新核验。

## 在家用手机开机

电脑用网线接入路由器并保持供电。在主板固件中查找 Wake on LAN 或 PCIe 唤醒，在以太网卡的驱动及电源管理中允许魔术包唤醒。启用方式因机型而异，建议先从睡眠测试。[微软的电源状态说明](https://learn.microsoft.com/en-us/windows/win32/power/system-power-states)指出，快速启动关机和 S5 完全关机后的唤醒取决于硬件及固件。

手机连接同一局域网，在「连接设备」找到离线电脑，点「远程开机」。也可以在「手机控制电脑」底部找到未连接的电脑。确认有线网卡地址和私网 IPv4 后发送。若没有自动填入，请在 Windows 运行 `ipconfig /all`，使用以太网的物理地址和 IPv4。

发送提示只说明手机发出了广播。请等电脑确实上线。访客网络、无线隔离、跨子网、断电或关机后网卡不再供电都可能使广播无效。部署在这台电脑上的 Tunnel 会随关机停止，外网唤醒另需局域网内的常在线设备，本版只提供局域网开机。

## 在 Windows 一键部署

准备一个自己的 [Cloudflare Workers 账户](https://dash.cloudflare.com/?to=/:account/workers-and-pages)，选择 Workers Free，首次使用按控制台提示开通 workers.dev 子域名。无需购买域名、安装命令行工具、配置路由器或开通 Zero Trust。Hinge 不会替你选择套餐或购买服务。若使用付费账户，使用量可能产生费用。

1. 在 Windows「设置 → 投屏与远控 → 手机远控电脑」开启「允许手机查看电脑桌面」和「公网远控（自建服务）」。要操作电脑还需开启「允许 Android 手机控制此电脑」。
2. 在向导中打开 Workers 控制台，进入目标账户。复制浏览器地址栏的完整网址，粘贴到第一栏。也可以直接填 32 位账户 ID。
3. 打开[创建 API 令牌](https://dash.cloudflare.com/profile/api-tokens)，选自定义令牌，权限只选 **Account → Workers Scripts → Edit**，账户资源只包含本次使用的账户。建议设置短有效期。这项权限能改动所选账户的其他 Worker，请只在自己的 Windows 电脑输入。不要使用 Global API Key。
4. 将令牌粘贴到第二栏，点击「一键部署并开启」。向导会创建随机命名的 Worker、SQLite Durable Object 和两端独立的连接密钥，启用 workers.dev。等待状态变为「电脑已在线待命」。部署所用 API 令牌不会保存或同步给手机，部署成功后即可在控制台撤销。
5. 手机和电脑在同一局域网时，按上面的配对步骤打开一次「电脑桌面」。如果此前已配对，在部署完成后重新打开一次即可。手机会通过已核验身份的加密桌面连接自动同步该电脑的公网配置。

日常使用时，在手机「设置 → 投屏与远控 → 手机控制电脑 → 公网远控」点选已同步的电脑，阅读流量提示后点「继续连接」。手机无需 WARP，也不用填写 IP、域名或令牌。若显示「等待同步公网配置」，请先在电脑检查部署状态，再回到局域网打开电脑桌面。

### 暂停、恢复和故障处理

- 在 Windows 关闭「公网远控（自建服务）」可停止服务连接。再次开启会复用本机加密保存的配置。更换服务后，手机需要在局域网重新同步。停用、替换和卸载都不会删除云端资源，旧 Worker 可在控制台按名称核对后手动清理。
- 如果手机丢失，先在 Windows 撤销设备信任。若怀疑连接凭据外泄，请更换自建服务，清理旧 Worker，再让其余手机重新同步。仅有连接密钥无法通过桌面证书校验。
- 提示部署失败时，依次检查令牌权限、账户、workers.dev 子域名和免费计划用量。提示已创建部分资源时，先按提示的名称核对控制台。请勿连续重复部署。
- 电脑显示离线时，检查网络能否访问该账户的 workers.dev 地址。手机连接失败还可能是电脑睡眠、另一个观看者占用、服务限额或网络阻断。应用不会自动改用其他公网服务。两端的画面和操作由桌面双向 TLS 保护，服务可见连接时间、地址及流量大小等网络信息。

## 已配置 Tunnel 和 WARP 的用户

1. 在 Windows 的「手机远控电脑」页展开「手动配置 Cloudflare Tunnel 和 WARP」，打开「允许通过私网隧道远控」。开关默认关闭，打开后可查看这台电脑的候选私网地址。建议在路由器上给它保留固定地址。
2. 使用自己的 [Cloudflare Zero Trust](https://developers.cloudflare.com/cloudflare-one/setup/) 组织，选择 Free。按[私网路由指南](https://developers.cloudflare.com/cloudflare-one/networks/connectors/cloudflare-tunnel/private-net/cloudflared/connect-cidr/)创建命名 Tunnel，在电脑上按控制台指引安装并运行 cloudflared。将连接器令牌留在电脑本地。
3. 添加电脑私网 IP 的单主机路由，例如 `192.168.1.21/32`。启用 Gateway 的 TCP 代理，限制组织注册，按策略优先级先放行本人到该 IP 的 TCP 52839，再阻止对该主机的其余访问。默认组织内设备可能访问已路由的私网，务必设置限制。无需公开主机名、端口映射或转发整个局域网。不要放行普通工作区、ADB 或文件共享端口。
4. 手机安装 [Cloudflare One Client](https://developers.cloudflare.com/cloudflare-one/team-and-resources/devices/cloudflare-one-client/deployment/manual-deployment/)，加入同一组织。设置 [Split Tunnels](https://developers.cloudflare.com/cloudflare-one/team-and-resources/devices/cloudflare-one-client/configure/route-traffic/split-tunnels/) 让目标 IP 走 WARP。默认排除的私网段需要调整，使用包含模式时按官方说明保留组织运行所需的地址。
5. 连接 WARP。在手机「手机控制电脑 → 公网远控 → 高级连接」选择电脑，填写私网 IP，例如 `192.168.1.21`，确认流量提醒。手机检查系统 VPN 路由和电脑证书，无法代你验证 VPN 服务商。切换网络或断开后请重新确认。关闭电脑端「允许通过私网隧道远控」即可停止此入口。

无法连接时依次核对本地桌面配对、两端开关、Tunnel 在线状态、同一组织、目标 IP、分流和 Gateway 策略。电脑提示端口被占用时先处理冲突。局域网桌面不依赖此端口。

## 流量如何计算

默认关闭电脑声音并启用省流画质。视频目标 2 Mbps 约 0.9 GB/小时，8 Mbps 约 3.6 GB/小时。实际用量受内容、声音、封装和重传影响。手机显示本次流量，在「公网远控」按本地自然月累计本机发送及接收的桌面应用数据。月预算由你填写，达到后提醒，连接会继续。此统计不含 TLS 和 VPN 等额外开销，也不含其他设备或应用。

截至 2026-12-16，自动部署使用 [Workers Free](https://developers.cloudflare.com/workers/platform/pricing/) 和 [Durable Objects Free](https://developers.cloudflare.com/durable-objects/platform/pricing/)。两者各有每天 10 万请求的限制，Durable Objects 另有每天 13,000 GB·秒的运行额度。WebSocket 建连消耗请求，Durable Objects 计费时按每 20 条入站消息折算 1 次请求。GB·秒衡量内存占用和运行时间。画质、输入频率、消息拆分及同账户其他应用都会影响可用时长。超额可能导致断线或当天无法再用。准确用量请在自己账户的 Cloudflare 控制台查看。Hinge 不保留查询账户账单的令牌。

手动私网方案的 [Tunnel 限制](https://developers.cloudflare.com/cloudflare-one/account-limits/#cloudflare-tunnel)未列出固定月度 GB 流量包。[Realtime TURN 与 SFU 的每月 1,000 GB](https://developers.cloudflare.com/realtime/sfu/platform/pricing/)不适用于上述两种方式。免费服务均受供应商政策及实际网络条件影响。
