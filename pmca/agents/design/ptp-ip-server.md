# PTP/IP Server 模块详细设计

> 协议参考: CIPA DC-X005 (PTP/IP), ISO/PIMA 15740 (PTP)
> 主 app 参考: `app/src/main/kotlin/io/github/fotlab/fotlab/feature/camera/protocol/` 下的 client 实现

---

## 1. 核心组件

```
ptp/
├── PtpIpServer.kt          ← TCP 监听 + 连接调度
├── PtpSessionManager.kt    ← Session 生命周期 (open/close/状态)
├── PtpCommandHandler.kt    ← opcode 分发 + 标准指令实现
├── PtpTransaction.kt       ← 单次 transaction (cmd → resp → data phase)
├── PtpObjectCatalog.kt     ← ObjectHandle ↔ DcimFile 映射
├── PtpDeviceInfo.kt        ← 静态设备能力描述
├── PtpStorageInfo.kt        ← 存储描述 (单一 DCIM 存储)
├── responses/
│   └── PtpResponses.kt     ← 所有标准 response code + 构造器
├── framing/
│   └── PtpIpFraming.kt     ← IP header + START_DATA/DATA/END_DATA 序列化
└── opcodes/
    └── PtpStd.kt           ← 标准 opcode 常量 (复制自主 app)
```

---

## 2. PTP/IP 连接生命周期

```
                        TCP 三次握手 (命令/数据通道, port 15740)
                             │
                             ▼
                    [TCP Socket Established]
                             │
              ┌──────────────┴──────────────┐
              │ Init Command Request (type 1) │
              └──────────────┬──────────────┘
                             │
                    Init Command Ack (type 2)
                    (设备回 Connection Number
                     + GUID + name + UINT32 版本)
                             │
                             ▼
                    TCP 第二次握手 (事件通道, 同 port 15740)
                             │
              ┌──────────────┴──────────────┐
              │ Init Event Request (type 3)  │  ← 携带上面拿到的
              │  payload = Connection Number │    Connection Number
              └──────────────┬──────────────┘
                             │
                    Init Event Ack (type 4, 8 字节无 payload)
                    （无法关联 Connection Number → Init Fail）
                             │
              ┌──────────────┴──────────────┐
              ▼                             ▼
        Transaction Loop              Event Loop
        (command → data →             (设备推 event；
         response)                     ​客户端 probe → 回 PONG)
```

---

## 3. CIPA DC-X005 Init 消息格式

所有报文头都是 **8 字节**：`Packet Length (UINT32) | Packet Type (UINT32)`。
init 报文**没有** TransactionID 字段；第三、第四个 UINT32 属于各自的结构体（Connection Number / DataPhaseInfo），不要和历史版文档里的 "TransactionID=0" 混淆。

### 3.1 Init Command Request (客户端 → 设备, 变长)

| Offset | Size | Field |
|--------|------|-------|
| 0 | 4 | Packet Length |
| 4 | 4 | Packet Type = 0x00000001 |
| 8 | 16 | Initiator GUID |
| 24 | n | Initiator Friendly Name (UTF-16LE, NULL 结尾, 含结尾 ≤ 40 字节) |
| 24+n | 4 | Initiator Protocol Version = 0x00010000 (UINT32) |

### 3.2 Init Command Ack (设备 → 客户端, 变长)

| Offset | Size | Field |
|--------|------|-------|
| 0 | 4 | Packet Length |
| 4 | 4 | Packet Type = 0x00000002 |
| 8 | 4 | Connection Number (UINT32, 响应端分配, 关联同一会话的多条 TCP 连接) |
| 12 | 16 | Responder GUID |
| 28 | n | Responder Friendly Name (UTF-16LE, NULL 结尾, 含结尾 ≤ 40 字节) |
| 28+n | 4 | Responder Protocol Version = 0x00010000 (UINT32) |

我们的设备名: `"FotLab PMCA Bridge"` (18 chars → 36 字节 + `00 00` = 38 字节)。
**注意**: 版本字段是 UINT32、且位于 name 之后 —— 旧版本写成了 UINT16 `0x0100` 并且放在 name 之前，导致客户端解析出 connection number = 0、GUID/名字整体错位。

### 3.3 Init Event Request (客户端 → 设备, 事件连接)

