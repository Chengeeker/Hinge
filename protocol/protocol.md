# Hinge Protocol Specification v0.1 (Single Source of Truth)

> **权威性声明 (SSOT)**：
> 本规约是 Hinge 跨设备通信协议的**最高唯一事实来源 (Single Source of Truth)**。
> 所有客户端代码（Windows .NET 8 / Android Dart）的编解码实现必须严格服从本文档定义。

---

## 1. 协议设计目标与分层模型

Hinge Protocol 采用分层解耦架构：
```text
+-----------------------------------------------------------------+
|                  应用层载荷 (Application Payload)                 |
|   JSON 控制信令 / 16B 遥控事件 / 20B 视频流 / 28B 2MiB 文件块    |
+-----------------------------------------------------------------+
|                  传输帧层 (Transport Frame Layer)                |
|             严格 52 字节固定二进制帧头 (Fixed 52-Byte Header)     |
+-----------------------------------------------------------------+
|                  网络传输层 (Transport Abstraction)              |
|        TCP 52831 (控制/可靠流)  /  IStreamTransport (未来UDP/QUIC)|
+-----------------------------------------------------------------+
```

---

## 2. 消息帧基础结构 (Fixed Frame Header - 52 Bytes)

所有通过长连接传输的数据帧，必须以**严格 52 字节**的大端序二进制头作为起始：

```text
 0                   1                   2                   3
 0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                       Magic Bytes (4B)                        |
|                     0x4F, 0x53, 0x50, 0x31 ("OSP1")           |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|          Version (2B)         |       MessageType (2B)        |
|             0x0001            |          enum uint16          |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                                                               |
|                     Message ID (16B UUID)                     |
|                                                               |
|                                                               |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                                                               |
|                  Timestamp (8B Unix Seconds)                  |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                                                               |
|                     Session ID (16B UUID)                     |
|                                                               |
|                                                               |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                      Payload Length (4B)                      |
|                     uint32, Big-Endian                        |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                                                               |
|               Payload Data (Variable Length)                  |
|                                                               |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
```

### 字段说明：
- **Magic Bytes (4 Bytes)**：`0x4F, 0x53, 0x50, 0x31`（ASCII `"OSP1"`）。
- **Version (2 Bytes)**：协议主版本号，当前固定为 `0x0001`。
- **MessageType (2 Bytes)**：16 位大端序无符号整数，映射业务报文类型。
- **Message ID (16 Bytes)**：RFC 4122 v4 UUID 二进制字节，采用网络字节序（`big-endian`），唯一标识单条消息；发送端不得默认使用全零值。
- **Timestamp (8 Bytes)**：64 位大端序有符号整数，Unix 纪元秒级时间戳。
- **Session ID (16 Bytes)**：会话标识 UUID，未建立会话时全为 0x00。
- **Payload Length (4 Bytes)**：32 位大端序无符号整数，紧随其后的有效载荷字节数；实现必须拒绝负数语义、整数溢出和超过实现上限的载荷。当前实现上限为 16 MiB。
- **总头部长**：`4 + 2 + 2 + 16 + 8 + 16 + 4 = 52` 字节。
- **校验设计**：基础帧头不包含通用 Checksum；各业务载荷自决完整性校验（如大文件与同步清单使用 SHA-256）。
- **解析安全边界**：接收端在分配载荷缓冲区前必须校验长度，当前最大完整载荷为 16 MiB；超过上限的帧直接拒绝。

---

## 3. 消息类型映射表 (MessageType)

