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
                        TCP 三次握手
                             │
                             ▼
                    [TCP Socket Established]
                             │
              ┌──────────────┴──────────────┐
              │ PTP/IP Init Handshake (type-12, 46B) │
              └──────────────┬──────────────┘
                             │
                    ┌────────┴────────┐
                    │                 │
                    ▼                 ▼
           Command Socket       Event Socket (可选)
           (port 15740)         (port 15740, 独立连接)
                    │                 │
                    ├─ Init Command   ├─ Init Event
                    │  (发起方发 GUID   │  (发起方发 sessionId
                    │   + name)        │   给设备)
                    │                 │
                    ▼                 ▼
           Init Command Ack      Init Event Ack
           (设备回 sessionId,    (设备回 OK + sessionId
            GUID, name)          或拒接)
                    │                 │
                    ▼                 ▼
              Transaction Loop    Event Push Loop
              (command → resp →   (设备主动推送 events
               data phases)        给 client)
```

---

## 3. CIPA DC-X005 type-12 Init 消息格式

### 3.1 Init Command (客户端 → 设备, 46 字节)

| Offset | Size | Field | Value |
|--------|------|-------|-------|
| 0 | 4 | Packet Length | 46 (0x2E) |
| 4 | 4 | Packet Type | 0x00000002 (INIT_COMMAND) |
| 8 | 4 | Transaction ID | 0 |
| 12 | 16 | Initiator GUID | 发起方 GUID |
| 28 | 2 | Host Protocol Version | 0x0100 (version 1.0) |
| 30 | 32 | Initiator Name | UTF-16LE, 最多 32 字节 (16 chars) |

### 3.2 Init Command Ack (设备 → 客户端, +2 字节 name null term = 48B+)

| Offset | Size | Field | Value |
|--------|------|-------|-------|
| 0 | 4 | Packet Length | 可变 |
| 4 | 4 | Packet Type | 0x00000003 (INIT_COMMAND_ACK) |
| 8 | 4 | Transaction ID | 0 |
| 12 | 4 | Session ID | 设备分配的 sessionId |
| 16 | 16 | Responder GUID | 设备 GUID |
| 32 | 2 | Host Protocol Version | 0x0100 |
| 34 | +32 | Responder Name | UTF-16LE, 最多 32 字节 (null-terminated) |

我们的设备名字: `"FotLab PMCA"` (UTF-16LE: `46 00 6F 00 74 00 4C 00 61 00 62 00 20 00 50 00 4D 00 43 00 41 00` + `00 00`)

### 3.3 Event Socket Init (客户端 → 设备)

| Offset | Size | Field | Value |
|--------|------|-------|-------|
| 0 | 4 | Packet Length | 12 |
| 4 | 4 | Packet Type | 0x00000004 (INIT_EVENT) |
| 8 | 4 | Transaction ID | 0 |
| 12 | 4 | Session ID | Command socket 协商得到的 sessionId |

---

## 4. ServerPacketType 枚举 (CIPA DC-X005)

```kotlin
enum class PtpIpType(val value: Int) {
    INIT_COMMAND(0x00000002),
    INIT_COMMAND_ACK(0x00000003),
    INIT_EVENT(0x00000004),
    INIT_EVENT_ACK(0x00000005),
    INIT_FAIL(0x00000006),
    COMMAND(0x00000001),
    RESPONSE(0x00000007),
    EVENT(0x00000008),
    START_DATA(0x00000100),
    DATA(0x00000101),
    END_DATA(0x00000102),
}
```

---

## 5. PTP/IP 通用 Packet Header (8 字节)

```kotlin
data class PtpIpHeader(
    val length: Int,       // 总包长度 (含 header)
    val type: Int,         // 包类型
    val transactionId: Int // 事务 ID
)
```

写入时按 little-endian。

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

```
Client                         Server
  │                               │
  │── COMMAND (opcode=0x1009)──▶ │
  │                               │
  │◀── RESPONSE (0x2001 OK)────── │
  │                               │
  │◀── START_DATA (length=N)───── │  // server 告知要发 N 字节
  │                               │
  │◀── DATA (chunk 1)──────────── │
  │◀── DATA (chunk 2)──────────── │
  │   ...                         │
  │◀── DATA (chunk n, last)────── │
  │                               │
  │◀── END_DATA (0x2001 OK)────── │
  │                               │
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

### 7.9 GetObject (0x1009) — I → R → I

参数: `objectHandle`。

```
Resp 阶段: 先返回 OK (0x2001)
Data 阶段:
  START_DATA(8 + 4) = 包长度 + 0x00000100 + transactionId + objectSize(Int64 或 Int32)
  DATA(8 + chunkSize) × N
  END_DATA(8 + 4) = 包长度 + 0x00000102 + transactionId + 0x2001 (成功)
```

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

event socket 初始化后不主动推送任何事件（只读设备不需要）。
接收端可以忽略 event socket，或者我们发 `DEVICE_INFO_CHANGED / OBJECT_ADDED` 等事件。

**策略**: Event socket init ack 后，如果没有主动推送，event socket 保持空闲。

---

## 13. 错误处理

| 错误场景 | 处理 |
|---------|------|
| 收到未实现的 opcode | 回 `OPERATION_NOT_SUPPORTED (0x2005)` |
| 参数不正确 (StorageID / ObjectHandle) | 回 `PARAMETER_NOT_SUPPORTED (0x2006)` 或 `INVALID_*` |
| 网络断开 | catch IOException，关闭 session，清理状态 |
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