| Offset | Size | Field |
|--------|------|-------|
| 0 | 4 | Packet Length = 12 |
| 4 | 4 | Packet Type = 0x00000004 |
| 8 | 4 | Connection Number (来自 Init Command Ack) |

设备必须回 **Init Event Ack (type 0x00000005, 仅 8 字节头，无 payload)**；无法关联该 Connection Number 时回 Init Fail。
缺少这个响应，标准客户端（包括我们的 fotlab app）会判定 PTP/IP 建立失败并关闭命令通道。

---

## 4. Packet Type 枚举 (CIPA DC-X005 §2.3)

```kotlin
enum class PtpIpType(val value: Int) {
    // init 阶段
    INIT_COMMAND_REQUEST(0x00000001),
    INIT_COMMAND_ACK(0x00000002),
    INIT_EVENT_REQUEST(0x00000003),
    INIT_EVENT_ACK(0x00000004),
    INIT_FAIL(0x00000005),
    // 事务阶段
    COMMAND_REQUEST(0x00000006),
    COMMAND_RESPONSE(0x00000007),
    EVENT(0x00000008),
    START_DATA(0x00000009),     // 旧版误写成 0x00000100
    DATA(0x0000000A),           // 旧版误写成 0x00000101
    CANCEL(0x0000000B),
    END_DATA(0x0000000C),       // 旧版误写成 0x00000102
    PROBE_REQUEST(0x0000000D),
    PROBE_RESPONSE(0x0000000E),
}
```

> 这些值是**连续的 1..14**。写成 0x100/0x101/0x102 会让标准客户端把整个数据阶段当成未知包丢弃。

## 5. COMMAND_REQUEST / COMMAND_RESPONSE 布局

### 5.1 COMMAND_REQUEST (客户端 → 设备)

8 字节头之后，payload 顺序是 **DataPhaseInfo 在最前**，不是 TransactionID：

| Offset (payload) | Size | Field |
|---|---|---|
| 0 | 4 | DataPhaseInfo (UINT32) |
| 4 | 2 | Operation Code (UINT16) |
| 6 | 4 | TransactionID (UINT32) |
| 10 | 4×N | Parameter 1..5 |

`DataPhaseInfo` (§2.3.6)：
- `0x00000001` — 无数据阶段 **或** data-IN（设备 → 客户端）
- `0x00000002` — data-OUT（客户端 → 设备），后面必须跟 Start Data Packet

> 旧实现把 offset 0 当 TransactionID、把真实 tid 的低 16 位当 "HasDataPhaseFlag"，于是 tid=1 的第一条事务被误判成 data-out，直接回 0x2005。响应里的 TransactionID 也因此回错，客户端会丢弃该响应并等到超时。

### 5.2 COMMAND_RESPONSE (设备 → 客户端)

| Offset (payload) | Size | Field |
|---|---|---|
| 0 | 2 | Response Code (UINT16) |
| 2 | 4 | TransactionID (UINT32, 必须原样回显客户端 tid) |
| 6 | 4×N | Response Parameter 1..N |

### 5.3 通用 8 字节头

```kotlin
data class PtpIpHeader(
    val length: Int,   // 含 header 的整包长度
    val type: Int,
)
```
写入按 little-endian。

---

## 6. Transaction 状态机

```kotlin
enum class TransactionPhase {
    IDLE,       // 等待 command
    COMMAND_IN, // 收到 command
    RESP_OUT,   // 发送 response
    DATA_IN,    // START_DATA 发出去, 等 client 发 DATA (GET 方向)
    DATA_OUT,   // 收 START_DATA, 发 DATA 给 client (SEND 方向)
    COMPLETE,   // 完成, 回到 IDLE
}
```

### 6.1 读方向 (GetObject — 设备 → 客户端)

数据阶段在 **response 之前**：START_DATA → DATA* → END_DATA，最后才是 Operation Response（响应码在 response 包里，END_DATA **不带**状态码）。

```
Client                         Server
  │                               │
  │── COMMAND (opcode=0x1009)──▶ │   payload: DataPhaseInfo=1, opcode, tid, params
  │                               │
  │◀── START_DATA (type 9, N)──── │  // server 告知要发 N 字节
  │◀── DATA (type 10, chunk 1)─── │
  │   ...                         │
  │◀── END_DATA (type 12, last)── │
  │◀── RESPONSE (0x2001 OK)────── │  // 事务结束
```

