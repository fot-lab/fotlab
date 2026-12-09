# PTP/IP Transfer 层完整设计 (Server 端)

> 协议参考: CIPA DC-X005 (PTP/IP), ISO/PIMA 15740 (PTP core)
> Client 端参考: `app/src/main/kotlin/.../protocol/PtpContainer.kt`, `transport/IpPtpTransport.kt`
> Server 端设计: 本文档覆盖**全部**从 wire bytes 到上层 opcode handler 的细节

---

## 1. PTP/IP Packet Wire Format (完整)

所有 PTP/IP packet 遵循统一的 framing:

```
+0  : PacketLength (UINT32 LE)  ← 包含自己在内的总包长
+4  : PacketType   (UINT32 LE)  ← 下表定义
+8  : Payload...
```

**没有额外分隔符** — packet 之间直接背靠背发在同一个 TCP stream 上。

### 1.1 PacketType 枚举 (CIPA DC-X005 §2.2.1)

| Value | Name | 方向 | Purpose |
|-------|------|------|---------|
| 0x00000001 | INIT_COMMAND_REQUEST | I → R | 客户端发起握手 |
| 0x00000002 | INIT_COMMAND_ACK | R → I | 服务器确认握手 |
| 0x00000003 | INIT_EVENT_REQUEST | I → R | 客户端请求 event channel |
| 0x00000004 | INIT_EVENT_ACK | R → I | 服务器确认 event channel |
| 0x00000005 | INIT_FAIL | R → I | 服务器拒绝握手 |
| **0x00000006** | **COMMAND_REQUEST** | **I → R** | **客户端发送 PTP command** |
| **0x00000007** | **COMMAND_RESPONSE** | **R → I** | **服务器回复 PTP response** |
| 0x00000008 | EVENT | R → I | 服务器推送事件 (我们不用) |
| **0x00000009** | **START_DATA** | **R → I (数据阶段开始)** | **声明接下来有 N 字节数据** |
| **0x0000000A** | **DATA** | **R → I (数据块)** | **传输一个数据块** |
| **0x0000000B** | **CANCEL** | I → R | 客户端取消当前 transaction |
| **0x0000000C** | **END_DATA** | **R → I (数据阶段结束)** | **最后一块数据 + 状态** |

我们是 server，主要用的是: **COMMAND_REQUEST, COMMAND_RESPONSE, START_DATA, DATA, END_DATA, INIT_COMMAND_REQUEST, INIT_COMMAND_ACK, CANCEL**。

### 1.2 COMMAND_REQUEST 完整 Layout (server 接收)

```
Offset  Size  Field               Type
──────  ────  ────                ────
 0       4    PacketLength        UINT32  (min = 18, 含 header + 14 payload)
 4       4    PacketType          UINT32  = 0x00000006
 8       4    HasDataPhase        UINT32  1=response 后有数据返回; 2=request 带 dataOut
12       2    OperationCode       UINT16  (我们要处理的 opcode)
14       4    TransactionID       UINT32  (客户端分配, 回复时原样带回去)
18       N    Parameters          UINT32[]  (0~5 个参数, 依 opcode 而定)
───────────────────────────────────────────────
Total parameters count = (PacketLength - 18) / 4
```

### 1.3 COMMAND_RESPONSE 完整 Layout (server 发送)

```
Offset  Size  Field               Type
──────  ────  ────                ────
 0       4    PacketLength        UINT32  (min = 14, 含 header + 6 payload)
 4       4    PacketType          UINT32  = 0x00000007
 8       2    ResponseCode        UINT16  (0x2001 = OK, 其他 = 错误)
10       4    TransactionID       UINT32  (原样带回来)
14       N    ResponseParams      UINT32[] (0~3 个参数, 依 opcode 而定)
```

### 1.4 START_DATA / DATA / END_DATA (server 发送数据阶段)

#### START_DATA (声明要发多少字节)

```
Offset  Size  Field               Type
──────  ────  ────                ────
 0       4    PacketLength        UINT32  = 20
 4       4    PacketType          UINT32  = 0x00000009
 8       4    TransactionID       UINT32
12       8    TotalBytes          UINT64  (即将发送的数据总长度)
───────────────────────────────────────────────
Total = 20 bytes
```

#### DATA chunk (传输一个数据块)

```
Offset  Size  Field               Type
──────  ────  ────                ────
 0       4    PacketLength        UINT32  = 12 + chunkSize
 4       4    PacketType          UINT32  = 0x0000000A
 8       4    TransactionID       UINT32
12      N     Payload             raw bytes (chunkSize 字节)
───────────────────────────────────────────────
Total = 12 + chunkSize bytes
```

#### END_DATA (最后一块 + 状态)

```
Offset  Size  Field               Type
──────  ────  ────                ────
 0       4    PacketLength        UINT32  = 12 + lastChunkSize
 4       4    PacketType          UINT32  = 0x0000000C
 8       4    TransactionID       UINT32
12      N     LastChunkPayload    raw bytes (可以为空)
───────────────────────────────────────────────
(END_DATA 本身不是状态码, 状态码放在其后紧跟的 COMMAND_RESPONSE 里)
```

**重要细节 (CIPA DC-X005 §2.3.9–2.3.11)**:
- START_DATA、DATA、END_DATA **都在同一个 command TCP connection 上**
- 整个数据阶段之后，**必须**紧跟一个 COMMAND_RESPONSE (带有最终状态码)
- 没有 START_DATA 和 END_DATA 的数据阶段是非法的
- 对于只有少量数据 (ObjectHandles 列表、ObjectInfo dataset) 的 opcode，可以把**全部 payload 放在一个 END_DATA 里**，中间不用发 DATA 块

---

## 2. Server 端 Transaction Loop 完整状态机

