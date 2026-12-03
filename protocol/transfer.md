# 文件与数据传输协议 (Transfer Specification v0.1)

## 1. 文件传输协议流
`	ext
Sender                     Receiver
  |                            |
  |--- FILE_OFFER (meta) ----->| (Check free space, permissions)
  |<-- FILE_ACCEPT (offset) ---| (Resume from offset if partial exists)
  |                            |
  |=== FILE_CHUNK (stream) ===>| (Write chunk to disk, flush)
  |                            |
  |--- FILE_COMPLETE --------->| (Verify SHA-256)
  |<-- FILE_SAVE_RESULT ------| (When negotiated, report saved or failed)
`

## 2. 内存与分块规范
- 文件按块读取。当前 LAN 发送端优先使用 32 MiB 分块，受对端声明的帧大小上限约束，并兼容旧版较小分块。
- 接收端采用 .part 临时文件，完整性校验通过后原子重命名。
- 支持接收确认的会话使用 [保存结果](protocol.md#321-文件流式校验能力)。控制探测应容许同一连接上的文件块持续到达。