### 6.2 写方向 (SendObject — 客户端 → 设备, 我们不支持)

统一返回 `OPERATION_NOT_SUPPORTED (0x2005)`。

---

## 7. 标准 Opcode 实现清单

### 7.1 GetDeviceInfo (0x1001) — R → I

返回设备静态描述:

```kotlin
data class DeviceInfo(
    val standardVersion: Int = 0x0102,       // PTP v1.2
    val vendorExtensionId: Long = 0x00000000, // 无厂商扩展
    val vendorExtensionVersion: Int = 0x0000,
    val vendorExtensionDesc: String = "",
    val functionalMode: Int = 0x0000,         // 0 = 标准模式
    val operationsSupported: List<Int>,      // 支持的 opcode 列表
    val eventsSupported: List<Int>,           // 支持的 event 列表
    val devicePropertiesSupported: List<Int>,  // 支持的 device property 列表
    val captureFormats: List<Int>,            // 支持的 capture format (空, 不支持 capture)
    val imageFormats: List<Int>,              // 支持的 object format
    val manufacturer: String = "FotLab",
    val model: String = "PMCA Bridge",
    val deviceVersion: String = "1.0.0",
    val serialNumber: String,
)
```

Supported operations (我们实现的标准 opcode):
- `0x1001` GetDeviceInfo
- `0x1002` OpenSession
- `0x1003` CloseSession
- `0x1004` GetStorageIDs
- `0x1005` GetStorageInfo
- `0x1006` GetNumObjects
- `0x1007` GetObjectHandles
- `0x1008` GetObjectInfo
- `0x1009` GetObject
- `0x100A` GetThumb (可选)
- `0x101B` GetPartialObject (可选)

Vendor opcodes → **不列入** supported list。

### 7.2 OpenSession (0x1002) — I → R

接收 1 个参数: `sessionIdHint` (Int32)。忽略 hint，我们分配自己的 sessionId (从 1 开始递增，不重复)。

- 若已有 session 打开 → 返回 `SESSION_NOT_OPEN (0x2003)` **不**，返回 OK 覆盖?
  按 PIMA 15740 §9.1.2: OpenSession 在已打开的情况下返回 OK 并开始新 session，旧 session 关闭。
- 分配 sessionId → 注册到 `PtpSessionManager`

### 7.3 CloseSession (0x1003) — I → R

无参数。关闭当前 session，清理状态。

### 7.4 GetStorageIDs (0x1004) — R → I

返回单一存储:

```kotlin
data class StorageList(
    val storageCount: Int = 1,
    val storageIds: List<Long> = listOf(0x00010001L) // StorageID, 低 2 字节 = PhysicalStorage 1, 高 2 字节 = LogicalStorage 1
)
```

### 7.5 GetStorageInfo (0x1005) — R → I

参数: `storageId`。返回:

```kotlin
data class StorageInfo(
    val storageId: Long,
    val storageType: Int = 0x0002,      // Removable (可移动存储, 相机 SD 卡)
    val filesystemType: Int = 0x0001,   // Hierarchical (层级)
    val accessCapability: Int = 0x0001, // ReadOnly (只读)
    val maxCapacity: Long,               // 总容量字节数
    val freeSpace: Long,                 // 剩余空间字节数
    val freeSpaceInObjects: Long = 0xFFFFFFFFL, // 未知
    val storageDescription: String,      // "SD Card DCIM"
    val volumeLabel: String,             // "FotLabDCIM"
)
```

### 7.6 GetNumObjects (0x1006) — R → I

参数: `storageId`, `objectFormatCode` (Int32, 0 = 全部), `parentObjectHandle` (Int32, 0xFFFFFFFF = 根目录)。

返回该目录下的对象数量。

### 7.7 GetObjectHandles (0x1007) — R → I

参数: 同 GetNumObjects。

返回 `[Int32 count] [Int32 handle_1] [Int32 handle_2] ...`

### 7.8 GetObjectInfo (0x1008) — R → I

参数: `objectHandle`。

返回 ObjectInfo dataset:

```kotlin
data class ObjectInfo(
    val storageId: Long,
    val objectFormat: Int,              // ObjectFormatCode (0x3801 = JPEG, 0x3000 = Undefined)
    val objectProtectionStatus: Int = 0x0000, // No protection
    val objectSize: Long,
    val thumbnailFormat: Int = 0x0000, // 不支持 thumb
    val thumbnailSize: Int = 0,
    val thumbnailHeight: Int = 0,
    val thumbnailWidth: Int = 0,
    val imageWidth: Int,
    val imageHeight: Int,
    val imageBitDepth: Int = 8,
    val parentObjectHandle: Int,
    val objectType: Int = 0x0000,       // 0 = Undefined, 可填 0x3001 = Generic File
    val objectFileName: String,         // UTF-16LE + null term
    val captureDate: String,            // YYYYMMDDTHHMMSS + null term
    val modificationDate: String,       // YYYYMMDDTHHMMSS + null term
    val keywords: String = "",          // null term
)
```

### 7.9 GetObject (0x1009) — I → R

参数: `objectHandle`。

```
Data 阶段 (先发数据):
  START_DATA : length=20 | 0x00000009 | transactionId | totalBytes (UINT64)
  DATA       : length=12+n | 0x0000000A | transactionId | payload
  END_DATA   : length=12+n | 0x0000000C | transactionId | payload (可为空)
然后:
  COMMAND_RESPONSE : length=14 | 0x00000007 | responseCode (UINT16) | transactionId
```

- 空对象（totalBytes = 0）也必须发一个空 END_DATA 收尾，否则客户端一直等数据。
- END_DATA 里**没有**响应码，状态只在最后的 COMMAND_RESPONSE 里。

Chunk 大小建议: 64KB (0x10000)。

### 7.10 GetPartialObject (0x101B) — 可选实现

参数: `objectHandle`, `offset`, `maxBytes`。

用于大文件分块读取。如果实现了，支持从指定偏移读取最多 N 字节。
否则返回 `OPERATION_NOT_SUPPORTED`。

---

## 8. ObjectHandle 分配策略

### 8.1 Handle 格式

```
Bit 31..16:  Reserved (0x0000)
Bit 15..0:   Sequential counter (1-based, 0 保留给 root)
```

Handle 0xFFFFFFFF = ParentObject sentinel (PARENT_ROOT)。
Handle 0x00000000 = Root directory。

### 8.2 Catalog 初始化

启动时扫描 DCIM 目录，为每个文件和目录分配 handle:

```kotlin
class PtpObjectCatalog {
    private val handleMap = mutableMapOf<Int, DcimEntry>()
    private val pathMap = mutableMapOf<String, Int>()
    private var nextHandle = 1
    
    fun register(entry: DcimEntry): Int {
        val handle = nextHandle++
        handleMap[handle] = entry
        pathMap[entry.path] = handle
        return handle
    }
    
    fun get(handle: Int): DcimEntry? = handleMap[handle]
    fun handleOf(path: String): Int? = pathMap[path]
    fun childrenOf(parentHandle: Int): List<Int> { ... }
}
```

### 8.3 Catalog 刷新

- 启动时同步扫描一次
- 可按定时 / 手动刷新
- PMCA 设备上文件系统变化少，无需实时监听

---

## 9. Session 管理

```kotlin
class PtpSession {
    val id: Int
    var active: Boolean = false
    val openedAt: Long = System.currentTimeMillis()
    val ipAddress: String
    var clientGuid: String? = null
    var clientName: String? = null
}

class PtpSessionManager {
    private val sessions = mutableMapOf<Int, PtpSession>()
    private var nextSessionId = 1
    
    fun open(clientIp: String): PtpSession { ... }
    fun close(id: Int) { ... }
    fun get(id: Int): PtpSession? = sessions[id]
    fun activeSessions(): List<PtpSession> = sessions.values.filter { it.active }
}
```

同一时刻允许多个 session (来自不同 TCP 连接)，或者限制为 1 个？
PIMA 15740 标准没禁止多 session，但实际相机通常限制。我们支持多 session。

---

## 10. ServerSocket 监听配置

| 项 | 值 | 说明 |
|----|----|------|
| 端口 | 15740 | PTP/IP 固定端口 |
| 绑定 | 0.0.0.0 | AP hotspot 下所有接口可达 |
| backlog | 50 | |
| 每连接线程 | 1 个 `ConnectionRunner` | accept 后独立线程，崩溃不影响监听 |
| TCP 选项 | `setKeepAlive(true)`、`setTcpNoDelay(true)`、`setSoTimeout(120000)` | DC-X005 §2.2.3.2 明确要求开 KeepAlive、关 Nagle |