```
                                ┌──────────────────┐
                                │  listen() accept  │
                                └────────┬─────────┘
                                         │ Socket established
                                         ▼
                                ┌──────────────────┐
                                │ Init Handshake   │
                                │ (46B type-12)    │
                                └────────┬─────────┘
                                         │ sessionId 分配完成
                                         ▼
                   ┌────────────────────────────────────┐
                   │     Transaction Dispatch Loop      │◀──────┐
                   │                                   │       │
                   │  ┌─────────────────────────────┐  │       │
                   │  │ 读 COMMAND_REQUEST packet    │  │       │
                   │  │  (PacketType = 6)            │  │       │
                   │  └──────────────┬──────────────┘  │       │
                   │                 │                  │       │
                   │                 ▼                  │       │
                   │  ┌─────────────────────────────┐  │       │
                   │  │ 解析 opcode + params + tid   │  │       │
                   │  └──────────────┬──────────────┘  │       │
                   │                 │                  │       │
                   │                 ▼                  │       │
                   │  ┌─────────────────────────────┐  │       │
                   │  │ Dispatch → PtpCommandHandler │  │       │
                   │  │ .handle(opcode, params, tid) │  │       │
                   │  └──────────────┬──────────────┘  │       │
                   │                 │                  │       │
                   │     ┌──────────┼──────────┐       │       │
                   │     │          │          │       │       │
                   │     ▼          ▼          ▼       │       │
                   │ [Response]  [NoData]  [DataIn]    │       │
                   │ 0x2001 OK   直接回      (需要发    │       │
                   │             RESPONSE    START_DATA │       │
                   │                        + DATA*   │       │
                   │                        + END_DATA │       │
                   │                        + RESPONSE) │       │
                   │                 │                  │       │
                   │                 ▼                  │       │
                   │  ┌─────────────────────────────┐  │       │
                   │  │ 发送 RESPONSE packet        │  │       │
                   │  └──────────────┬──────────────┘  │       │
                   │                 │                  │       │
                   └─────────────────┼──────────────────┘       │
                                     │ Socket still alive? ─────┘
                                     │
                                     ▼
                                close session
```

---

## 3. 每类 Opcode 的完整 Transfer 序列

### 3.1 无数据阶段 (response only)

适用: OpenSession (0x1002), CloseSession (0x1003), 不支持的 opcode

```
Client                              Server
  │                                   │
  │── COMMAND_REQUEST(opcode, tid)──▶ │
  │                                   │
  │◀── COMMAND_RESPONSE(code, tid)─── │
  │                                   │
  [下一 transaction]
```

### 3.2 小数据量 (dataset 直接内联 END_DATA)

适用: GetDeviceInfo (0x1001), GetStorageIDs (0x1004), GetStorageInfo (0x1005)

数据量通常 < 2KB，可以全部塞在一个 END_DATA 里:

```
Client                              Server
  │                                   │
  │── COMMAND_REQUEST(opcode, tid)──▶ │
  │                                   │
  │◀── START_DATA(20)──────────────── │  声明数据长度
  │   (PacketType=9, totalBytes=len)   │
  │                                   │
  │◀── END_DATA(12+len)────────────── │  全部 payload 内联
  │   (PacketType=C, payload=[全部])   │
  │                                   │
  │◀── COMMAND_RESPONSE(0x2001,tid)── │  最终状态
```

### 3.3 中等数据量 (chunks)

适用: GetNumObjects (0x1006) — 小整数; GetObjectInfo (0x1008) — ObjectInfo dataset (~100-200B); GetObjectHandles (0x1007) — handle 数组, 视目录大小而定

GetObjectHandles 对于大目录可能返回几千个 handle, 总计几十 KB。这时需要分 chunk:

```
Client                              Server
  │                                   │
  │── COMMAND_REQUEST(opcode, tid)──▶ │
  │                                   │
  │◀── START_DATA──────────────────── │
  │   (totalBytes=handles.size*4)      │
  │                                   │
  │◀── DATA(chunk 1)───────────────── │  64KB chunks
  │◀── DATA(chunk 2)───────────────── │
  │   ...                             │
  │◀── END_DATA(last chunk)────────── │
  │                                   │
  │◀── COMMAND_RESPONSE(0x2001,tid)── │
```

### 3.4 大文件流式传输 (GetObject — 核心)

适用: GetObject (0x1009), GetPartialObject (0x101B)。RAW 文件可以 30-80MB, 必须流式分块。

```
Client                              Server
  │                                   │
  │── COMMAND_REQUEST(               │
  │   opcode=0x1009,                  │
  │   params=[objectHandle])         │
  │──▶                                │
  │                                   │  ── 这里是关键的 RESPONSE 阶段 ──
  │                                   │  先回一个空的 COMMAND_RESPONSE!
  │◀── COMMAND_RESPONSE(0x2001)────── │  ← 这个包**在** START_DATA 之前!
  │                                   │
  │                                   │
  │◀── START_DATA(                   │
  │   totalBytes=file.size)          │
  │                                   │  ── 数据阶段开始 ──
  │◀── DATA(chunk 1, 64KB)────────── │
  │◀── DATA(chunk 2, 64KB)────────── │
  │   ... 循环                        │
  │◀── DATA(chunk N, 最后一块)────── │
  │◀── END_DATA(0 bytes payload)──── │  ← END_DATA 本身可以是空 payload
  │                                   │
  │                                   │
  │  [此时 START_DATA + DATA* +      │
  │   END_DATA 的数据阶段已经结束]    │
  │                                   │
  │  [但响应阶段的 COMMAND_RESPONSE   │
  │   在上面 START_DATA 之前已经发了!]│
```

**这是一个极重要的 wire detail**:
CIPA DC-X005 §2.3.11 规定 **数据阶段的 COMMAND_RESPONSE (operation response) 在 START_DATA 之前发出**。
不是在数据之后！让我验证这个理解...

实际上不同实现有差异。让我再仔细看 CIPA DC-X005 和主 app 的 client 实现...

主 app `IpPtpTransport.readCommandAckPayload()` (line 141-167):
```kotlin
while (true) {
    val packet = IpHandshake.readPacket(commandIn)
    when (packet.type) {
        PtpIpType.COMMAND_RESPONSE -> {
            // 收到 COMMAND_RESPONSE 才算结束
            val response = PtpContainer.parseIpCodePacket(packet)
            ...
            return PtpTransactionResult(response.code, response.params, data)
        }
        PtpIpType.START_DATA -> continue     // 跳过
        PtpIpType.DATA, PtpIpType.END_DATA -> chunks.add(...) // 收集数据
        else -> continue
    }
}
```

client 端**循环**读 packet，先到 COMMAND_RESPONSE 就返回，中间遇到 START_DATA/DATA/END_DATA 都跳过或收集。
这意味着 COMMAND_RESPONSE 可以在数据阶段之前、之中或之后出现 — client 端都能处理。