| ID (Hex) | 枚举标识 | 载荷格式 | 对应模块 | 说明 |
| :--- | :--- | :--- | :--- | :--- |
| `0x0001` | `DEVICE_DISCOVERY` | JSON | Discovery | 默认向 UDP 52830 广播声明；报文中的可选 `discoveryPort` 用于固定端口被占用时的临时 UDP 回答端口；发送端同时支持全局广播与各 IPv4 网卡定向广播 |
| `0x0002` | `PAIR_REQUEST` | JSON | Pairing | 设备配对申请 |
| `0x0003` | `PAIR_CONFIRM` | JSON | Pairing | 设备配对确认 |
| `0x0010` | `SESSION_INIT` | JSON | Session | 会话握手发起 |
| `0x0011` | `SESSION_ACK` | JSON | Session | 会话握手确认 |
| `0x0012` | `HEARTBEAT_PING` | Empty | Session | 默认5秒探测；Android后台对端使用20秒 |
| `0x0013` | `HEARTBEAT_PONG` | Empty | Session | 存活心跳应答 |
| `0x0020` | `TEXT_MESSAGE` | JSON | Transfer | 短文本/URL即时投送 |
| `0x0030` | `FILE_OFFER` | JSON | Transfer | 文件发送邀约与哈希元数据 |
| `0x0031` | `FILE_ACCEPT` | JSON | Transfer | 接受文件邀约并指定断点 offset |
| `0x0032` | `FILE_REJECT` | JSON | Transfer | 拒绝接收文件 |
| `0x0033` | `FILE_CHUNK` | Binary | Transfer | 28B子头 + 默认 2MiB 分块流；接收端兼容更小旧分块 |
| `0x0034` | `FILE_COMPLETE` | JSON | Transfer | 发送端数据结束与 SHA-256 摘要 |
| `0x0035` | `SYNC_MANIFEST_REQ` | JSON | Sync | 请求目录同步清单 |
| `0x0036` | `SYNC_MANIFEST_RESP`| JSON | Sync | 应答目录同步清单 |
| `0x0037` | `SYNC_PULL_REQ` | JSON | Sync | 差量文件拉取请求 |
| `0x0038` | `FILE_SAVE_RESULT` | JSON | Transfer | 支持保存确认的接收端回报校验及落盘结果 |
| `0x0040` | 已废弃（保留编号） | — | — | 旧剪贴板同步帧；不得用于新功能 |
| `0x0050` | `REMOTE_INPUT` | Binary | Remote | 16B 遥控键鼠事件或公开挑战 |
| `0x0051` | `SECURE_REMOTE_INPUT` | Binary | Remote | AES-256-GCM 加密遥控事件 |
| `0x0060` | `SCREEN_STREAM` | Binary | Mirror | 20B 流子头 + 裸 NALU / 信令 |
| `0x0070` | `NOTIFICATION_EVENT` | JSON | Tools | 移动端通知事件广播 |
| `0x0071` | `NOTIFICATION_ACTION`| JSON | Tools | 桌面端通知操作回传闭环 |
| `0x0080` | `TOOL_COMMAND` | JSON | Tools | 原生工具任务调度 |
| `0x0081` | `TOOL_RESULT` | JSON | Tools | 原生工具任务执行结果 |
| `0x0082` | `COMPRESSED_CONTROL` | 二进制封装 | Session/Tools | 双方协商后压缩大控制载荷，内部保留原消息类型 |
| `0x0083` | `GAME_PROFILE_SYNC` | JSON | Remote | 受信任 Windows 与 Android 之间读取、保存游戏按键预设 |

`DEVICE_DISCOVERY` 的 JSON 报文中，`automaticReconnect` 是可选布尔字段：设备主动恢复历史会话时置为 `true`；手动连接请求或旧客户端省略该字段时按 `false` 处理。接收端对自动请求查询本地信任库中的 `deviceId`；该 ID 由对端自报，不能单独证明密码学身份。直接 TCP 会话另有自己的连接及可选配对码逻辑，不能据此断言所有新连接都经过用户授权。

### 3.3 BLE 唤醒不是 OSP1 消息

Windows Explorer 右键发送文件时，如果目标 TCP 会话不可用，Windows 可发送短暂的 BLE manufacturer-data 广播，唤醒已通过 Android `CompanionDeviceManager` 关联的 Hinge。该广播只携带 `HGW` 魔数、协议版本、唤醒原因和短设备标签，不进入 OSP1 帧、不携带文件或配对凭据；Android 收到系统 presence 回调后启动原生连接服务并重试历史可信 LAN peer。完整格式、时序和失败兜底见 [`wake.md`](wake.md)。

