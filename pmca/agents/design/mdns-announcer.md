# mDNS 应答模块设计（纯被动，不广播）

> 主 app 参考: `app/src/main/kotlin/io/github/fotlab/fotlab/feature/camera/discovery/MdnsProbe.kt` (client 端)

---

## 1. 功能概述

在 UDP 5353 上加入 `224.0.0.251` 组播组，**只回答**点名了本机记录的查询
（`_ptp._tcp.local.` PTR / `PMCA-iPTP._ptp._tcp.local.` SRV / `fotlab-pmca.local.` A），
告诉客户端"这台相机在 `<IP>:15740` 提供 PTP/IP"。

**本模块不主动广播。** 理由见 §5.1：AP 起来到手机接入之间隔了数秒甚至数分钟，
主动 announcement 全部打在空链路上；客户端来了反正要问，一次问答就够。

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
| Instance Name | 固定 `"PMCA-iPTP"`（大小写敏感，见 `MainActivity` 的 `configure(...)`） |
| Instance FQDN | `PMCA-iPTP._ptp._tcp.local.` |
| Host FQDN | `fotlab-pmca.local.` |
| Host Address | 设备当前 IP |
| SRV Port | `15740` (PTP/IP) —— **不是** 5353 |

---

## 3. 注册的记录类型

### 3.1 PTR Record (指向服务实例)

```
Name:      _ptp._tcp.local.
Type:      PTR (12)
TTL:       120 秒
RData:     PMCA-iPTP._ptp._tcp.local.
```

### 3.2 SRV Record (服务地址 + 端口)

```
Name:      PMCA-iPTP._ptp._tcp.local.
Type:      SRV (33)
TTL:       120 秒
RData:
  Priority:  0
  Weight:    0
  Port:      15740          ← PTP/IP 端口；写成 5353 客户端就连不上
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
+4  : QDCOUNT (2)      ← 0（我们发的永远是 answer，不含 questions）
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

### 5.1 为什么不主动广播（本版的决定）

主动 announcement 在本项目里没有收益：

- AP 起来时链路上没有任何客户端。`GROUP_CREATE_SUCCESS` 之后往往要等数秒到数分钟手机才接入，
  这期间的每一次 announcement 都打在空链路上；
- 客户端（主 app 的 `MdnsProbe`）一上来就发 PTR 查询并在 10s 窗口内重试 4 次，
  只要应答器在听，就该被听见；
- 主动发送还带来一个真实的失败模式：`send()` 在接口还没拿到 IP 时报
  “Network is unreachable”，一次性公告就此丢失，于是有了"重播退避"这种补丁。

因此本版**关闭主动广播**：`acquire()` 只 bind + joinGroup + 起 listener，一个字节都不发；
唯一的出站流量是对查询的应答（§6）。这也让 `MdnsAnnouncer` 彻底不再需要定时器 /
`android.os.Handler`，全类只 import `java.*`。

如果将来真机证明"客户端不发查询、只等公告"（不符合 CIPA 发现流程），再单独评审是否恢复广播，
而不是现在预埋。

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

绑定/组播失败时回调 `onFailed` → `MDNS_FAILED` → `MdnsPhase.FAILED`。
旧实现 `acquire()` 直接 return，状态永远停在 `STARTING`，屏幕上没有任何线索。
若 5353 被系统 dnsmasq 占用，则退化为临时源端口继续**应答**（日志明确标注 degraded）。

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
- 退化为临时源端口继续应答，并在日志里标注 `(degraded)`；
- 不要静默停在 `STARTING` —— 要么 `ANNOUNCING`（正在应答），要么 `MDNS_FAILED`。

**测试**: 在设备上执行 `netstat -ulnp | grep 5353` 查看占用情况。

### 7.1 报文细节（曾经导致互通失败）

| 字段 | 正确值 | 说明 |
|------|--------|------|
| Header ID | `0` | mDNS 响应 ID 必须为 0；旧实现的 `0xDEAD` 会被严格解析器丢弃 |
| PTR CLASS | `0x0001` | PTR 是共享记录，**不能**带 cache-flush 位 |
| SRV/A CLASS | `0x8001` | 唯一记录，带 cache-flush 位 |
| SRV target | `fotlab-pmca.local.` | 必须是 FQDN；裸标签 `fotlab-pmca` 无法被真实 mDNS 客户端解析 |
| SRV port | `15740` | 必须是 PTP/IP 端口；写成 5353（mDNS 自己的端口）客户端必然连不上 |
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

## 9. 核心流程（与 `MdnsAnnouncer.java` 一致）

```
acquire()                          ← MDNS_START(ip) 之后由 MainActivity 调用
  ├─ running 已为 true ?  ── 是 ──▶ 直接返回（重复 MDNS_START 无副作用）
  ├─ ip == null ?        ── 是 ──▶ info "no endpoint yet"，返回（onResume 的正常情况）
  ├─ 组装 response packet（PTR + SRV + A，SRV port = 15740）
  └─ startResponder()
        ├─ MulticastSocket(null) → setReuseAddress(true) → bind(5353) → setTimeToLive(255)
        ├─ ensureInterface()：按 ip 反查接口 → setNetworkInterface + joinGroup
        ├─ 起 listener 线程
        └─ callback.onStarted()  → MDNS_STARTED → ANNOUNCING