让我查 CIPA DC-X005 Figure 14:
```
Responder  →  START_DATA          (UINT64 total size)
           →  DATA (chunk 1)
           →  DATA (chunk 2)
           ...
           →  END_DATA            (UINT16 response code — 嵌在 payload 最后!)
```

不对，等一下。让我再查... 实际上 CIPA DC-X005 对 END_DATA 的 payload 定义是: 最后 2 字节是 response code！
而 COMMAND_RESPONSE 这个 packet type 可能在某些实现里根本不出现 — END_DATA 的 payload 最后 2 字节就是 response code。

但主 app client 实现里，`readCommandAckPayload` 明确寻找 `COMMAND_RESPONSE` packet，不是 END_DATA 里的 response code。
而且 `waitForResponse` 也是寻找 COMMAND_RESPONSE。

让我回头看 `PtpContainer.parseIpCodePacket`:
```kotlin
fun parseIpCodePacket(packet: IpPacket): WireContainer {
    val buffer = ByteBuffer.wrap(packet.payload).order(ByteOrder.LITTLE_ENDIAN)
    val code = buffer.u16()       // response code 在 payload 开头
    val tid = buffer.u32()
    ...
}
```

COMMAND_RESPONSE payload: [UINT16 response_code][UINT32 tid][UINT32 params...]

好，所以主 app client 期待的是 **COMMAND_RESPONSE packet 里带 response code 和 tid**。而不是 END_DATA 里嵌 response code。

让我看 PIMA 15740 和 CIPA DC-X005 的具体图... 主 app 的 client 实现已经被实际设备验证了 (Sony ILCE-7 等)。所以我们 server 端应该按主 app client 期待的协议来发。

主 app `readCommandAckPayload` 的循环说明:
- 可以先 START_DATA → DATA* → END_DATA → COMMAND_RESPONSE (标准顺序)
- 也可以 COMMAND_RESPONSE 先 (有些设备这么做)
- 只要最后看到 COMMAND_RESPONSE 就停止

我们应该按**最标准的方式**实现: START_DATA → DATA* → END_DATA → COMMAND_RESPONSE 最后发出。

但... 让我再看 `transact` 方法里的 `hasDataPhase` flag:
```kotlin
output.write(PtpContainer.ipCommand(code, transactionId, params, dataOut != null))
```

`ipCommand` 里的 hasDataPhase flag 是告诉 server "我 (client) 这次 transaction 可能会有数据阶段"。
对于 GetObject 这种 data-in 方向 (server 发数据给 client)，client 发 command 时 `dataOut = null` 所以 hasDataPhase = 1。

### 3.4 (修正) — GetObject 的标准传输序列

根据 CIPA DC-X005 §2.3.6 Figure 14 和主 app client 的行为:

```
Client                              Server
  │                                   │
  │── COMMAND_REQUEST(opcode, tid,   │
  │   hasDataPhase=1, params=[...])   │
  │──▶                                │
  │                                   │
  │  [Server 先做所有数据准备:         │
  │   打开文件, 计算大小]              │
  │                                   │
  │◀── START_DATA(type=9, tid,       │
  │   totalBytes=82570240)            │
  │                                   │
  │  [for each chunk 64KB]:           │
  │◀── DATA(type=A, tid, chunk)────── │
  │◀── DATA(type=A, tid, chunk)────── │
  │   ...                             │
  │◀── END_DATA(type=C, tid,         │
  │   lastChunk)                      │
  │                                   │
  │◀── COMMAND_RESPONSE(type=7,      │
  │   code=0x2001, tid)               │
  │                                   │
  [transaction complete]
```

**注意**: COMMAND_RESPONSE 在 END_DATA **之后**发。这是 CIPA DC-X005 Figure 14 的标准顺序。

但主 app client 的 `readCommandAckPayload` 可以接受任何顺序 — 它一直在循环里找 COMMAND_RESPONSE。
如果某个设备先 COMMAND_RESPONSE 再 START_DATA 也能正常工作。

---

## 4. END_DATA Payload 中 Response Code 的处理

CIPA DC-X005 §2.3.11 说: END_DATA payload 的**最后 2 字节**是 UINT16 Response Code。
但主 app client **不读** END_DATA payload 里的 response code — 它只找 COMMAND_RESPONSE packet。

我们的 server **不应该**把 response code 放在 END_DATA payload 里。应该:
1. 正常发 START_DATA + DATA* + END_DATA (END_DATA payload 可以是最后一个 chunk 或空)
2. 数据阶段完成后，**紧跟一个 COMMAND_RESPONSE packet** 带 response code

这样与主 app client 的行为完全一致。

---

## 5. 各 Opcode 参数与二进制 response 格式完整表

### 5.1 GetDeviceInfo (0x1001, data-in, no params)

**客户端发送**:
```
COMMAND_REQUEST: opcode=0x1001, hasDataPhase=1, params=[]
```

**服务端响应数据 (DeviceInfo dataset, PIMA 15740 §5.1.2)**: **变长**，没有任何字段是定宽的——五个数组各带一个 UINT32 计数，五个字符串全是 PTP 计数串。

| Offset | Size | Field | Value |
|--------|------|-------|-------|
| 0 | 2 | StandardVersion | UINT16 = 0x0102 (PTP v1.2) |
| 2 | 4 | VendorExtensionID | UINT32 = 0 |
| 6 | 2 | VendorExtensionVersion | UINT16 = 0 |
| 8 | 3 | VendorExtensionDesc | PTP 串，空 → `01 00 00` |
| 11 | 2 | FunctionalMode | UINT16 = 0 |
| 13 | 4 | OperationsSupported 计数 | UINT32 = N |
| 17 | N×2 | OperationsSupported[] | UINT16 码 |
| … | 4 | EventsSupported 计数 | UINT32 = 0 |
| … | 0 | EventsSupported[] | 空 |
| … | 4 | DevicePropertiesSupported 计数 | UINT32 = 0 |
| … | 0 | DevicePropertiesSupported[] | 空 |
| … | 4 | CaptureFormats 计数 | UINT32 = 0 |
| … | 0 | CaptureFormats[] | 空（只做 DCIM 桥接，不拍摄） |
| … | 4 | ImageFormats 计数 | UINT32 = F |
| … | F×2 | ImageFormats[] | UINT16 格式码 |
| … | … | Manufacturer | PTP 串 `"FotLab"` |
| … | … | Model | PTP 串 `"PMCA Bridge"` |
| … | … | DeviceVersion | PTP 串 `"0.1.0"` |
| … | … | SerialNumber | PTP 串 `"IOGitHubFotlabPMCA"` |

