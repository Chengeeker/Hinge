# Hinge Cloud Relay 协议（v1）

Cloud Relay 是 Hinge 的可选、异步文件中转通道。它不替换现有的 LAN TCP
`FILE_OFFER → FILE_ACCEPT → FILE_CHUNK → FILE_COMPLETE` 协议；LAN 会话可用时，
发送仍然走原有路径。只有用户在设置中开启自己的中转服务、目标设备已经在
Hinge 中被信任且两端都完成 Relay 注册时，文件才允许走 Cloud Relay。

[Hinge-Relay 2.0](https://github.com/Chengeeker/Hinge-Relay/blob/main/docs/HOSTING.md) 支持 Workers 或 Pages Functions 搭配私有 R2，也支持 Node.js 24 搭配 SQLite。文件名、大小、摘要和文件内容都在客户端加密后才离开设备。服务端可以从密文大小和分块数量推算文件大小。Relay 不支持互联网首次配对，也没有 Hinge 官方账号或中央文件服务。

## 1. 路由和状态

```text
发送文件
  ├─ 可用 LAN Session → 现有 Hinge TCP 文件传输
  └─ 无 LAN Session + Cloud Relay 已配置
       → 客户端加密 → 中转服务暂存 → 接收端轮询 → 解密/校验 → ACK
```

Cloud Relay 发送记录使用现有传输历史模型，并新增 `AwaitingPickup` 状态：

```text
queued → transferring → awaitingPickup → completed
                                  └──────→ failed
```

接收端先用共享 Relay 密钥把 manifest 的发送方 ID 映射回本地可信设备；不在可信
设备集合中的 manifest 不会被下载。之后只有在 AES-GCM、文件大小和明文 SHA-256
全部通过后才移动最终文件并发送 ACK。服务端收到 ACK 后记录确认信息，为发送端创建回执，随后删除加密 blob 和 inbox manifest。回执的状态为
`delivered`。发送端轮询 receipt 后把 `AwaitingPickup` 标记为完成。

Android/Windows 的轮询是尽力而为：Android 被系统完全停止时，不承诺即时唤醒；
manifest 在 TTL 内保留，下一次 Hinge 启动或轮询时仍可下载。

剪贴板同步使用独立的本地无线 ADB 通道。当前 Relay API 仅支持文件传输与设备注册。旧版 Worker 需要重新部署当前 `Hinge-Relay` 源码后才会关闭历史 `/v1/clipboard` 路由。

## 2. 设备标识、信任与认证

每台设备使用 Hinge 已有的长期 `DeviceId`。用户在两台已经互相信任的设备上手动
导入同一个 32 字节 `RelayEncryptionKey`，客户端计算：

```text
relayDeviceId = base64url(
  HMAC-SHA256(RelayEncryptionKey,
    "Hinge-Relay-Device-v1|" + HingeDeviceId)
)
```

中转服务不知道 Hinge `DeviceId` 或 Relay 密钥，只保存 `relayDeviceId` 和注册后
返回的随机设备 Token 哈希。设备注册需要管理员 Token；日常 API 需要：

```http
Authorization: Bearer <deviceToken>
X-Hinge-Relay-Device: <relayDeviceId>
```

注册接口：

```http
POST /v1/register
```

该接口只用于首次注册或重新生成设备 Token。管理员 Token 不写入配置文件，也不
由 Hinge 持久化；设置页注册成功后清空输入框。

## 3. 客户端加密格式

### 3.1 Transfer key

每个 transfer 使用独立的 32 字节密钥：

```text
salt = SHA-256(UTF-8(transferId))
info = UTF-8(
  "Hinge-Cloud-Relay-v1|" + senderRelayDeviceId + "|" + receiverRelayDeviceId)
transferKey = HKDF-SHA256(
  ikm=RelayEncryptionKey, salt=salt, info=info, length=32)
```

### 3.2 文件分块

- 明文分块大小固定为 `8 MiB`；空文件仍有一个空明文分块。
- 每一块使用 AES-256-GCM；每块内容是 `ciphertext || tag`，其中
  `tag` 固定 16 字节。
- nonce 为 `SHA-256(UTF-8(transferId))[0..7] || uint32_be(partNumber)`，长度 12
  字节；part 编号从 1 开始。
- AAD 为以下 UTF-8 字符串：

```text
Hinge-Cloud-Relay-v1|transferId|senderRelayDeviceId|receiverRelayDeviceId|partNumber|plaintextLength
```

manifest 的 `ciphertextSize` 为明文文件大小加上 `16 × partCount`。服务端可以按 part 返回加密数据。客户端用分块编号和长度参与认证，分块乱序会导致校验失败。

### 3.3 加密 manifest 元数据

文件名、MIME、明文大小、修改时间和 SHA-256 序列化为 JSON 后，使用同一个
`transferKey` 加密。metadata nonce 为：

```text
SHA-256(UTF-8("Hinge-Cloud-Relay-v1|metadata|" + transferId))[0..11]
```

metadata AAD 为：

```text
Hinge-Cloud-Relay-v1|metadata|transferId|senderRelayDeviceId|receiverRelayDeviceId
```

manifest 仅保存 `metadataCiphertext`、`metadataNonce` 和 `metadataTag` 的
base64url 字符串。服务端需要校验 manifest 结构，但不读取其中的明文元数据。

## 4. 文件 API v1

| 方法和路径 | 用途 | 身份 |
| --- | --- | --- |
| `GET /v1/health` | 健康检查和版本 | 无 |
| `POST /v1/register` | 注册/重置设备 Token | 管理员 Token |
| `GET /v1/devices/{relayDeviceId}` | 检查目标是否已注册 | 设备 Token |
| `POST /v1/transfers` | 创建或恢复分块上传 | 发送设备 |
| `PUT /v1/transfers/{id}/parts/{n}` | 上传加密 part | 发送设备 |
| `POST /v1/transfers/{id}/complete` | 校验分块列表并发布 inbox manifest | 发送设备 |
| `GET /v1/inbox` | 获取接收端待处理 manifest | 接收设备 |
| `GET /v1/transfers/{id}/parts/{n}` | 按范围下载加密 part | 接收设备 |
| `POST /v1/transfers/{id}/ack` | 删除 blob/manifest 并创建 receipt | 接收设备 |
| `GET /v1/receipts` | 查询已送达 transfer | 发送设备 |
| `DELETE /v1/receipts/{id}` | 删除已消费 receipt | 发送设备 |
| `POST /v1/maintenance/cleanup` | 可选的分批清理入口 | 独立维护令牌 |

文件及其状态的主要存储键如下。

```text
devices/{relayDeviceId}.json
transfers/{senderRelayDeviceId}/{transferId}.json
partstates/{senderRelayDeviceId}/{transferId}/{index}.json
blobs/{receiverRelayDeviceId}/{transferId}.bin
acknowledgements/{receiverRelayDeviceId}/{transferId}.json
inbox/{receiverRelayDeviceId}/{transferId}.json
receipts/{senderRelayDeviceId}/{transferId}.json
```

R2 桶或 SQLite 数据目录必须保持私有。默认 TTL 为 168 小时，最多 30 天。Worker 使用 Cron Trigger，Pages 需要外部定时任务，独立服务自带定时器。过期任务停止取件，物理清理由后续批次完成。

## 5. 兼容与限制

- 保持 `API_VERSION=1`、`CONFIG_SCHEMA_VERSION=1` 和原有加密格式。新客户端校验健康响应中的服务名和版本，优先用服务端的 `serverTime` 与 `maxTtlHours` 确定有效期。旧服务缺少扩展字段时走兼容路径。健康检查成功只表示接口可识别。
- 上传中断后向原设备重发同一份未修改的文件。客户端校验文件和任务身份，复用有效任务的密文元数据，按 `uploadedParts` 跳过已确认的分块。旧服务缺少分块清单时可能重传。首次提交前保存完整分块清单，响应丢失后可以用原任务再次提交。旧服务如果返回 404，应先确认收件情况，避免重复发送。
- 下载按已写入的完整分块恢复，校验完成后保存本地接收状态，再确认收件。确认失败时可补发 ACK。收件箱及回执按 `cursor` 翻页，即使本页为空也要判断是否还有下一页。只有存在待确认发送时才轮询回执。
- 临时错误有限重试。注册会轮换设备令牌，不自动重试。服务地址或文件密钥变化后需重新注册。旧桶中的数据不会自动复制到新桶或数据库。
- 局域网可用时仍优先走 TCP，两个通道之间不接续分块。已提交文件没有发送端撤回接口。Android 被系统强制停止后要等应用再次运行才能继续收件。公网桌面远控使用独立服务。

## 7. 统一 Relay 3.0 扩展（实时在线状态、信令与桌面隧道）

Hinge Relay 3.0 将原异步文件中转（API v1）与公网桌面远控合为单一服务，保持 `API_VERSION=1` 与 `CONFIG_SCHEMA_VERSION=1` 向后兼容：

- **`GET /v1/health` 能力协商**：新增可选 `capabilities` 数组（Worker / Node.js 24 独立版返回 `["files-v1", "presence-v1", "signal-v1", "desktop-v1"]`；Pages Functions 仅 HTTP 返回 `["files-v1"]`）。
- **实时状态与信令（`GET /v1/presence`，WebSocket 升级）**：沿用 `Authorization: Bearer <deviceToken>` 与 `X-Hinge-Relay-Device`。载荷使用独立密钥 `HMAC-SHA256(RelayEncryptionKey, "Hinge-Relay-Presence-v1")` 与 AES-256-GCM 端到端加密，线格式为 `v1.<base64url(nonce12 || ciphertext || tag16)>`，AAD 为 `Hinge-Relay-Presence-v1|<senderRelayDeviceId>|<kind>`。支持 `presence`、`subscribe`、`query`、`signal`（如文件上传完成后发送 `inbox_hint` 触发接收端立即拉取）与 `"ping"` / `"pong"` 保活。HTTP 兜底 `GET /v1/presence?peers=id1,id2`。
- **统一桌面隧道**：`GET /v1/desktop/host` 与 `GET /v1/desktop/phone?target=<hostRelayDeviceId>` 复用设备令牌鉴权；旧版 `/v1/host` 与 `/v1/phone`（`HOST_KEY`/`PHONE_KEY`）保持兼容。
- **三态可达性**：客户端将对端状态区分为 `LAN_CONNECTED`（局域网已连接）、`RELAY_ONLINE`（公网在线 · 未连局域网）、`OFFLINE`（离线或休眠）。
- **一键部署**：Windows 客户端内置 `Hinge.Unified.Worker.mjs`（3.1.0），通过 Cloudflare REST API 自动创建私有 R2 存储桶、Durable Object `HingeRelayHub`、随机 `RELAY_ADMIN_TOKEN` Secret、每小时 Cron 并完成本机注册。
- **对称一次性设备授权（`invite-v1`）**：任意已注册设备可通过 `POST /v1/invites` 生成 10 分钟有效、单次使用的随机授权码（服务端仅存哈希，原子标记 `inviteused/{hash}.json` 防重放），导出 `hinge-relay-setup://v2/...` 导入包。另一端点击「粘贴导入/授权包」即可直接调用 `POST /v1/register/invite` 完成注册，无需保存或传递 `RELAY_ADMIN_TOKEN`。

## 6. 变更检查清单

1. 对照 Android Kotlin 的 `Relay.kt`、`RelayUpload.kt`、`RelayPolicy.kt` 和 Windows 的 `CloudRelayCrypto.cs`、`CloudRelayClient.cs`、`CloudRelayTransferService.cs`，用已有跨端向量检查加密结果。
2. 检查 Hinge-Relay 的旧记录兼容、上传恢复、重复提交、ACK、回执消费与分批清理。
3. 运行 Android 和 Windows 的 Relay 测试及服务端部署测试。分别在实际设备验证断网、重启、换址、文件被改写、收件与回执。