listenerLoop()                     ← 独立线程，receive + 处理
  └─ handleIncoming(data, from, fromPort)
        ├─ 是 response ? 丢弃
        ├─ qdCount <= 0 ? 丢弃
        ├─ asksForUs()：问题名 ∈ {_ptp._tcp.local, PMCA-iPTP._ptp._tcp.local, fotlab-pmca.local}
        └─ 回 response packet
              源端口 5353 → 组播回 224.0.0.251:5353
              其他端口   → 单播回 from:fromPort
              日志: "answered query from <ip>:<port> (SRV port 15740)"

release()                          ← MDNS_STOP / 端点撤销
  ├─ running=false，取走 socket/listener/lock 引用
  ├─ leaveGroup + socket.close()（唤醒 receive）
  └─ join listener → callback.onStopped() → MDNS_STOPPED → STOPPED
```

**没有定时器、没有重播队列**：整个类只有 listener 一个线程，加上调用方的同步方法。

---

## 10. 报文构建（`MdnsRecords.buildResponse`）

```
buildResponse(instanceName, hostname, port, ip, ttl)   ← ttl 默认 120
  ├─ header: ID=0, FLAGS=0x8400, QD=0, AN=3
  ├─ PTR  _ptp._tcp.local.              → PMCA-iPTP._ptp._tcp.local.      (CLASS_IN)
  ├─ SRV  PMCA-iPTP._ptp._tcp.local.    → fotlab-pmca.local. : port      (CLASS_IN_FLUSH)
  └─ A    fotlab-pmca.local.            → ip                             (CLASS_IN_FLUSH)
```

`qualify()` 把 `fotlab-pmca` 补成 `fotlab-pmca.local.`；`parseIpv4()` 拒绝非四段地址。
`MdnsAnnouncer.configure()` 另有一道保险：`port <= 0` 或 `port == 5353` 时记 error 并改用
`15740`，绝不把 mDNS 端口当成 PTP 端口写进 SRV。

---

## 11. IP 地址变化处理

`configure(instance, host, port, ip)` 是唯一入口。运行中再次调用且 IP 变化时：

1. 重建 response packet（新 A 记录）；
2. 离开旧接口的组播组，按新 IP 反查接口并重新 join；
3. **不发送任何东西**（没有公告可发），也**不重建 socket、不停 listener**，所以状态机不会看到
   一对虚假的 `STOPPED/STARTED`。

`configure(..., ip = null)`（端点撤销）会直接 `release()`，避免继续用失效地址应答。

对照 Reducer：新端点只在 mDNS 轴空闲（`STOPPED`/`FAILED`）时才置 `STARTING`；
已经 `ANNOUNCING` 时保持原相位，`MDNS_START` 只触发 socket 重新订阅。

**成员关系的兜底重试**：`AP_READY` 可能比接口真正拿到地址更早到达，此时 `ensureInterface()`
只能挂在"某个可用链路"上（`boundAddress` 留空）。因为已经没有公告线程去重试，listener 用
`setSoTimeout(1000)` 的 1 秒空转做重试：`SocketTimeoutException` → `ensureInterface(local)`，
一旦接口真的拥有了该地址就升级绑定并 `joinGroup`，日志由 `best-effort interface …` 变成
`joined group on <iface> ip=<ip>`。已绑定时该调用是空操作，代价只是一次
`NetworkInterface.getByInetAddress`。

---

## 12. 多接口情况

设备上可能同时有多个网络接口 (WiFi + USB + 以太网)。策略：**只在实际持有
公告 IP 的那个接口上发送**。`NetworkInterface.getByInetAddress(ip)` 直接给出答案；
若地址尚未分配（刚建组），退化为第一个 up 且非 loopback 的接口，并在后续重播时重试。
AP 与 STA 都只有 WiFi 一个相关接口，因此该策略对两种模式一致。

---

## 13. 与主 app MdnsProbe 的互操作性验证

我们实现的应答必须让主 app 的 `MdnsProbe.probe()` 能发现我们。

主 app `MdnsProbe` 解析逻辑:
1. 查 `_ptp._tcp.local.` PTR → 提取 instance name
2. 查 SRV → 提取 port 和 target
3. 查 A → 提取 IP
4. 合并成 `DiscoveredIpDevice(host, name, port, sources=["mdns"])`

我们的应答格式只要符合这个解析流程即可被主 app 发现。两处必须对齐：

- **SRV port** 是 15740。客户端在拿不到 SRV 时的兜底也改成 15740
  （`MdnsProbe.DEFAULT_PTP_PORT`），此前兜底用的是 mDNS 端口 5353，一旦 SRV 被丢就会
  返回"相机在 5353 上跑 PTP"这种不可能的结果。
- **instance name** 是 `PMCA-iPTP`（大小写敏感）；客户端把它 `substringBefore('.')` 后
  作为显示名传入 `BrandMatcher`，不做大小写归一。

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
| 2026-12-08 | 改为纯被动应答：关闭主动广播（含 §8.3 重播队列与 `android.os.Handler` 定时器），`acquire()` 只 bind + joinGroup + 起 listener，出站流量仅限对查询的应答；instance name `FotLab` → `PMCA-iPTP`（区分大小写）；明确 SRV port 必须是 15740，并在 `configure()` 里拒绝 `port == 5353`；主 app `MdnsProbe` 的兜底端口从 5353 改为 `DEFAULT_PTP_PORT = 15740`。§1/§2/§3/§5.1/§7.1/§9/§10/§11/§13 同步改写 |