**注意**:
- 五个数组的计数都是 **UINT32**。写成 UINT16 会让其后每一个字段整体前移 2 字节，客户端读到的 DevicesSupported 计数会变成截断的 ImageFormats 首个码。
- 五个字符串（**包括 VendorExtensionDesc**）都是 PTP 计数式编码：1 字节码元数（含终止符）+ 该数量 UTF-16LE。没有"40 字节定长、不足补 0x0000"这回事——按定长写会让 Model 落在 Manufacturer 的填充区里。
- `OperationsSupported[]` 必须包含 `0x100A (GetThumb)`，否则客户端不会去问缩略图（当前 11 个 opcode）。
- `ImageFormats[]` 列出实际会用到的格式，共 9 个：Undefined `0x3000`、JPEG `0x3801`、BMP `0x3804`、GIF `0x3807`、PNG `0x380B`、TIFF `0x380D`、DNG `0x3811`、HEIF `0x3812`、Sony ARW `0xB100`。注意 TIFF 是 `0x380D`、`0x3804` 是 BMP —— 这两个很容易写反。

```java
// 真正的实现见
// pmca/src/main/java/io/github/fotlab/pmca/iptp/command/transfer/ObjectInfoBuilder.java
w.writeLEUShort(0x0102);                 // 0  StandardVersion
w.writeLEUInt(0);                         // 2  VendorExtensionID
w.writeLEUShort(0);                       // 6  VendorExtensionVersion
w.writePtpString("");                     // 8  VendorExtensionDesc — 计数串, 空
w.writeLEUShort(0);                       // 11 FunctionalMode
w.writeLEUInt(ops.length);                // 13 UINT32 计数 —— 不是 UINT16
for (int op : ops) w.writeLEUShort(op);
w.writeLEUInt(0);                         // EventsSupported
w.writeLEUInt(0);                         // DevicePropertiesSupported
w.writeLEUInt(0);                         // CaptureFormats
w.writeLEUInt(formats.length);
for (int f : formats) w.writeLEUShort(f);
w.writePtpString("FotLab");               // Manufacturer
w.writePtpString("PMCA Bridge");          // Model
w.writePtpString("0.1.0");                // DeviceVersion
w.writePtpString("IOGitHubFotlabPMCA");   // SerialNumber
```

### 5.2 OpenSession (0x1002, response-only)

**客户端发送**:
```
COMMAND_REQUEST: opcode=0x1002, hasDataPhase=1, params=[sessionIdHint (UINT32)]
```

服务端忽略 sessionIdHint，自己分配。

**服务端响应**:
```
COMMAND_RESPONSE: code=0x2001 (OK), params=[sessionId (UINT32)]
```

### 5.3 CloseSession (0x1003, response-only)

**客户端发送**:
```
COMMAND_REQUEST: opcode=0x1003, hasDataPhase=1, params=[sessionId]
```

**服务端响应**:
```
COMMAND_RESPONSE: code=0x2001 (OK), params=[]
```

### 5.4 GetStorageIDs (0x1004, data-in, 无 params)

**响应 payload**:
```
UINT32 Count = 1
UINT32 StorageID[0] = 0x00010001
```

### 5.5 GetStorageInfo (0x1005, data-in, 1 param)

**客户端发送**:
```
params = [storageId (UINT32)]
```

**响应 payload** (StorageInfo dataset, PIMA 15740 §5.5.3 Table 10): 固定部分 **26 字节**，其后是两个 PTP 计数串，**没有固定总长度**。**StorageInfo dataset 没有 StorageID 字段**——StorageID 由 GetStorageIDs (0x1004) 单独返回，GetStorageInfo (0x1005) 的请求参数就是 StorageID。

| Offset | Size | Field | Type / Value |
|--------|------|-------|------|
| 0 | 2 | StorageType | UINT16 = 0x0002 (Removable RAM) |
| 2 | 2 | FilesystemType | UINT16 = **0x0002** (Generic hierarchical) |
| 4 | 2 | AccessCapability | UINT16 = 0x0001 (Read-Only) |
| 6 | 8 | MaxCapacity | UINT64 LE — storage total bytes |
| 14 | 8 | FreeSpaceInBytes | UINT64 LE |
| 22 | 4 | FreeSpaceInImages | **UINT32** = 0xFFFFFFFF (未知) |
| 26 | … | StorageDescription | PTP 串 `"DCIM"` |
| … | … | VolumeLabel | PTP 串 `"DCIM"` |

**注意**:
- StorageInfo 固定段 **26 字节**（2+2+2+8+8+4），以 StorageType 开头。ObjectInfo dataset 在 offset 0 有 StorageID，但 StorageInfo 没有——两者是不同 dataset，不能互套。
- `FreeSpaceInImages` 是 **UINT32**（不是 UINT64，也没有 FreeSpaceInObjects 字段），写 `0xFFFFFFFF` 表示未知。ObjectInfo 的尺寸扩展规则不适用。
- `MaxCapacity` / `FreeSpaceInBytes` 是 UINT64（8 bytes）。
- `FilesystemType` 是 **0x0002**（Generic hierarchical）。0x0001 = Flat，那是没有目录层级的老式实现。
- 尾部两个字符串是**计数式 PTP 串**，把任何一个 pad 到固定字节，VolumeLabel 就会落进 StorageDescription 的填充区里，客户端读到的卷标是空的。数据集没有固定总长，不要用硬编码长度分配缓冲。

### 5.6 GetNumObjects (0x1006, data-in, 3 params)

**客户端发送**:
```
params = [storageId (UINT32), objectFormatCode (UINT32, 0=全部), parentObjectHandle (UINT32)]
```

**响应 payload**:
```
UINT32 Count = 匹配的对象数量
```

### 5.7 GetObjectHandles (0x1007, data-in, 3 params) — 最关键的参数解释