`stop()` 关闭 ServerSocket 并中断所有存活连接（`clients` 集合逐个 close）。

---

## 11. Command → Response 分发

`PtpIpServer.dispatchCommand()` 只做"拆包 + 交给 handler"，语义判断全部落在
`PtpCommandHandler.handle()`，顺序固定：

| 顺序 | 判断 | 动作 |
|------|------|------|
| 1 | 该 tid 已被 CANCEL 提前取消 | `TRANSACTION_CANCELLED`，不执行 |
| 2 | `DataPhaseInfo` 不在 {1,2} | `GENERAL_ERROR` |
| 3 | `DataPhaseInfo == 2`（data-out） | `OPERATION_NOT_SUPPORTED` |
| 4 | OpenSession / CloseSession / GetDeviceInfo | 直接处理（会话门禁豁免） |
| 5 | 其它 opcode 且会话未 OPEN | `SESSION_NOT_OPEN` |
| 6 | 其它 opcode | `handleOp()` 分派；未知 → `OPERATION_NOT_SUPPORTED` |

```java
// 已实现的标准 opcode
switch (opcode) {
    case GET_DEVICE_INFO, OPEN_SESSION, CLOSE_SESSION,
         GET_STORAGE_IDS, GET_STORAGE_INFO, GET_NUM_OBJECTS,
         GET_OBJECT_HANDLES, GET_OBJECT_INFO, GET_OBJECT, GET_PARTIAL_OBJECT;
    default -> OPERATION_NOT_SUPPORTED;   // 含 GetThumb / SendObject / 厂商码
}
```

不支持的 opcode 一律 `0x2005`，不出现在 `OperationsSupported` 里 —— 声明与行为一致。

---

## 12. Event Socket 处理

事件连接是 **必需的**（DC-X005 §2.2.3.1）：客户端拿到 Init Command Ack 的
Connection Number 后立刻建第二条 TCP 连接并发送 Init Event Request。

服务器行为:

1. 读第一个包，`type == 0x00000003` → 取 payload 前 4 字节的 Connection Number；
2. 能在连接表里找到该 Connection Number → 回 **Init Event Ack（8 字节，无 payload）**；找不到 → 回 Init Fail（reason 1）；
   同一个 Connection Number 已经有事件连接在用时，第二条 Init Event Request 属于重复关联（§2.3.3，一个 PTP/IP 连接只对应一条事件连接），同样回 Init Fail（reason 1）；
3. 之后该 socket 常驻，只接受两类包:
   - `PROBE_REQUEST (13)` → 回 `PROBE_RESPONSE (14)`（不回会让客户端判定会话已死）；
   - `CANCEL (11)` → 取 payload 的 TransactionID，命中当前流式事务才中断，否则转交命令连接按 §2.7.1.3 处理；
   - 其它类型 → 协议违例，直接断开（不去猜语义）。
4. pmca 不主动推送 event；空闲是正常状态。
5. **通道联动**（§2.2.3.3 / §2.5）：命令连接与事件连接是同一 PTP/IP 连接的两条通道，
   任意一条断开即视为整条连接结束 —— 事件连接结束时命令连接一并关闭（`ConnectionRunner.shutdown()`）。

命令连接结束（TCP 断开）时要把 Connection Number 从连接表移除，客户端重连才能拿到新的号码。

---

## 13. 错误处理