### 3.2 可选控制数据压缩

`SESSION_INIT` 和 `SESSION_ACK` 的身份 JSON 可以带有 `capabilities` 数组。
当双方都声明 `control-compression-zlib-v1` 时，发送端才可以把较大的 JSON
控制载荷封装为 `COMPRESSED_CONTROL`；未声明能力的旧客户端继续使用原始消息类型。

`COMPRESSED_CONTROL` 的载荷格式为：

```text
EnvelopeVersion (1B) + Flags (1B, must be 0) + InnerMessageType (2B, big-endian)
+ UncompressedLength (4B, big-endian) + ZLIB payload
```

当前只对工作区、同步、通知和文本等 JSON 控制消息启用，并要求压缩后连同
8 字节封装头确实小于原始载荷；文件分块、屏幕流、握手和心跳不走该路径。
解压后的长度必须等于 `UncompressedLength`，并且不能超过 16 MiB。

### 3.2.1 文件流式校验能力

`SESSION_INIT` 和 `SESSION_ACK` 的 `capabilities` 数组可以声明
`streaming-file-hash-v1`。双方都声明该能力时，新的、从 offset 0 开始的文件传输可以在
`FILE_OFFER.sha256` 中发送空字符串，并在发送 `FILE_CHUNK` 的同时计算 SHA-256，最后由
`FILE_COMPLETE.sha256` 提交完整文件摘要。接收端对连续到达的块也可以边写入边校验。

如果任一端没有声明该能力，发送端必须在 `FILE_OFFER` 前计算并填写完整 SHA-256，保持旧版
客户端的行为。续传（`FILE_ACCEPT.offset > 0`）仍需要完整文件摘要。Windows 接收端发现块偏移不连续时回退到完整临时文件校验。Android 使用追加写入，偏移不连续时会拒绝本次写入。

该能力只改变摘要计算时机，不改变 `FILE_ACCEPT`、`FILE_CHUNK` 子头、`FILE_COMPLETE` 或
旧版互操作语义；BLE 仍然只是唤醒通道，不能承载文件数据。

### 3.2.2 文件回执与批次

Android 和 Windows 都可作为收发端。接收端声明 `file-save-result-v1` 后，发送端可在 `FILE_OFFER` 加上
`requireSaveResult: true`。接收端校验大小和 SHA-256 并成功原子更名后，在原会话上发送
`FILE_SAVE_RESULT`，包含 `transferId`、`success: true`。校验或保存失败时发送
`success: false` 和 `error`。发送端按连接与传输 ID 匹配结果，只有收到肯定确认才标记完成。
发出 `FILE_COMPLETE` 后等待超时或断线，发送端标为待核对，停止自动重发。未声明能力的接收端沿用原协议，发送端只显示已发出。可选 `batchId`（UUID）只用于收发记录分组，每个文件仍使用独立的 `transferId` 和回执。

Android 额外声明 `file-conflict-choice-v1` 时，Windows 可在指定目录的前台邀请中附带 `askIfExists: true`。遇到同名文件，Android 在接收文件内容之前返回 `FILE_REJECT` 和一次性的 `conflictToken`。选择保留两份时以普通邀约重试，跳过则不再发起。只有用户选择替换时才以 `replaceToken` 回传该值。凭据只在原连接的下一个指定文件邀约上使用，有效期 120 秒。接收端在邀约和最终保存时复核目标路径、大小和修改时间。复核不符时另存，不先删除旧文件。后台排队和中转均不主动请求替换。

### 3.1 工作区工具命令 (`TOOL_COMMAND` / `TOOL_RESULT`)

工作区数据读取和双端配对使用请求-响应 JSON，不新增传输层。请求格式：

```json
{
  "commandId": "uuid",
  "command": "calendarEvents",
  "payload": {}
}
```

结果格式：

```json
{
  "commandId": "uuid",
  "success": true,
  "payload": []
}
```