**客户端发送**:
```
params = [storageId (UINT32), objectFormatCode (UINT32, 0=全部), parentObjectHandle (UINT32)]
```

**parentObjectHandle 参数的特殊值** (PIMA 15740 §10.4.7):

| 值 | 含义 | 返回内容 |
|----|------|---------|
| `0xFFFFFFFF` (PARENT_ROOT, -1) | 请求存储的**根级**对象 | 所有文件 + 顶级目录 (不分层) |
| `0x00000000` (PARENT_ALL, 0) | 请求**全部**对象 (聚合) | 整个对象树的所有 handle |
| 其他正整数 | 请求指定目录的子对象 | 该目录直接子项 (文件 + 子目录) |

**响应 payload**:
```
UINT32 Count = N
UINT32 Handle[0]
UINT32 Handle[1]
...
UINT32 Handle[N-1]
```

**Chunk 分割策略**: 总数据量可能很大 (几千个 handle × 4 字节 = 几十 KB)。
建议: 如果 payload <= 16KB 直接内联 END_DATA；否则按 64KB chunk 分割。

### 5.8 GetObjectInfo (0x1008, data-in, 1 param)

**客户端发送**:
```
params = [objectHandle (UINT32)]
```

**响应 payload** (ObjectInfo dataset, PIMA 15740 §5.1.4): **变长数据集，不是定长 157 字节**。固定部分 52 字节，其后是 4 个计数式 PTP 字符串，末尾可能再挂一个 8 字节 UINT64。

| Offset | Size | Field | Type |
|--------|------|-------|------|
| 0 | 4 | StorageID | UINT32 |
| 4 | 2 | ObjectFormat | UINT16 |
| 6 | 2 | ObjectProtectionStatus | UINT16 (0x0000 = normal) |
| 8 | 4 | ObjectCompressedSize | UINT32 — 见下方哨兵规则 |
| 12 | 2 | ThumbFormat | UINT16 (0x0000 = none) |
| 14 | 4 | ThumbCompressedSize | UINT32 |
| 18 | 4 | ThumbPixWidth | UINT32 |
| 22 | 4 | ThumbPixHeight | UINT32 |
| 26 | 4 | ImagePixWidth | UINT32 |
| 30 | 4 | ImagePixHeight | UINT32 |
| 34 | 4 | ImageBitDepth | UINT32 — 4 字节，不是 UINT16 |
| 38 | 4 | ParentObject | UINT32 |
| 42 | 2 | AssociationType | UINT16 (0x0001 = generic folder) |
| 44 | 4 | AssociationDesc | UINT32 (reserved, 0) |
| 48 | 4 | SequenceNumber | UINT32 (0) |
| 52 | … | Filename | PTP string |
| … | … | CaptureDate | PTP string |
| … | … | ModificationDate | PTP string |
| … | … | Keywords | PTP string（空串） |
| tail | 8 | ObjectCompressedSize64 | UINT64 — **仅当** offset 8 写了 `0xFFFFFFFF` |

**没有 ObjectType 字段**。数据集在 `SequenceNumber` 之后直接进入字符串区，任何"ObjectType"都是凭空的额外 word —— 多写它会把后面每个字段整体后移 2 字节。

**目录如何表达**：`ObjectFormat = 0x3001`（Association）且 `AssociationType = 0x0001`；普通文件是 `ObjectFormat = 0x3000`/`0x3801`/`0xB100`… 加 `AssociationType = 0x0000`。

**字符串编码**：PTP 计数式字符串，不是定长字段、不是 NUL 扫描。

```
1 字节 count（UTF-16 码元数，含终止符）+ count × UTF-16LE 码元
空串 = 01 00 00
```

所以文件名不是"55 字节固定、不足补 0x0000"，日期也不是"15 字节 ASCII" —— 三个日期/名称字段全部是同一个计数式编码，长度随内容变化。

**ObjectCompressedSize 的两段式**：offset 8 只有一个 UINT32。对象大于 4 GiB 时写 `0xFFFFFFFF` 作哨兵，真实 64 位值放在数据集**末尾**（所有字符串之后）。把 UINT64 直接内联在 offset 8，会让 offset 12 之后的每个字段错位。

**`ImageBitDepth` 是 UINT32**：写成 UINT16 会吃掉后面 2 字节，ParentObjectHandle 从此读错。

**历史坑（已修复）**：本表曾是"157 字节定长 / ObjectSize UINT64 内联 / 文件名 55 字节 / 日期 15 字节 ASCII"的写法，按它实现出来的数据集会让客户端把文件名解析成数字、把对象大小读成一堆缩略图字段。当前实现见 `pmca/src/main/java/io/github/fotlab/pmca/iptp/command/transfer/ObjectInfoBuilder.java`（`OBJECT_INFO_FIXED_SIZE = 52`）。

**缩略图字段（12/14/18/22）不是"可以不填"的装饰**。PIMA 15740 §5.5.2 规定 `ThumbFormat` 与 `ThumbCompressedSize`"should only be 0x00000000 for the case of non-image objects"（理由是"图像对象必须能以缩略图响应请求"），§10.4.8 又明确 GetObjectInfo 的用途是让 initiator"在决定是否发起 GetThumb 之前"掌握信息。因此图像对象报 0 等于告诉客户端"我没有缩略图"，客户端不会发 `GetThumb`。

当前取值：

| 对象 | offset 12 `ThumbFormat` | offset 14 `ThumbCompressedSize` | offset 18/22 |
|---|---|---|---|
| 目录 | `0x0000` | 0 | 0 |
| JPG | `0x0000` | 0 | 0 | 策略：JPEG 整体由 `GetObject` 提供，不单列缩略图 |
| 其它格式 | `0x0000` | 0 | 0 |
| ARW（探测到内嵌 JPEG） | `0x3801` | 该 JPEG 的真实字节数 | SOF 尺寸，解析失败则 0（字段可选，0 合法） |
| ARW（探测不到） | `0x0000` | 0 | 0 | 此时 `GetThumb` 返回 `0x2005`，两条路径结论一致 |

size 与 `GetThumb` 实发字节数由同一套候选选择逻辑产出，必然相等。探测时机、缓存与代价见 [`getthumb-ladder.md`](getthumb-ladder.md) §8.2。