| 错误场景 | 处理 |
|---------|------|
| 收到未实现的 opcode | 回 `OPERATION_NOT_SUPPORTED (0x2005)` |
| 参数不正确 (StorageID / ObjectHandle) | 回 `PARAMETER_NOT_SUPPORTED (0x2006)` 或 `INVALID_*`；StorageID 用 **0x2008**、ObjectHandle 用 0x2009、offset 越界用 `INVALID_PARAMETER (0x201D)` |
| `DataPhaseInfo == 2`（客户端要写数据） | 命令阶段直接回 `OPERATION_NOT_SUPPORTED (0x2005)`，不等 data phase；随后到达的 data 包按 §2.7.2.1 读掉丢弃 |
| `DataPhaseInfo` 不是 1 也不是 2 | 报文不合规，回 `GENERAL_ERROR (0x2002)`（不猜语义，保持连接可用） |
| COMMAND_REQUEST payload < 10 字节 | 无法确定 TransactionID，回不出响应 → 记日志并关闭连接 |
| 命令通道收到 COMMAND_REQUEST / CANCEL / PROBE / data 之外的包类型 | 协议违例，关闭连接（§2.3 包类型是闭集） |
| 事件通道收到 CANCEL / PROBE 之外的包类型 | 协议违例，关闭事件通道并连带关闭整条 PTP/IP 连接 |
| 首个包不是 init 包 | 记录日志后关闭该 TCP 连接 |
| Init Command Request payload < 22 字节（GUID+名字+版本） | 回 `INIT_FAIL`（reason 3 Unspecified），关闭该 TCP 连接 |
| Init Request/Ack 的 PTP/IP 主版本不是 1 | 回 `INIT_FAIL`（reason 1 Rejected Initiator），不假装支持 |
| Init Event Request 的 Connection Number 未知 / 已被占用 | 回 `INIT_FAIL`（reason 1） |
| 网络断开 / 任一通道结束 | catch IOException，关闭 session，清理状态，注销 Connection Number；两条通道一起收尾 |
| 并发问题 | 每次 TCP 连接独立 transaction loop；共享状态 (catalog) 需同步 |
| Catalog Miss | ObjectHandle 找不到 → `INVALID_OBJECT_HANDLE (0x2009)` |
| DCIM 不存在 | `STORE_NOT_AVAILABLE (0x2013)` |

---

## 14. 与主 app (fotlab) 代码共享

主 app 已有可直接复用的组件:

| 文件 | 路径 | 复用方式 |
|------|------|---------|
| `PtpStd.kt` | `app/.../protocol/opcode/PtpStd.kt` | 复制 / 抽 module |
| `PtpContainer.kt` | `app/.../protocol/PtpContainer.kt` | 复制 / 抽 module |
| `IpPacket.kt` | `app/.../protocol/IpPacket.kt` | 复制 / 抽 module |

建议步骤:
1. 创建 `ptp-protocol` 子 module，放纯数据类 + framing 代码
2. `app` 和 `pmca` 都依赖它
3. 如果不想建 module，pmca 直接复制文件 (文件量小，约 ~500 行)

---

## 15. 规范符合性对照 (CIPA DC-X005 + PIMA 15740)

原则：**功能可以少，行为必须准**。不支持的能力一律用标准响应码明确拒绝
（`OPERATION_NOT_SUPPORTED` / `INIT_FAIL`），绝不"半支持"；已支持的能力按标准字段
序、标准包类型、标准响应码实现。

### 15.1 PTP/IP 层 (DC-X005)

| 条款 | 要求 | pmca 实现 | 状态 |
|------|------|-----------|------|
| §2.2.3.2 | TCP 连接必须开 KeepAlive、关 Nagle | `setKeepAlive(true)` + `setTcpNoDelay(true)` | ✅ |
| §2.2.3.1 | 事件连接必需，与命令连接成对 | 两通道 + Connection Number 关联 | ✅ |
| §2.2.3.3 §2.5 | 任一通道断开即整条连接结束 | 事件通道结束时 `owner.shutdown()` | ✅ |
| §2.3.1 | Init Command Request = GUID(16)+Name(NUL 结尾)+Version(4) | 变长解析，版本从包尾读，短包/缺字段拒绝 | ✅ |
| §3 | 不支持的 PTP/IP 版本必须拒绝 | 主版本≠1 → Init Fail(reason 1) | ✅ |
| §2.3.2 | Init Command Ack = Connection Number+GUID+Name+Version(UINT32) | 按标准排布，名字 ≤40 字节 | ✅ |
| §2.3.4 | Init Event Ack 为 8 字节纯头 | `writeInitEventAck()` | ✅ |
| §2.3.5 | Init Fail 后关闭被拒绝的连接 | 直接 return，由 `finally` 关 socket | ✅ |
| §2.3.6 | DataPhaseInfo(4)+OpCode(2)+TID(4)+params | `dispatchCommand` 按此解析，响应回显 TID | ✅ |
| §2.3.7 | COMMAND_RESPONSE = Length+Type+Code+TID+params（无 DataPhaseInfo） | `writeCommandResponse` | ✅ |
| §2.3.12 §2.7.1 | Cancel 携带 TID，只取消该事务 | 单槽 pending cancel + 流中断 | ✅ |
| §2.3.13 | Probe 必须立即应答（含传输进行中） | reader 内联应答，`PacketWriter` 同步保证帧不交错 | ✅ |
| §2.3 包类型表 | 类型是闭集，未定义类型属违例 | 命令通道/事件通道各自白名单，其它断开 | ✅ |
| §2.7.2.1 | 拒绝的 data-out 剩余数据包要读掉丢弃 | readerLoop 丢弃 Start/Data/End Data | ✅ |
| §2.6 | 不主动推 Event（本实现无事件源） | 不发 Event 包，DevInfo 事件表为空 | ✅ |

