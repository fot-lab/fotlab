# mDNS 服务广播模块设计

> 主 app 参考: `app/src/main/kotlin/io/github/fotlab/fotlab/feature/camera/discovery/MdnsProbe.kt` (client 端)

---

## 1. 功能概述

在 UDP 5353 socket 上，主动响应来自网络上其他设备 (如 fotlab 主 app) 发出的 `_ptp._tcp.local.` PTR 查询，
宣告本设备是一个 PTP/IP 服务提供者。

**与主 app `MdnsProbe.kt` 的关系:**
- `MdnsProbe` = **client** 端: 发查询，收响应
- `MdnsAnnouncer` = **server** 端: 收查询，发响应 (本文档)

---

## 2. mDNS 核心规则速查

| 维度 | 值 |
|------|-----|
| Multicast Address | `224.0.0.251` |
| Port | `5353` |
| Protocol | UDP |
| Service Name | `_ptp._tcp.local.` |
| Instance Name | 设备名 (例: `"FotLab PMCA"`) |
| Instance FQDN | `<instance>. _ptp._tcp.local.` |
| Host FQDN | `<hostname>.local.` |
| Host Address | 设备当前 IP |
| Port | `15740` (PTP/IP) |

---

## 3. 注册的记录类型

### 3.1 PTR Record (指向服务实例)

```
Name:      _ptp._tcp.local.
Type:      PTR (12)
TTL:       120 秒
RData:     FotLab\032PMCA._ptp._tcp.local.
```

### 3.2 SRV Record (服务地址 + 端口)

```
Name:      FotLab\032PMCA._ptp._tcp.local.
Type:      SRV (33)
TTL:       120 秒
RData:
  Priority:  0
  Weight:    0
  Port:      15740
  Target:    fotlab-pmca.local.
```

### 3.3 A Record (主机地址)

```
Name:      fotlab-pmca.local.
Type:      A (1)
TTL:       120 秒
RData:     <设备当前 IP, 如 192.168.122.1>
```

可选 AAAA Record (IPv6)，如果设备有 IPv6 地址。

---

## 4. DNS Message 格式

每个 UDP packet 是一个完整的 DNS message，最多 9000 字节 (mDNS 限制)。

```
+0  : ID (2)           ← 响应查询时填入查询包的 ID
+2  : FLAGS (2)        ← Response flag + Opcode=0 + Rcode=0
+4  : QDCOUNT (2)      ← 通常 0 (我们主动发 announcement, 无 questions)
+6  : ANCOUNT (2)      ← 回答区记录数
+8  : NSCOUNT (2)      ← authority 区 (通常 0)
+10 : ARCOUNT (2)      ← additional 区 (通常 0)
+12 : Answers...
```

响应查询时:
- 复制查询包的 ID 到响应包
- FLAGS: `0x8400` (QR=1 Response, AA=1 Authoritative, RD=0, RA=0, Opcode=0, Rcode=0)

---

## 5. 主动 Announcement (Gratuitous mDNS)

启动时，在 UDP socket 上主动发送一个包含全部 3 条记录的 announcement packet。
这让新连接的设备立刻能发现我们，而不用等查询超时。

间隔:
- 启动时: 立即发 1 次
- 首次 announcement 后: 1s → 2s → 4s → 8s 指数退避到 1 分钟重复

---

## 6. 被动响应查询

监听 UDP socket，解析收到的 DNS query，判断是否包含 `_ptp._tcp.local.` 的 PTR question。
如果是，构造包含 PTR + SRV + A 的 response packet 回发。

---

## 7. Socket 配置

```kotlin
class MdnsAnnouncer {
    private var socket: DatagramSocket? = null
    
    private fun openSocket() {
        // 绑定到 5353，不加入 multicast group (发送单播响应足够)
        socket = DatagramSocket(5353)
        socket!!.soTimeout = 1000L
    }
}
```

**注意**: Android PMCA 环境下端口 5353 可能被系统 dnsmasq 占用。
如果绑定失败:
- 尝试换一个 source port (由系统分配)，响应发往查询的源地址
- 或者检查是否可以杀掉系统 dnsmasq

**测试**: 在设备上执行 `netstat -ulnp | grep 5353` 查看占用情况。

---

## 8. DNS Name 编解码

复用主 app `MdnsProbe.kt` 的逻辑:

### 8.1 编码

```kotlin
fun encodeName(name: String): ByteArray {
    val out = ByteArrayOutputStream()
    name.trimEnd('.').split('.').forEach { label ->
        if (label.isEmpty()) return@forEach
        out.write(label.length.coerceAtMost(63))
        out.write(label.toByteArray(StandardCharsets.US_ASCII))
    }
    out.write(0) // root terminator
    return out.toByteArray()
}
```