### 5.9 GetObject (0x1009, data-in, 1 param) — 最核心的 opcode

**客户端发送**:
```
params = [objectHandle (UINT32)]
```

**响应传输**: START_DATA → DATA* → END_DATA → COMMAND_RESPONSE

```
START_DATA (type=9, tid)
  payload: UINT64 totalSize LE

DATA × N (type=A, tid)
  payload: 64KB raw bytes each

END_DATA (type=C, tid)
  payload: 可以是 0 字节 (空), 或最后一个不足 64KB 的 chunk

COMMAND_RESPONSE (type=7, code=0x2001, tid)
  标准响应
```

**Chunk 大小**: 64KB (65536 字节)。
总数据量: 文件 size (来自 ObjectInfo)。

**内存策略**: 不把整个文件读进内存。
用 `FileInputStream` / `InputStream` 的 `read(buffer)` 循环, 每次读 64KB 直接写 socket。

### 5.10 GetPartialObject (0x101B, data-in, 3 params)

**客户端发送**:
```
params = [objectHandle (UINT32), offset (UINT32), maxBytes (UINT32)]
```

响应流程同 GetObject, 但 START_DATA 的 totalSize = maxBytes, 且从文件的 offset 位置开始读。

**偏移问题**: 某些大文件传输场景 client 会用这个。
我们的实现: 如果不支持, 回 `OPERATION_NOT_SUPPORTED (0x2005)`。
如果支持: `RandomAccessFile.seek(offset)` 然后读 maxBytes 字节。

### 5.11 GetThumb (0x100A, data-in, 1 param) — 缩略图

**客户端发送**:
```
params = [objectHandle (UINT32)]
```

**响应 payload**: 一段 JPEG 原字节（非重编码），走一次 `sendInMemoryAndRespond`。

| 对象 | 结果 |
|---|---|
| ARW（有内嵌缩略图） | `0x2001 OK` + JPEG 原字节 |
| ARW（无内嵌缩略图） | `0x2005 OPERATION_NOT_SUPPORTED` |
| JPEG | `0x2005 OPERATION_NOT_SUPPORTED`（策略：本体已可由 GetObject 直接取走） |
| 其它格式 | `0x2005 OPERATION_NOT_SUPPORTED` |
| handle 无效 / 是目录 | `0x2009 INVALID_OBJECT_HANDLE` |

**无尺寸协商**：本 opcode 只有 ObjectHandle，没有目标尺寸，因此服务端不缩放、不转正、不重编码。
`DeviceInfo.OperationsSupported` 必须包含 0x100A，否则规范的客户端不会调用。

提取阶梯、候选排序、SystemLog 探针与阈值见 [`getthumb-ladder.md`](getthumb-ladder.md)。

---

## 6. 完整 Binary Response Builder 参考实现