### 15.2 PTP 层 (PIMA 15740)

| 项 | 要求 | pmca 实现 |
|----|------|-----------|
| §12 响应码 | 数值必须用标准分配值 | 全表核对，`INVALID_STORAGE_ID` 由 0x200C 改回 **0x2008**，删掉 0x6000 等非标准码 |
| §10.5.2 OpenSession | 采用 initiator 传入的 SessionID；响应无参数 | 已改（原来多回一个 SessionID 参数） |
| §10.5.26 GetPartialObject | MaxBytes 可选 | 2 参数（读到结尾）/ 3 参数均支持；offset 越界回 0x201D |
| §6.3 ObjectFormatCode | 格式码用标准值 | TIFF 0x3804→**0x380D**、BMP 0x3806→**0x3804**、HEIF→**0x3812**、新增 DNG **0x3811**、mp4→QuickTime 0x300D |
| §10.5.x Opcode 编号 | 编号必须标准 | `COPY_OBJECT` 0x100F→**0x101A**、`FORMAT_STORE` 0x1015→**0x100F**，删除不存在的 `GET_PROPERTY_*` 等条目 |
| §10.5.3 GetDeviceInfo | 允许无会话调用 | 会话门禁豁免 OpenSession/CloseSession/GetDeviceInfo |
| §10.5.7 GetObject | 数据先于响应，End Data 无状态码 | DataPhaseSender + 随后 Command Response |

### 15.3 明确"不支持"的能力（用标准码拒绝，不是缺陷）

| 能力 | 响应 |
|------|------|
| SendObjectInfo / SendObject 等写入类 | `0x2005`（cmd 阶段，data-out 直接拒） |
| GetThumb / DeleteObject / FormatStore / CopyObject / ResetDevice | `0x2005` |
| DeviceProp 相关 | `0x2005`（未在 OperationsSupported 中声明） |
| 事件推送 | 不支持（无事件源，EventsSupported 为空） |

---

## 变更记录

| 日期 | 变更 |
|------|------|
| 2026-12-07 | 初版，覆盖 PTP/IP type-12 server 架构 + 所有标准 opcode 实现细节 |
| 2026-12-08 | 按 CIPA DC-X005 订正协议层：§2 生命周期补事件通道握手；§3 Init 报文去掉虚构的 TransactionID 字段、版本改为 UINT32 0x00010000 且位于 name 之后、新增 Connection Number 语义；§4 包类型改为标准 1..14（START/DATA/END 由 0x100/0x101/0x102 改为 9/10/12，补 probe 13/14）；新增 §5 COMMAND_REQUEST/COMMAND_RESPONSE 字段顺序与 DataPhaseInfo 语义；§6/§7.9 修正数据阶段顺序（数据先于响应）与 END_DATA 不携带状态码；§12 补事件通道应答与 probe/CANCEL 处理；§13 补 data-out 与 init 异常的响应策略 |
| 2026-12-08 | 全栈合规复查：新增 §15 对照表。§12 补"重复 Init Event Request 拒绝""通道联动断开""事件通道未定义包类型断开""Cancel 按 TID 生效"；§13 补 DataPhaseInfo 非法值、短包、未定义包类型、版本不匹配、offset 越界等处理；响应码表/操作码表/格式码表逐项对齐标准；OpenSession 响应去掉多余参数；GetPartialObject 支持 2 参数形式 |