当前实现的命令包括 `getDeviceSummary`、`calendarEvents`、`calendarCreate`、`photos`、`photosPage`、`photoBytes`、`files`、`browseFiles`、`browseFilesPage`、`loadNotes`、`saveNote`、`deleteNote`、`loadTasks`、`saveTask`、`deleteTask`、`notificationHistory`、`notificationHistoryAction` 和 `pairDevice`。其中 `notificationHistoryAction` 根据 `payload.action` 执行打开、单条删除或清空历史。通知历史命令的分页字段、返回模型和隐私边界见 [`notification.md`](notification.md)。失败时 `success` 为 `false` 并附带 `error` 文本；权限不足由 Android 平台层返回错误，不伪造空数据。

---

### 日历扩展与栖历（Qili）统一来源/去重

日历支持 `calendarCreate` 与增强的 `calendarEvents`。Windows 端传入 `title`、Unix 毫秒时间戳 `start`/`end`、`allDay` 和可选的 `location`；Android 端仅在用户确认后调用系统日历的“新建日程”界面预填这些字段，不直接写入日历数据库，因此不额外申请 `WRITE_CALENDAR`。

Android 与 Windows 均支持直连栖历（Qili）CalDAV 服务端（零服务端改动）：
- 登录兼容网页密码（客户端 PBKDF2-HMAC-SHA256 600,000 次派生登录校验值，换取独立可撤销的设备密码后退出临时网页会话）与 32 位小写十六进制设备密码（通过 `PROPFIND` `X-Qili-Auth` 响应头区分）。仅允许 HTTPS 根地址且禁止重定向。
- Windows 使用 DPAPI (`LOCAL=user`)、Android 使用 Android Keystore (`AES/GCM/NoPadding`) 加密保存设备凭据，不持久化网页密码或会话 Cookie；两端凭据各自独立，不通过局域网 RPC 透传。
- 支持读取 `personal`（可读写）与 `google`（只读镜像）集合，并支持在 `personal` 中通过 `If-None-Match: *` 直接新建简单日程。

`calendarEvents` 每条记录除 `id`、`title`、`start`、`end`、`location`、`allDay`、`description`、`calendarName`、`eventType`、`eventColor`、`timeZone` 外，还可选返回统一来源字段：`uid`、`sourceId`、`sourceKind`、`readOnly`、`matchTitle`、`recurrenceRule`。Android 端仅做单来源实例去重并保留全部可见来源，由消费端（Android `OriginalCalendar` 与 Windows `CalendarPage`）统一与栖历事件合并去重，确保离线回退不丢日程。

**统一来源优先级与三层去重规则**：
1. 优先级：`qili_personal` (100) > `qili_google` (90) > `phone_local` (70) > `phone_google` (60) > `phone_qili_local` (40) > `phone_qili_dav` (30)。
2. 第一层（单来源实例去重）：按 `(sourceId, uid/id, start, allDay)` 与同来源规范化内容去重，保留真实重复实例。
3. 第二层（跨来源精确去重）：按 `(uid, occurrenceStart, allDay)`、规范化内容指纹及栖历生日/纪念日/倒数日标题后缀别名自动合并；优先保留高优先级来源并补齐空字段，记录 `mergedSources`。若同 UID 同开始时间但内容不同，则不静默合并并标记内容差异。
4. 第三层（跨来源近似提醒）：同名、同 `allDay` 且开始时间相差 ≤15 分钟但内容不同的日程不静默合并，仅标记 `possibleDuplicate` 供人工核对。

栖历连接失败或离线时，手机端副本（`phone_qili_local` / `phone_qili_dav`）自动保留可见作为回退；用户亦可在日历页按来源筛选或隐藏特定日历。全天事件以 UTC 日期和排他结束边界解释。

## 4. 专用二进制载荷子规范 (Sub-Payload Specifications)

