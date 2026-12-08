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

```kotlin
class PtpIpServer {
    companion object {
        const val PORT = 15740
    }
    
    private var serverSocket: ServerSocket? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    
    fun start() {
        serverSocket = ServerSocket(PORT, 50, InetAddress.getByName("0.0.0.0"))
        scope.launch {
            while (isActive) {
                val socket = serverSocket!!.accept()
                scope.launch { handleCommandConnection(socket) }
            }
        }
    }
    
    fun stop() {
        serverSocket?.close()
        scope.cancel()
    }
}
```

**注意**: 在某些 Android 设备上，需要 `INTERNET` 权限且需要 WiFi 已连接。
PMCA 设备默认有 root，通常无问题。

---

## 11. Command → Response 分发

```kotlin
class PtpCommandHandler(
    private val session: PtpSession,
    private val catalog: PtpObjectCatalog,
    private val provider: DcimProvider,
    private val transaction: PtpTransaction,
) {
    suspend fun handle(opcode: Int, params: List<Long>) {
        when (opcode) {
            PtpStd.GET_DEVICE_INFO     -> getDeviceInfo()
            PtpStd.OPEN_SESSION        -> openSession(params)
            PtpStd.CLOSE_SESSION       -> closeSession()
            PtpStd.GET_STORAGE_IDS     -> getStorageIds()
            PtpStd.GET_STORAGE_INFO    -> getStorageInfo(params)
            PtpStd.GET_NUM_OBJECTS     -> getNumObjects(params)
            PtpStd.GET_OBJECT_HANDLES  -> getObjectHandles(params)
            PtpStd.GET_OBJECT_INFO     -> getObjectInfo(params)
            PtpStd.GET_OBJECT          -> getObject(params)
            PtpStd.GET_THUMB           -> respond(OPERATION_NOT_SUPPORTED)
            PtpStd.GET_PARTIAL_OBJECT  -> getPartialObject(params)
            else                       -> respond(OPERATION_NOT_SUPPORTED)
        }
    }
}
```

---

## 12. Event Socket 处理

事件连接是 **必需的**（DC-X005 §2.2.3.1）：客户端拿到 Init Command Ack 的
Connection Number 后立刻建第二条 TCP 连接并发送 Init Event Request。

服务器行为:

1. 读第一个包，`type == 0x00000003` → 取 payload 前 4 字节的 Connection Number；
2. 能在连接表里找到该 Connection Number → 回 **Init Event Ack（8 字节，无 payload）**；找不到 → 回 Init Fail（reason 1）；
3. 之后该 socket 常驻，只做两件事:
   - 收到 `PROBE_REQUEST (13)` → 回 `PROBE_RESPONSE (14)`（不回会让客户端判定会话已死）；
   - 收到 `CANCEL (11)` → 中断对应连接上正在进行的流式传输。
4. pmca 不主动推送 event；空闲是正常状态。

命令连接结束（TCP 断开）时要把 Connection Number 从连接表移除，客户端重连才能拿到新的号码。

---

## 13. 错误处理

| 错误场景 | 处理 |
|---------|------|
| 收到未实现的 opcode | 回 `OPERATION_NOT_SUPPORTED (0x2005)` |
| 参数不正确 (StorageID / ObjectHandle) | 回 `PARAMETER_NOT_SUPPORTED (0x2006)` 或 `INVALID_*` |
| `DataPhaseInfo == 2`（客户端要写数据） | 命令阶段直接回 `OPERATION_NOT_SUPPORTED (0x2005)`，不等 data phase |
| 首个包不是 init 包 | 记录日志后关闭该 TCP 连接 |
| Init Event Request 的 Connection Number 未知 | 回 `INIT_FAIL`（reason 1） |
| 网络断开 | catch IOException，关闭 session，清理状态，注销 Connection Number |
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

## 变更记录

| 日期 | 变更 |
|------|------|
| 2026-12-07 | 初版，覆盖 PTP/IP type-12 server 架构 + 所有标准 opcode 实现细节 |
| 2026-12-08 | 按 CIPA DC-X005 订正协议层：§2 生命周期补事件通道握手；§3 Init 报文去掉虚构的 TransactionID 字段、版本改为 UINT32 0x00010000 且位于 name 之后、新增 Connection Number 语义；§4 包类型改为标准 1..14（START/DATA/END 由 0x100/0x101/0x102 改为 9/10/12，补 probe 13/14）；新增 §5 COMMAND_REQUEST/COMMAND_RESPONSE 字段顺序与 DataPhaseInfo 语义；§6/§7.9 修正数据阶段顺序（数据先于响应）与 END_DATA 不携带状态码；§12 补事件通道应答与 probe/CANCEL 处理；§13 补 data-out 与 init 异常的响应策略 |
