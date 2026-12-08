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
| Instance Name | 固定 `"FotLab"`（见 `MainActivity` 的 `configure(...)`） |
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
RData:     FotLab._ptp._tcp.local.
```

### 3.2 SRV Record (服务地址 + 端口)

```
Name:      FotLab._ptp._tcp.local.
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
+0  : ID (2)           ← 必须为 0（mDNS 规范；不要复制查询 ID，也不要填魔数）
+2  : FLAGS (2)        ← Response flag + Opcode=0 + Rcode=0
+4  : QDCOUNT (2)      ← 通常 0 (我们主动发 announcement, 无 questions)
+6  : ANCOUNT (2)      ← 回答区记录数
+8  : NSCOUNT (2)      ← authority 区 (通常 0)
+10 : ARCOUNT (2)      ← additional 区 (通常 0)
+12 : Answers...
```

响应查询时:
- ID 填 `0`（mDNS 的 response ID 必须为 0；旧实现复制/魔数都会让严格解析器丢弃）
- FLAGS: `0x8400` (QR=1 Response, AA=1 Authoritative, RD=0, RA=0, Opcode=0, Rcode=0)

---

## 5. 启动时机与模式无关性（实现契约）

mDNS 的输入只有一个：**当前链路的 IPv4 端点**。Reducer 在 WiFi 进入 ready 的同一次
迁移里给出 `MDNS_START(ip)`：

| 迁移 | 端点来源 | mDNS 轴 |
|------|----------|---------|
| `GROUP_PENDING → AP_READY`（`WIFI_GROUP_OK`） | `192.168.122.1`（Sony 固定 GO 地址） | `STARTING`（若已在 `ANNOUNCING` 则保持） |
| `STA_CONNECTING → STA_READY`（`WIFI_STA_IP`，预留） | DHCP 租约 | 同上 |

因此 **mDNS 不是在“进入 hotap 之后”才被动打开，而是在 AP_READY 的同一次状态迁移中
就被 `MDNS_START(ip)` 拉起**；STA 接通后走同一条 effect，不需要改 `MdnsAnnouncer`。
`MdnsAnnouncer` 不读 `WifiPhase`，只按 IP 解析出接口。

### 5.1 为什么启动要延迟重播

`GROUP_CREATE_SUCCESS` 只说明 group 建好了，**不保证接口已经拿到 192.168.122.1**。
此时 `send()` 常因 “Network is unreachable” 失败，一次性 announcement 就此丢失。
因此实现按 RFC 6762 §8.3 重播：1s → 2s → 4s → 8s → 16s → 32s → 60s，之后每 60s，
并且每次发送前惰性解析出口接口（`ensureInterface`），地址一就绪立刻发得出去。

### 5.2 为什么必须 joinGroup（并且**不要**引入 Android 框架组件）

只 bind UDP/5353 的普通 `DatagramSocket` 不会订阅 `224.0.0.251`，组播查询根本进不到这个
socket。加入组播组才是必要且充分的那一步——这正是"mDNS 不通、但屏幕上的 IP 能连"的成因。

早期草稿曾引入 `WifiManager.MulticastLock` + `CHANGE_WIFI_MULTICAST_STATE`，现已全部移除：

| 组件 | `agents/struct/PMCADEMO-API-INVENTORY.md` 证据 | 结论 |
|------|-----------------------------------------------|------|
| `android.net.wifi.WifiManager` | §四 4.1，`WifiActivity.java:34` `getSystemService` | 类本身有先例 |
| `WifiManager.MulticastLock` / `createMulticastLock()` | 无（§六 负证据也没有，属"无先例"） | **不引入** |
| `android.permission.CHANGE_WIFI_MULTICAST_STATE` | 无（§五 只有 5 条权限） | **不引入** |

实现层面的理由同样成立：本仓 AP 模式下**相机就是热点**，组播/省电过滤是 STA 侧的驱动行为；
`MdnsAnnouncer` 因此只依赖 JDK 的 `java.net.MulticastSocket`，同一份代码在 STA 接通后无需
再加锁或加权限。若未来 STA 实测确有过滤，再按 struct 核实过的组件单独评审，而不是在这里预埋。

### 5.3 失败必须可见

绑定/组播/announcement 失败时回调 `onFailed` → `MDNS_FAILED` → `MdnsPhase.FAILED`。
旧实现 `acquire()` 直接 return，状态永远停在 `STARTING`，屏幕上没有任何线索。
若 5353 被系统 dnsmasq 占用，则退化为临时源端口继续 announcement（日志明确标注 degraded）。

---

## 6. 被动响应查询

监听 UDP socket，解析收到的 DNS query，**只回答点名了本机记录的查询**
（`_ptp._tcp.local` / `<instance>._ptp._tcp.local` / `<host>.local`），
回复内容就是 PTR + SRV + A 的组合包。

回包目的地按查询源端口区分：

| 查询源端口 | 回复方式 | 典型来源 |
|-----------|---------|---------|
| `5353` | 组播到 `224.0.0.251:5353` | 标准 mDNS 解析器（Bonjour / NsdManager） |
| 其他（临时端口） | 单播回源地址:源端口 | 一次性 probe（fotlab 主 app 的 `MdnsProbe`） |

---

## 7. Socket 配置

```java
// 只用 JDK：绑定 5353，并真正加入组播组；出口接口由“当前端点 IP”反查得到，
// 因此 AP（192.168.122.1）与 STA（DHCP）走完全相同的代码。
// 不引入 WifiManager / MulticastLock / CHANGE_WIFI_MULTICAST_STATE（见 5.2）。
MulticastSocket socket = new MulticastSocket(null);
socket.setReuseAddress(true);                 // 必须在 bind 之前
socket.bind(new InetSocketAddress(5353));
socket.setTimeToLive(255);

