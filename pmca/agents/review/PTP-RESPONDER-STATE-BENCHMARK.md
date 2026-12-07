# PMCA Responder 状态机对标调研 —— SMB / MTP 参考实现映射与 PTP 会话层补强方向

- 状态: Observation
- 优先级: P1
- 创建: 2026-12-07
- 基准: state/ MVI 框架落地后（`pmca/src/main/java/io/github/fotlab/pmca/state/**` 已存在）
- 关联: [`LIFECYCLE-STATE-AUDIT.md`](LIFECYCLE-STATE-AUDIT.md)（A1–A12）、[`../design/state-management.md`](../design/state-management.md)
- 范围: 仅 pmca。主程序（fotlab app）的同类审计已另落到 `rules/REVIEW/detail/CAMERA-CONNCT-000002.md`，与本文件互为对照。

## 背景

以"与市面文件服务器（SMB、MTP/PTP 实现相比）状态设计是否合理"为问题做了外部对标调研，并把结论映射到 pmca 现状。pmca 的特殊性必须先说清：**pmca 是 PTP/IP responder**（手机伪装 PTP/IP 设备，Sony ILCE-7M1/7M2 作为 initiator 主动推图），因此最对口的参考不是 SMB 客户端，而是 **MTP responder 实现**；SMB 的 Connection→Session→Tree 三级显式状态模型是第二参照。

## 对标对象与要点

### 1. mtp-rs（Rust MTP 库，docs/architecture.md）

- **分层硬约束**：`mtp → ptp → transport`，依赖单向、禁止环回；`MtpBackend` trait 做 usb/wpd/mock 可替换 seam（可注入 mock 做测试）。
- **会话串行化**：`PtpSession { transport, transaction_id: AtomicU32, lock: AsyncMutex }` —— 协议级"同一时刻只有一个事务"。
- **流式传输 + 显式中途取消**：下载返回 `Stream<Item = Chunk>`；`cancel_transfer()` 发 USB cancel request 后**排干管道（drain pipes）**，会话保持健康可继续后续操作；"drop 而不 cancel 会污染会话"是 debug_assert 捕获的硬错误。取消语义 = 唯一对口 A2（CANCEL 死路）的参考实现。
- **ID newtype**：`ObjectHandle(u32)`/`StorageId(u32)` 包裹裸整数，编译期防混用。
- **Storage 一等公民**：操作挂在 Storage 上（`storage.list_objects()`）而非 Device，防 StorageID 错配。

### 2. Microsoft《Inside MTP Responder》（Windows CE 参考栈）

- Transport → **Router**（command lookup table 路由）→ **Dispatcher** → **Command Handler** 四层；数据相（input data phase）由 dispatcher 单独路由给 handler。
- 对应 pmca 现状：`PtpIpServer.ConnectionHandler`（transport+router 混体）→ `PtpCommandHandler`（handler）—— 缺的正是 Router/Dispatcher 的**分相分派**：CANCEL 属控制相、GetObject 属数据相，现在挤在一个单线程串行循环里，这正是 A2 的结构根因。

### 3. Atmosphere Haze（MTP responder，Nintendo Switch homebrew）

- 对象数据库生命周期绑死会话：`OpenSession` 初始化对象 DB，`CloseSession` 一次性重置堆——与 pmca `OpenSession → catalog.build() 重建整棵 DCIM 树` 的语义一致，pmca 此处设计是对的。
- `GetPartialObject64`/`SendPartialObject` 按 `FsBufferSize` 分块直读直写——对应 pmca `DataPhaseSender` 的分块发送。

### 4. SMB（smbj 类客户端）

- **Connection → Session → Tree Connect 三级显式状态**，每级可独立失效与恢复，上层对底层重连无感。pmca 的五轴相位（service/wifi/ptp/mdns/apo）已具备同级清晰度，但 PTP **会话内部**没有轴。

## 映射到 pmca 现状（落地后）

`state/` 已落地并消解 A3/A7/A9，五轴相位 + 纯 reducer + Effect 分离符合 P1–P5 原则，与 MTP responder 的 Router/Dispatcher 分层精神一致。**尚未被状态机覆盖的是 PTP 会话/事务内部状态**，对应审计遗留 A1/A2：

| 隐式状态（现在） | 位置 | 参考实现的做法 |
| --- | --- | --- |
| `PtpCommandHandler.sessionOpen/currentSessionId` | 会话相位， reducer 看不见 | SMB：Session 是显式状态级；Haze：绑定 OpenSession 生命周期 |
| `activeDataSender/activeTid`（volatile） | 事务进行中标志 | mtp-rs：事务是显式状态机 + cancel 排干管道 |
| `ServerSocket ss`（serveForever 局部变量） | 监听资源 | 设计文档 P5：应为实现 `Resource` 的显式资源（A1） |
| CANCEL 只能由命令循环读包 | 控制相/数据相不分 | MS MTP Responder：Router 分相分派（A2 结构根因） |

## 建议（下一轮 pmca 优化范围，按优先序）

1. **R1（A2 修复，协议正确性）**：命令循环分相 —— 数据相传输期间由独立读路径（或传输间隙探读）接住 CANCEL，转成 `BridgeEvent.PTP_TXN_CANCEL` 进 reducer；CANCEL 到达时按 `tid` 匹配丢弃过期取消，杜绝"传输结束后 CANCEL 被当下一条包读出"的协议流错位（mtp-rs 语义：cancel 后排干、会话保健康）。
2. **R2（A1 修复，资源显式化）**：`PtpIpServer` 实现 `Resource`，`ServerSocket` 提为字段、`stop()` = close + interrupt；注册进 `LifecycleScope` 由 SERVICE_STOP 效果逆序释放；客户端 socket 集合同样纳管。
3. **R3（状态显式化）**：BridgeState 增加会话/事务轴或字段——`PtpSessionPhase{CLOSED, OPEN(sessionId)}` 与 `activeTid/streaming`（或独立 PTP 子状态对象），使 OpenSession/CloseSession/事务开始/结束全部成为 reducer 可见事件，消除 `PtpCommandHandler` 内的隐式布尔；opcode 门禁（SESSION_NOT_OPEN）由 reducer 相位守卫表达，而不是 handler 内 if。
4. **R4（目录缓存生命周期）**：`PtpObjectCatalog` 的重建时机保持绑死 OpenSession（Haze 同款语义），但把"catalog 已构建"并入 R3 的会话相位，避免 handler 持第二个隐式标志。
5. **R5（不做）**：SMB 的 Connection→Session→Tree 三级恢复（自动重连、上层无感）不适用于 pmca——responder 侧没有"恢复"概念，相机断开即会话终结；不引入。

## Change History

- 2026-12-07: 初版。基于 mtp-rs 架构文档、Microsoft Inside MTP Responder、Haze responder、SMB 客户端四级对标，映射到 state/ MVI 框架落地后的 pmca 现状；给出 A1/A2 的结构级修法方向（R1–R5），划定下轮 pmca 优化范围。
- 2026-12-07: R1/R2 已由并行会话落地（`PtpIpServer` 显式 Resource + reader/worker 双线程）。R3 本轮落地：会话/事务轴进 `BridgeState`，handler 隐式布尔全部移除，事务并发回 `DEVICE_BUSY`，意外断连释放会话槽（`releaseSessionIfOwner`）；落地明细见 `../design/state-management.md` Change History。R4（catalog 重建绑死 OpenSession）保持现状已满足；R5 不做。