### 8.2 解码 (含 RFC 1035 compression pointers)

```kotlin
fun decodeName(raw: ByteArray, start: Int): Pair<String, Int> {
    // 与 MdnsProbe.decodeName() 相同实现
}
```

---

## 9. mDNS Announcer 核心流程

```kotlin
class MdnsAnnouncer(
    private val instanceName: String = "FotLab PMCA",
    private val hostname: String = "fotlab-pmca",
    private val servicePort: Int = 15740,
) {
    private var socket: DatagramSocket? = null
    private var running = false
    
    fun start(deviceIp: String) {
        openSocket()
        running = true
        
        // 主动 announcement
        scope.launch { sendAnnouncement(deviceIp) }
        
        // 查询监听 loop
        scope.launch { listenLoop(deviceIp) }
    }
    
    fun stop() {
        running = false
        socket?.close()
        socket = null
    }
    
    private suspend fun listenLoop(deviceIp: String) {
        while (running) {
            val buffer = ByteArray(9000)
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket!!.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            }
            
            val queryHost = packet.address
            val queryPort = packet.port
            val queryData = buffer.copyOf(packet.length)
            
            if (isPtpQuery(queryData)) {
                val response = buildResponse(queryData, instanceName, hostname, deviceIp, servicePort)
                socket!!.send(DatagramPacket(response, response.size, queryHost, queryPort))
            }
        }
    }
    
    private suspend fun sendAnnouncement(deviceIp: String) {
        // 发往 multicast group
        val addr = InetAddress.getByName("224.0.0.251")
        val announcement = buildAnnouncement(instanceName, hostname, deviceIp, servicePort)
        
        // 指数退避重发
        val delays = listOf(0, 1000, 2000, 4000, 8000, 16000, 30000, 60000)
        for (delay in delays) {
            if (!running) return
            delay(delay)
            socket?.send(DatagramPacket(announcement, announcement.size, addr, 5353))
        }
    }
}
```

---

## 10. Packet Builder

```kotlin
object MdnsRecords {
    /** 构建主动 announcement (无 questions) */
    fun buildAnnouncement(
        instanceName: String,
        hostname: String,
        ip: String,
        port: Int,
    ): ByteArray { ... }
    
    /** 构建查询响应 */
    fun buildResponse(
        query: ByteArray,
        instanceName: String,
        hostname: String,
        ip: String,
        port: Int,
    ): ByteArray { ... }
    
    private fun buildPtrRecord(instanceName: String): ByteArray { ... }
    private fun buildSrvRecord(instanceName: String, hostname: String, port: Int): ByteArray { ... }
    private fun buildARecord(hostname: String, ip: String): ByteArray { ... }
}
```

---

## 11. IP 地址变化处理

WiFi 模式切换时 IP 会变化。`MdnsAnnouncer` 需要监听这个变化:

```kotlin
class MdnsAnnouncer {
    private var currentIp: String? = null
    
    fun updateIp(newIp: String) {
        if (newIp != currentIp) {
            currentIp = newIp
            sendAnnouncement(newIp) // 用新 IP 重新发 announcement
        }
    }
}
```

---

## 12. 多接口情况

设备上可能同时有多个网络接口 (WiFi + USB + 以太网)。mDNS 应该在所有可到达的接口上都发 announcement。

简化策略: **只在 WiFi 接口上发**。WiFi AP 模式下设备只有一个接口；STA 模式下也是。
PMCA 设备通常不会同时有多个活跃网络接口。

---

## 13. 与主 app MdnsProbe 的互操作性验证

我们实现的 announcement 必须让主 app 的 `MdnsProbe.probe()` 能发现我们。

主 app `MdnsProbe` 解析逻辑:
1. 查 `_ptp._tcp.local.` PTR → 提取 instance name
2. 查 SRV → 提取 port 和 target
3. 查 A → 提取 IP
4. 合并成 `DiscoveredIpDevice(host, name, port, sources=["mdns"])`

我们的 announcement 格式只要符合这个解析流程即可被主 app 发现。

---

## 14. 替代方案: 使用 JmDNS

| 方案 | 代码量 | 依赖 | 可靠性 | 推荐 |
|------|-------|------|--------|------|
| 自实现 (本文档) | ~300 行 | 零 | 够用 (mDNS 协议简单) | ✅ |
| JmDNS | 0 行 | ~200KB jar | 高, 成熟度好 | 备选 |
| NsdManager | 0 行 | 无, Android 标准 API | 不够灵活 | ❌ |

**推荐自实现** — 协议简单，代码量可控，与主 app client 端对称。

---

## 变更记录

| 日期 | 变更 |
|------|------|
| 2026-12-07 | 初版，覆盖 mDNS 记录类型、announcement + 响应、Socket 配置、与主 app 互操作性 |