NetworkInterface nif = NetworkInterface.getByInetAddress(advertisedAddress);
socket.setNetworkInterface(nif);
socket.joinGroup(new InetSocketAddress(InetAddress.getByName("224.0.0.251"), 5353), nif);
```

**注意**: Android PMCA 环境下端口 5353 可能被系统 dnsmasq 占用。
如果绑定失败:
- 退化为临时源端口继续 announcement，并在日志里标注 `(degraded)`；
- 不要静默停在 `STARTING` —— 要么 `ANNOUNCING`，要么 `MDNS_FAILED`。

**测试**: 在设备上执行 `netstat -ulnp | grep 5353` 查看占用情况。

### 7.1 报文细节（曾经导致互通失败）

| 字段 | 正确值 | 说明 |
|------|--------|------|
| Header ID | `0` | mDNS 响应 ID 必须为 0；旧实现的 `0xDEAD` 会被严格解析器丢弃 |
| PTR CLASS | `0x0001` | PTR 是共享记录，**不能**带 cache-flush 位 |
| SRV/A CLASS | `0x8001` | 唯一记录，带 cache-flush 位 |
| SRV target | `fotlab-pmca.local.` | 必须是 FQDN；裸标签 `fotlab-pmca` 无法被真实 mDNS 客户端解析 |
| TTL | 120s | 地址会在 AP ↔ STA 之间变化 |

客户端侧 `MdnsProbe` 必须用 `clazz & 0x7FFF == 1` 判断，否则 `0x8001` 的 SRV/A 会被整条丢掉
（此前主 app 正是这样把本机广播全部忽略的）。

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

`configure(instance, host, port, ip)` 是唯一入口。运行中再次调用且 IP 变化时：

1. 重建 announcement packet（新 A 记录）；
2. 离开旧接口的组播组，按新 IP 反查接口并重新 join；
3. 立即重播一次 —— **不重建 socket、不停 listener**，所以状态机不会看到
   一对虚假的 `STOPPED/STARTED`。

对照 Reducer：新端点只在 mDNS 轴空闲（`STOPPED`/`FAILED`）时才置 `STARTING`；
已经 `ANNOUNCING` 时保持原相位，`MDNS_START` 仅触发重播。

---

## 12. 多接口情况

设备上可能同时有多个网络接口 (WiFi + USB + 以太网)。策略：**只在实际持有
公告 IP 的那个接口上发送**。`NetworkInterface.getByInetAddress(ip)` 直接给出答案；
若地址尚未分配（刚建组），退化为第一个 up 且非 loopback 的接口，并在后续重播时重试。
AP 与 STA 都只有 WiFi 一个相关接口，因此该策略对两种模式一致。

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
| 2026-12-08 | 阶段审计与修复：确认 `MDNS_START(ip)` 在 `AP_READY` 同一次迁移中发出（hotap 进入即启用）；启动改为端点驱动 + 延迟重播；socket 改为 `MulticastSocket` 并 joinGroup；修正 Header ID（0）、PTR cache-flush（去掉）、SRV target FQDN、TTL 120s；新增 `MDNS_FAILED` 可见失败；主 app `MdnsProbe` 解析按 `clazz & 0x7FFF` 判断 |
| 2026-12-08 | 撤回 Android 框架依赖：删除 `Context`/`WifiManager.MulticastLock`/`CHANGE_WIFI_MULTICAST_STATE`，`MdnsAnnouncer()` 恢复无参构造。依据：`agents/struct` 中 `MulticastLock` 与该权限均无先例；AP 模式下组播过滤属 STA 侧行为。§5.2 / §7 同步改写 |