### 4.1 文件传输分块 (`FILE_CHUNK`, `0x0033`)
- **默认分块大小**：当前发送端默认使用 **2MiB (2,097,152 Bytes)**；协议最大 payload
  为 16MiB，因此实现不得发送超过该上限的单帧。接收端必须按 payload length 接收，兼容
  旧客户端的 64KiB、512KiB 等更小分块。
- **28 字节二进制子头**：
  ```text
  TransferId (16B UUID) + ChunkIndex (4B uint32) + Offset (8B int64) + ChunkData (0~2MiB default)
  ```
- 发送端可以使用有界 read-ahead，但不得因为网络慢而无限制缓存文件数据；当前 Windows 和
  Android 原生发送端使用 3 个 2MiB 缓冲块。

### 4.2 无线遥控事件 (`REMOTE_INPUT`, `0x0050`)
- **16 字节定长事件**：
  ```text
  ActionType (1B) + Button/Key (1B) + Flags (2B uint16) + DeltaX (4B int32) + DeltaY (4B int32) + Wheel/Timestamp (4B int32)
  ```
- 若 `ActionType == 0x12` (TextInput)，则在 16 字节定长头后直接追加 UTF-8 变长文本流。
- **ActionType**：`0x01` 鼠标相对移动，`0x02/0x03` 鼠标按下/抬起，`0x04/0x05` 单击/双击，`0x06` 滚轮，`0x10/0x11` 键按下/抬起，`0x12` 文本输入；`0x20/0x21` 请求开始/停止控制，`0x22/0x23/0x24` 允许/拒绝/结束控制，`0x25` 保活，`0x30` 控制探测。
- 手机先发送 `0x30` 探测。Windows 检查远控开关、连接状态为 `Connected`、对端声明为 Android 且设备 ID 在本机信任库中。Windows 同时只接受一个活动手机控制会话；停止、断线、关闭远控或切换加密模式都会结束控制并释放按键。
- Windows 默认要求加密。用户可在 Windows“手机远控电脑”设置中关闭“加密远控指令”；此时探测会直接收到 `0x22`，后续 `REMOTE_INPUT` 指令以明文传输。仅在用户明确关闭加密且可信局域网使用时接受。此模式下 `0x22/0x23/0x24` 的 `Flags` bit0=支持键盘按键、bit1=当前未加密；启用加密时 bit0=支持键盘按键，bit1=0。加密状态改变会终止现有会话，手机需重新连接。
- 设备 ID 和平台由对端自报，信任库和 `Connected` 状态不能证明密码学身份。明文模式不提供机密性或消息认证，请勿在不可信网络中使用或输入密码、敏感文本。`0x10/0x11` 使用 Windows 虚拟键码（8–254）；具体应用、权限和游戏反作弊策略仍可能拒绝合成输入。
- `TextInput` 最多允许 4096 个 Unicode 字符（Windows UTF-16 最多 8192 个代码单元）；超限或超过 16 KiB UTF-8 文本载荷的输入必须拒绝。

### 4.3 视频流数据包 (`SCREEN_STREAM`, `0x0060`)
- **20 字节流式子帧头**：
  ```text
  Subtype (1B) + Flags (1B) + StreamId (2B uint16) + SequenceNumber (4B uint32) + PayloadLength (4B uint32) + TimestampUs (8B uint64 PTS)
  ```
- 视频数据载荷为标准 H.264 Annex-B 裸 NALU（附带 `0x00000001` 或 `0x000001` 起始码）。

### 4.2.1 认证加密远控输入（游戏控制扩展，双端需同时更新）

当 Windows 加密开关开启时，`REMOTE_INPUT` (0x0050) 仅用于公开挑战交换，不接受明文控制事件。手机发送16字节、首字节0x30的探测；Windows每次请求生成新的32字节随机挑战，回复48字节、首字节0x31、挑战位于偏移16。重新请求将结束该连接原控制上下文。该挑战不含主密钥。加密开关关闭时跳过挑战，仅对已信任且连接中的 Android 设备接受明文远控。