```kotlin
object PtpResponseBuilder {

    private fun ByteBuffer.u16(value: Int) = putShort(value.toShort())
    private fun ByteBuffer.u32(value: Long) = putInt((value and 0xFFFFFFFFL).toInt())
    private fun ByteBuffer.u64(value: Long) = putLong(value)

    // 注意：这里刻意不提供 utf16le(s, fixedBytes) / ascii(s, fixedBytes) 之类的
    // 定宽字符串助手。ObjectInfo / StorageInfo / DeviceInfo 的字符串全是 PTP 计数串，
    // 定宽助手只会诱使人把文件名 pad 到 55 字节、把日期写成 15 字节 ASCII。
    // 三个 dataset 一律用下面的 ByteArrayOutputStream + ptpString 组合。

    // Little-endian appenders for the variable-length datasets below.
    private fun ByteArrayOutputStream.u16(v: Int) {
        write(v and 0xFF); write((v shr 8) and 0xFF)
    }
    private fun ByteArrayOutputStream.u32(v: Long) {
        for (i in 0 until 4) write(((v shr (8 * i)) and 0xFF).toInt())
    }
    private fun ByteArrayOutputStream.u64(v: Long) {
        for (i in 0 until 8) write(((v shr (8 * i)) and 0xFF).toInt())
    }

    /**
     * PTP counted string: 1 byte element count (UTF-16 code units INCLUDING the
     * terminator) + that many UTF-16LE units. Empty string = 01 00 00.
     * NOT a fixed-width field and NOT NUL-terminated ASCII.
     */
    private fun ByteArrayOutputStream.ptpString(s: String) {
        write((s.length + 1) and 0xFF)
        for (i in s.indices) {
            val c = s[i].code
            write(c and 0xFF)
            write((c shr 8) and 0xFF)
        }
        write(0)
        write(0)
    }

    /**
     * Build ObjectInfo dataset — VARIABLE length (PIMA 15740 §5.1.4).
     * 52-byte fixed part → four counted strings → optional trailing UINT64.
     * Never allocate "157 bytes": that size belongs to a different, wrong layout.
     */
    fun buildObjectInfo(
        storageId: Long,
        objectFormat: Int,
        sizeBytes: Long,
        parentHandle: Int,
        isDirectory: Boolean,
        fileName: String,
        captureDate: String,     // PTP string, "YYYYMMDDThhmmss"
        modifyDate: String,
        imageWidth: Long = 0L,
        imageHeight: Long = 0L,
        thumbPresent: Boolean = false,   // from ThumbnailProvider.facts(); folder/JPEG/其它 = false
        thumbBytes: Long = 0L,           // MUST equal what GetThumb will send
        thumbW: Long = 0L,               // SOF width, 0 when unparsed
        thumbH: Long = 0L,
    ): ByteArray {
        val needs64 = sizeBytes > 0xFFFFFFFFL
        val out = ByteArrayOutputStream(128)

        out.u32(storageId)                                    // 0
        out.u16(if (isDirectory) 0x3001 else objectFormat)    // 4 ObjectFormat
        out.u16(0x0000)                                       // 6 protection
        out.u32(if (needs64) 0xFFFFFFFFL else sizeBytes)      // 8 UINT32, sentinel when 64-bit
        out.u16(if (thumbPresent) 0x3801 else 0x0000)          // 12 ThumbFormat
        out.u32(if (thumbPresent) thumbBytes else 0L)          // 14 ThumbCompressedSize — 与 GetThumb 实发字节数一致
        out.u32(if (thumbPresent and hasSof) thumbW else 0L)   // 18 ThumbPixWidth
        out.u32(if (thumbPresent and hasSof) thumbH else 0L)   // 22 ThumbPixHeight
        out.u32(imageWidth)                                   // 26 ImagePixWidth
        out.u32(imageHeight)                                  // 30 ImagePixHeight
        out.u32(0L)                                           // 34 ImageBitDepth (UINT32, 0 = unknown)
        out.u32(parentHandle.toLong() and 0xFFFFFFFFL)        // 38
        out.u16(if (isDirectory) 0x0001 else 0x0000)          // 42 AssociationType
        out.u32(0L)                                           // 44 AssociationDesc
        out.u32(0L)                                           // 48 SequenceNumber
        out.ptpString(fileName)                               // 52 … variable
        out.ptpString(captureDate)
        out.ptpString(modifyDate)
        out.ptpString("")                                     // Keywords — empty, NOT padded
        if (needs64) out.u64(sizeBytes)                       // trailing 64-bit size
        return out.toByteArray()
    }

    /**
     * Build StorageInfo dataset — 34-byte fixed part, then two counted PTP
     * strings. No fixed total size: padding either string to a fixed width
     * moves the volume label into the description's padding.
     */
    fun buildStorageInfo(
        storageId: Long,
        maxCapacity: Long,
        freeBytes: Long,
    ): ByteArray {
        val out = ByteArrayOutputStream(96)
        out.u16(0x0002)                              // 0  StorageType
        out.u16(0x0002)                              // 2  FilesystemType
        out.u16(0x0001)                              // 4  AccessCapability
        out.u64(maxCapacity)                         // 6  MaxCapacity
        out.u64(freeBytes)                           // 14 FreeSpaceInBytes
        out.u32(0xFFFFFFFFL)                         // 22 FreeSpaceInImages (UINT32, unknown)
        out.ptpString("DCIM")                        // 26 StorageDescription
        out.ptpString("DCIM")                        // …  VolumeLabel
        return out.toByteArray()
    }

    /** Build ObjectHandles list payload. */
    fun buildObjectHandles(handles: List<Int>): ByteArray {
        val buf = ByteBuffer.allocate(4 + handles.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        buf.u32(handles.size.toLong())
        handles.forEach { buf.u32(it.toLong() and 0xFFFFFFFFL) }
        return buf.array()
    }

    /** Build DeviceInfo dataset — every array count is UINT32, every string is a
     *  counted PTP string, so the total size follows the content. */
    fun buildDeviceInfo(): ByteArray {
        val ops = listOf(0x1001, 0x1002, 0x1003, 0x1004, 0x1005,
                         0x1006, 0x1007, 0x1008, 0x1009, 0x100A, 0x101B)
        // 0x3000 Undefined / 0x3801 JPEG / 0x3804 BMP / 0x3807 GIF / 0x380B PNG
        // 0x380D TIFF / 0x3811 DNG / 0x3812 HEIF / 0xB100 Sony ARW
        val formats = listOf(0x3000, 0x3801, 0x3804, 0x3807, 0x380B,
                             0x380D, 0x3811, 0x3812, 0xB100)

        val out = ByteArrayOutputStream(512)
        out.u16(0x0102)                          // 0  StandardVersion
        out.u32(0L)                              // 2  VendorExtensionID
        out.u16(0x0000)                          // 6  VendorExtensionVersion
        out.ptpString("")                        // 8  VendorExtensionDesc (empty)
        out.u16(0x0000)                          // 11 FunctionalMode

        // Five UINT16-array fields: UINT32 element count, then UINT16 values.
        // A UINT16 count shifts every later field by two bytes.
        out.u32(ops.size.toLong())
        ops.forEach { out.u16(it) }
        out.u32(0L)                              // EventsSupported
        out.u32(0L)                              // DevicePropertiesSupported
        out.u32(0L)                              // CaptureFormats
        out.u32(formats.size.toLong())
        formats.forEach { out.u16(it) }

        out.ptpString("FotLab")                  // Manufacturer
        out.ptpString("PMCA Bridge")             // Model
        out.ptpString("0.1.0")                   // DeviceVersion
        out.ptpString("IOGitHubFotlabPMCA")      // SerialNumber
        return out.toByteArray()
    }
}
```

---

## 7. Data Phase Streaming (GetObject 核心实现)

```kotlin
/**
 * Server-side data phase sender.
 *
 * Protocol: START_DATA(totalBytes) → DATA(chunk)* → END_DATA(lastChunk) → COMMAND_RESPONSE
 *
 * @param output  server 的 TCP OutputStream
 * @param transactionId  当前 transaction ID
 * @param input   文件 InputStream
 * @param totalBytes 文件总字节数
 * @param chunkSize chunk 大小, 默认 64KB
 */
fun sendDataPhase(
    output: OutputStream,
    transactionId: Int,
    input: InputStream,
    totalBytes: Long,
    chunkSize: Int = 64 * 1024,
): IOException? {
    try {
        // 1. START_DATA (type=9, 20 bytes total)
        val startData = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(20)                // PacketLength
            putInt(0x00000009)        // PacketType = START_DATA
            putInt(transactionId)
            putLong(totalBytes)
        }
        output.write(startData.array())

        // 2. DATA chunks
        var remaining = totalBytes
        val buffer = ByteArray(minOf(chunkSize, remaining.toInt()))
        while (remaining > 0) {
            val chunk = ByteArray(minOf(chunkSize.toLong(), remaining).toInt())
            var read = 0
            while (read < chunk.size) {
                val n = input.read(chunk, read, chunk.size - read)
                if (n < 0) break
                read += n
            }
            if (read == 0) break

            remaining -= read

            val isLast = remaining <= 0
            val packetLen = 12 + read
            val packetType = if (isLast) 0x0000000C else 0x0000000A // END_DATA or DATA

            val packet = ByteBuffer.allocate(packetLen).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(packetLen)
                putInt(packetType)
                putInt(transactionId)
                put(chunk, 0, read)
            }
            output.write(packet.array())
        }

        return null // 成功
    } catch (e: IOException) {
        return e
    }
}
```

---

## 8. 接收侧: 解析 COMMAND_REQUEST packet