Windows设置页生成32字节随机控制密钥（HRC1-加Base64），使用当前系统用户的数据保护API加密保存。手机仅在检测到 Windows 要求加密时请求输入密钥；用户可选择将其保存到 Android Keystore 加密保护，或不保存。不得将主密钥通过未加密业务通道自动交换。原设备自报ID/信任列表仅为额外授权条件，不能替代密钥认证。

SECURE_REMOTE_INPUT (0x0051) 载荷为：版本1:uint8、序号:uint64BE、密文、GCM标签16字节。双方使用 HKDF-SHA256（输出32字节、salt为挑战、info为UTF8 `HingeRemoteInput/v1/client` 或 `HingeRemoteInput/v1/server`）派生方向密钥。AES-256-GCM nonce是4字节0加8字节序号，AAD是载荷前9字节加32字节挑战。序号从1开始单调递增；标签错误、重放、错误方向、旧会话均拒绝，失败帧不得推进接收序号。

解密后的内容仍为16字节RemoteInputEvent及可选文本。加密会话中的 ControlStart/Accepted/Denied/Ended 等状态必须通过 `0x0051` 传输，Accepted flags bit0=支持键盘按键。明文模式用 `0x0050` 返回这些状态，并设置 flags bit1 表示未加密。`0x25` 每500ms保活；Windows超过3秒无有效输入/保活（每1秒检查）结束控制并释放所有持有的键鼠状态。停止、断线、关闭远控、模式切换或密钥轮换也释放。加密模式失败时客户端不得回退明文；其他文件/业务通道不属于此加密范围。

### 4.2.2 游戏布局同步 (`GAME_PROFILE_SYNC`, `0x0083`)

仅允许已连接且位于双方信任库中的 Windows/Android 对端使用。Windows 发送 `{"version":1,"action":"get"}` 读取 Android 本机 `game-controls/presets.json`；Android 以 `action=data` 返回完整布局文档。Windows 编辑后发送 `action=set` 与 `document`，Android 必须先完整验证版本、预设/控件数量、坐标、比例、形状、圆角、键位及 1MiB 上限，再用现有原子文件保存，成功后回 `action=ack`；校验或保存失败不得替换旧文件。Android 收到远端更新时通知已打开的游戏模式重载布局。

控件的 `shape` 和 `cornerRadius` 是可选字段，缺少时按 `auto` 与 `0.12` 处理，不改变旧布局文件的读取方式。`shape` 可为 `auto`、`circle`、`rounded` 或 `rect`：`auto` 沿用原客户端外观规则；`circle` 与摇杆始终保持正圆并锁定 1:1；`rounded` 按短边长度乘以 `cornerRadius` 计算圆角；`rect` 使用直角。`cornerRadius` 是 0 到 0.5 的短边比例，仅对 `rounded` 生效。Android 读取未知形状时回退到 `auto`；Windows 保存前拒绝未知形状和值域越界，避免静默写入无效布局。旧客户端可能忽略新增字段，因此编辑新形状后请同时更新两端。

该配置帧走现有 Hinge 会话，默认局域网通道没有载荷加密；只同步受信任手机上的游戏布局，不用于传递密钥或敏感数据。

## Desktop media and authenticated input (0x0084 / HDV1)

### User-hosted desktop service, private routes and LAN wake-up

Android 3.10.0 and Windows 3.3.0 support a dedicated desktop rendezvous using one user-owned Worker with one SQLite Durable Object. The computer and phone both make outbound WSS connections. On a mutually authenticated LAN desktop session the phone requests `desktopRelay:true` in hello. A trusted phone receives `desktopRelay:{host,key}` in ready when sharing is enabled. An explicit null removes the synchronized configuration. A missing field from an older server leaves it untouched. Only the phone credential is synchronized. Windows protects both keys under the current OS user. Android encrypts the entry with a Keystore key and binds it to the device ID and the desktop certificate pin.

The Windows host waits on `/v1/host`. After explicit confirmation Android connects to `/v1/phone` on the same dedicated workers.dev hostname. Each supplies its separate 256-bit credential as a Bearer header. Only one pair is admitted. Responses include HTTP 401 for invalid credentials, 409 for an occupied slot and 503 for a missing host. After a short delay the phone may retry a busy or offline handshake once. The service sends each endpoint a text `ready` when matched. Binary messages carry 1–65,536 bytes of the inner desktop TLS stream. After writing at least 131,072 additional bytes to its local TLS socket, the phone sends a text acknowledgement `ack:<cumulative decimal bytes>`. The host limits outstanding data to 1 MiB. A pair ends when either side leaves. The host reconnects to await a new explicitly initiated session. The Worker accepts no forwarding targets and stores no desktop payloads.

Both external routes use `tunnel:true` in hello and ready. The user-hosted service also requires `desktopRelay:true` in both messages. The optional manual private route uses a separate TCP 52839 listener for private IPv4 or loopback connectors and binds the phone socket to the selected VPN. All routes share one exclusive viewer with the dynamic LAN listener. Both external routes require previously pinned certificates. The server rechecks device trust, rejects first pairing and re-verification, and stops forwarding on revocation. Neither external route uses the ordinary workspace connection, discovery or describe. The `dataSaver` profile targets 1280 px, 30 FPS and 2 Mbps.

On a LAN desktop session the phone can request `wakeOnLan:true`. With control and system actions granted, ready may include `wakeOnLan` with `mac`, `address` and `prefixLength` for the same-subnet physical Ethernet interface. Missing or null values leave the saved target unchanged. MAC addresses are excluded from discovery and the tunnel. Offline wake-up sends the standard 102-byte magic packet over UDP port 9 to the selected physical subnet broadcast.

### LAN desktop session

`0x0084 DesktopControl` carries bounded JSON only: `describe` with an opaque requestId, and `description` with version 1, enabled, port, name and matching requestId. The media peer connects to the existing Hinge connection's remote address, never a host supplied in this JSON. A disabled Windows desktop-sharing switch does not open a listener.

The dedicated listener uses TLS 1.2/1.3 with a client certificate. Before any image or input, an unknown peer requires both local confirmation and a matching displayed 64-bit code derived from role-ordered server/client certificate fingerprints. Confirmed certificate pins persist; a changed pinned client/server identity fails closed. `verifyIdentity:true` in hello forces confirmation when the client lost its server pin. Existing Hinge trust/connected state remains an additional authorization condition, not cryptographic identity proof.

TLS control JSON uses a 4-byte big-endian length then UTF-8 JSON, 2..8192 bytes, depth <=8. Hello contains version, deviceId, name and optional verifyIdentity. Server replies verify/code then waits for confirm and local approval, or directly ready for matching pins. Ready includes `canControl`; false permits video viewing only. Pairing is bounded to 60 seconds; TLS handshake 10 seconds. A new handshake is required on reconnection.

After ready, server-to-client HDV1 media uses the 32-byte DesktopVideoProtocol header and a bounded complete Annex B access unit. Client-to-server messages remain framed JSON: keepAlive (every second), stop, or input with Base64 `data` containing the existing RemoteInputEvent bytes (16..4096 bytes). Native input writers are bounded to 128 queued events; overload closes the connection and releases held inputs rather than dropping key releases. Large text is split at UTF-8 character boundaries into <=4000-byte text chunks. Video bytes and input never enter the ordinary file-transfer queue.

Desktop input is protected by this mutual TLS channel and uses an exclusive RemoteInputManager authenticated transport lease, even if the legacy optional AES control key was never configured. The legacy 0x0050/0x0051 independent touchpad/game protocol stays compatible. Desktop input never silently falls back to those channels. Disabling control, transport loss, stop, lease expiry, or disposal releases held keys/buttons. RemoteInputManager retains the existing 3-second input/keepAlive watchdog; desktop viewer heartbeat timeout is 5 seconds.

## HDV1 idle heartbeat extension