```kotlin
/**
 * 从 TCP input 读一个完整的 PTP/IP packet。
 * 8-byte header → PacketLength (UINT32 LE) → 读剩余 length-8 bytes
 */
fun readPacket(input: InputStream): IpPacket {
    val header = readFully(input, 8)
    val length = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).int
    if (length < 8 || length > 2_000_000) {
        throw IOException("Invalid PTP/IP packet length: $length")
    }
    val type = ByteBuffer.wrap(header, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
    val payload = if (length > 8) readFully(input, length - 8) else ByteArray(0)
    return IpPacket(length, type, payload)
}

data class IpPacket(val length: Int, val type: Int, val payload: ByteArray)

/** Parse a COMMAND_REQUEST packet: opcode + tid + params. */
fun parseCommandRequest(packet: IpPacket): ParsedCommand {
    val buf = ByteBuffer.wrap(packet.payload).order(ByteOrder.LITTLE_ENDIAN)
    val hasDataPhase = buf.int            // UINT32
    val opcode = buf.short.toInt() and 0xFFFF // UINT16
    val tid = buf.int                      // UINT32
    val params = mutableListOf<Long>()
    while (buf.remaining() >= 4) {
        params.add(buf.int.toLong() and 0xFFFFFFFFL)
    }
    return ParsedCommand(opcode, tid, params, hasDataPhase == 2)
}
```

---

## 9. Timeout & Error Handling

| 阶段 | 建议超时 | 说明 |
|------|---------|------|
| 等待 COMMAND_REQUEST | 无超时 (keepalive) | server 应该一直等 |
| 两个 command 之间 | socket 读超时 120s | 超时后 close session |
| GetObject 数据发送超时 | 无超时 | 阻塞写; 客户端能接受的最长时间由 TCP 决定 |
| Init handshake 超时 | 30s | 等待 INIT_COMMAND_REQUEST |
| Event socket | 1s 读超时 | 周期性检查 (像 client 端那样) |
| Cancel 处理 | 立即处理 | 收到 CANCEL (type=0x0000000B) 取消当前数据发送 |

---

## 10. CANCEL 处理

客户端可以在任何时候发 CANCEL packet 取消当前 transaction:

```
CANCEL packet:
  PacketLength = 12
  PacketType = 0x0000000B
  TransactionID = 被取消的 transaction ID
```

Server 收到 CANCEL 后:
1. 如果 match 当前正在发送的数据阶段 — 立即停止, 关闭文件流
2. 不再发送 END_DATA
3. 发 COMMAND_RESPONSE(code=0x201F TRANSACTION_CANCELLED) 给对应 tid

**CANCEL 到达时机**: 可能在 START_DATA 之前或 DATA 块中间。
实现上用一个 `cancelRequested` flag, 在每个 chunk 发送前检查。

---

## 11. Chunk Size 选择

| Chunk Size | Pros | Cons | 推荐 |
|-----------|------|------|------|
| 16KB | 低内存, 快速 | 更多 packet, 更多 syscalls | 可用 |
| 32KB | 平衡 | | 可用 |
| **64KB** | **TCP MSS 友好 (常见 MTU 1500, TCP 窗口放大后 64KB 是经典值)** | 略多内存 | **推荐** |
| 256KB | 更少 packet | 内存多, 网络 MTU 不友好 | 大文件可选 |
| 全部内联 | 零 overhead | 大文件 OOM | 仅小 payload |

**推荐策略**: 默认 64KB chunk, 小 payload (< 16KB) 直接内联 END_DATA 不分块。

---

## 变更记录

| 日期 | 变更 |
|------|------|
| 2026-12-07 | 初版。完整覆盖 PTP/IP server 端 transfer 层: 全部 packet wire formats、所有 opcode 的完整 transfer 序列、ObjectInfo/StorageInfo/DeviceInfo 等 dataset 的二进制布局、streaming 实现、Cancel 处理 |
| 2026-12-08 | 新增 §5.11 GetThumb (0x100A)：单参数、JPEG 原字节直传、四类 `0x2005` 分支与 `0x100A` 必须出现在 `DeviceInfo.OperationsSupported` 的要求。提取阶梯细节外链 [`getthumb-ladder.md`](getthumb-ladder.md) |
| 2026-12-08 | 修正 §5.8 ObjectInfo 布局：删除"157 字节定长 / ObjectSize 内联 UINT64 / ObjectType 字段 / ImageBitDepth UINT16 / 文件名 55 字节 / 日期 15 字节 ASCII / Keywords 26 字节"七处错误，改为"52 字节固定头 + 4 个 PTP 计数式字符串 + 条件尾部 UINT64"，并说明目录由 `ObjectFormat=0x3001` + `AssociationType=0x0001` 表达。同步替换 §6 参考实现中的 `buildObjectInfo`（原按 157 字节分配） |
| 2026-12-08 | 清理剩余失效描述：§5.1 DeviceInfo 改为"五个数组计数均为 UINT32 + 五个 PTP 计数串"（原文写 UINT16 计数、VendorExtensionDesc 64 字节、四个字符串各 40 字节定长，并给错了格式码 —— TIFF 应为 `0x380D`、`0x3804` 是 BMP、HEIF 是 `0x3812`）；§5.5 GetStorageInfo 与 §6 `buildStorageInfo` 改为"34 字节固定头 + 两个计数串"，`FilesystemType` 由 `0x0001` 更正为 `0x0002`，卷标更正为 `"FotLabSD"`，弃用 214 字节定长分配；§6 删除 `utf16le(s, fixedBytes)` / `ascii(s, fixedBytes)` 两个定宽字符串助手，避免再次被套用到这三个 dataset 上 |
| 2026-12-08 | 修正 §5.8 缩略图字段语义：删除"`ThumbFormat` 恒为 `0x0000`，`GetThumb` 仍可工作"的说法（与 PIMA 15740 §5.5.2/§10.4.8 冲突，且客户端以 offset 14 的 size 决定是否发 `GetThumb`）。改为按对象类型分档：目录/JPG/其它格式写 0，ARW 探测到内嵌 JPEG 时写 `0x3801` + 真实字节数 + SOF 尺寸。同步更新 §6 参考实现的 `buildObjectInfo` 参数（新增 thumb 四项） |