A client advertises `mediaHeartbeat:true` in its TLS hello. Ready echoes whether it is enabled. Only negotiated streams emit HDV1 flag `0x04` (Heartbeat): exactly one zero payload byte, no configuration/keyframe flags, valid even dimensions, PTS ignored. The media writer assigns one increasing sequence across video and heartbeats. A heartbeat is sent after one second without a frame; it does not configure/decode video or increment video frame statistics. Older clients that omit this capability keep the old frame-only stream.

Negotiated Android reads use a 6500ms socket-read timeout. A static desktop can therefore remain connected without fake encoded frames, while a dead downlink times out. Each server packet write is bounded to two seconds; prolonged backpressure closes the session and releases input rather than accumulating old video. Source iterator cancellation is awaited before disposal so a pending native pipe read cannot race disposal. The native encoder also limits in-flight inputs to three and detects three seconds without output while inputs remain pending; a truly static capture with no pending input does not trigger that encoder watchdog.

## HDV1 quality profiles, system audio and timing probe

The optional hello `profile` selects `host`, `clear`, `balanced` or `smooth` for this viewer. Missing and unknown values use the saved host settings. Ready advertises `qualityProfiles` and returns `profile`, `framesPerSecond`, `longestEdge` and `bitrate` for the selected profile. The host resolves the same saved monitor for capture and input. Profile changes reconnect the desktop viewer and leave the host settings and ordinary Hinge session intact.

Ready advertises `audioAvailable` when the host explicitly allows desktop system audio. A client opts in with `audio:true`. Only a session with both permissions receives `audio:true` and PCM packets. Codec `3` carries little-endian PCM16 at 48 kHz, stereo interleaved. Dimensions are `2 × 2`. Audio data has flags `0` and 4..3840 payload bytes in multiples of four. A single zero byte with flag `0x01` reports audio capture unavailable, allowing video to continue. Data PTS shares the host monotonic media timeline in microseconds. Optional audio counts toward the media write deadline and stays outside video frame and video bitrate statistics.

`timingProbe:true` is negotiated with `mediaHeartbeat:true`. After negotiation the client may include a positive local monotonic millisecond `probeTimeMs` in `keepAlive`. The host echoes it in the HDV1 time field with flag `0x08` and one zero payload byte. The writer retains at most one queued probe. Android computes elapsed time on the same clock and excludes the echo from video and audio statistics. The result includes session processing and transport queuing. Older peers ignore the optional fields and receive only media they negotiated.

## Desktop game relative-pointer capability

A current server adds `relativeMouse:true` to its authenticated TLS ready message when control is granted. Absence/false disables the Android desktop game overlay; older viewers ignore the additive field. No extra control socket or plaintext fallback is created.

For MouseMove only, RemoteInputEvent flag `0x0004` requests game relative movement. The authenticated desktop lease dispatches it to MoveRelativeMouse with the same bounded deltas and ownership checks. Ordinary desktop moves continue to position within the selected monitor; game relative movement intentionally does not clamp the camera at screen edges. The scoped Windows injector still checks that the selected display exists and its bounds have not changed. Click/scroll placement and key/button release retain the desktop safety rules. Legacy standalone touchpad/game movement remains relative and compatible. This input flag is unrelated to HDV1 media heartbeat flag 0x04.

Android uses the existing sender, presets and multitouch state for the transparent game overlay over the live texture. Entry/exit preserves the media session; leaving, permission/capability loss and backgrounding release held controls. This uses normal Windows SendInput and does not bypass application integrity/anti-cheat restrictions.

### Desktop absolute touch input

The authenticated desktop TLS ready JSON may advertise `absoluteMouse: true`. Only after this capability is received may a client send MouseMove with flags exactly `0x0008` and DeltaX/DeltaY in 0..65535, describing the selected monitor (not the entire virtual desktop). The desktop lease rejects out-of-range coordinates and mixed relative/absolute flags. Ordinary LAN input does not accept this flag. Old servers omit the capability; clients retain pointer mode. Existing relative game input flag 0x0004 is unchanged. The client inverse-maps the visible video rectangle through local zoom/pan and rejects letterbox touches. This is mouse emulation, not native Windows multi-touch injection.
