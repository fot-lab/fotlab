# PMCA App 状态管理重构设计

- 状态: Draft
- 基准: `558feea`
- 关联审计: [`pmca/agents/review/LIFECYCLE-STATE-AUDIT.md`](../review/LIFECYCLE-STATE-AUDIT.md)
- 适用范围: `pmca/src/main/java/io/github/fotlab/pmca/**`
- 兼容约束: Java 6 / Android API 10 / 无 androidx / 无 lambda

---

## 0. 设计立场

**现有主干不是权威。** 本设计从状态管理第一性原理重新推导：先定义"什么状态是合法的、谁能改变它、改变时必然产生什么副作用"，再把现有代码迁移到该模型。审计文档中的 A1–A12 是本设计的输入缺陷清单，不是本设计的约束来源。

> 审计（现状）↔ 本设计（目标）的对照见第 8 节。

---

## 1. 五条核心原则

| # | 原则 | 含义 | 违反时的典型症状 |
| --- | --- | --- | --- |
| P1 | **单一事实源** | 全局只有 `StateStore` 持有一份 `BridgeState`；任何组件不得保存与之冲突的副本状态 | `apRequested` 与 `mode` 不同步（A9） |
| P2 | **不可变快照** | `BridgeState` 全部字段 `final`；迁移返回新对象，不原地改 | 观察者读到半更新状态 |
| P3 | **纯归约** | `Reducer.apply(state, event)` 不碰 IO、不碰 Android API、不看时钟；相同输入必得相同输出 | 无法静态验证状态合法性（A2/A3） |
| P4 | **Effect 分离** | 归约只产出 `Effect[]`；IO / 广播 / 线程 / socket 由唯一的 `EffectExecutor` 执行 | 副作用散落在回调里，顺序不可控（A1/A7） |
| P5 | **显式资源域** | 每个可关闭对象实现 `Resource`；`LifecycleScope` 按注册**逆序**释放，幂等 | 端口不释放、Receiver 泄漏（A1/A4） |

推论：**事件是唯一入口**。生命周期回调、广播、UI 点击、socket 结果，一律先转成 `BridgeEvent` 再进 Store。

---

## 2. 状态模型

### 2.1 五条正交状态轴

```
service : NEW ─▶ CREATED ─▶ RUNNING ─▶ STOPPING ─▶ DESTROYED
wifi    : OFF ─▶ ENABLE_PENDING ─▶ GROUP_PENDING ─▶ AP_READY
             ─▶ STA_CONNECTING ─▶ STA_READY ─▶ FAILED
             └─(任意)─▶ OFF
ptp     : STOPPED ─▶ STARTING ─▶ LISTENING ─▶ STOPPING ─▶ STOPPED
mdns    : STOPPED ─▶ STARTING ─▶ ANNOUNCING ─▶ STOPPING ─▶ STOPPED
                     └─(socket/组播失败)─▶ FAILED ─(新端点)─▶ STARTING
apo     : NORMAL ◀─▶ SUPPRESSED
```

> `MdnsPhase.ANNOUNCING` 名字保持不动（轴的历史名），语义是"**正在应答查询**"：
> `MdnsAnnouncer` 不主动广播，`ANNOUNCING` 只表示 socket 已 up、已 join 组播组、listener 在跑。

**关键决策 D1**：取消 `apRequested` 这类"影子布尔"。用 `wifi == ENABLE_PENDING` 直接表达"用户请求了 AP 但 GO 尚未起来"。重复的 `DIRECT_STATE_ENABLED` 在 `GROUP_PENDING/AP_READY` 下被归约器忽略，天然幂等。

**关键决策 D2**：`GROUP_CREATE_SUCCESS` 只在 `wifi == GROUP_PENDING` 时有效。服务销毁时先归约 `WIFI_STOP_REQUESTED → OFF`，之后到达的迟到广播因相位不匹配被丢弃 —— 迟到的广播无法把状态改回 AP（修 A9）。

### 2.2 不可变快照字段

```
BridgeState (all final)
  service   ServicePhase
  wifi      WifiPhase
  ptp       PtpPhase
  mdns      MdnsPhase
  apo       ApoPhase
  ssid      String?       // 仅 AP_READY / STA_READY 有值
  ip        String?       // 仅 AP_READY / STA_READY 有值
  revision  long          // 每次成功迁移 +1，观察者用它去重
```

不变量（Reducer 出口断言）：
- `service == DESTROYED` ⇒ `ptp == STOPPED && mdns == STOPPED && wifi == OFF && apo == NORMAL`
- `ip != null` ⇒ `wifi == AP_READY || wifi == STA_READY`
- `apo == SUPPRESSED` ⇒ `wifi == AP_READY || wifi == GROUP_PENDING`
- 任意两状态的 `revision` 严格递增

### 2.3 事件目录（唯一输入）

| 事件 | 来源 | 允许的前置相位 | 结果 |
| --- | --- | --- | --- |
| `SERVICE_CREATE` | MainActivity.onCreate（Activity-only 架构，无 Service） | NEW / DESTROYED | CREATED（所有轴归零） |
| `SERVICE_START` | MainActivity.onResume | CREATED | RUNNING + 启动效果 |
| `SERVICE_STOP` | Menu「Exit」/ BACK 键 / onDestroy | 非 DESTROYED | STOPPING + 全量释放效果（含 DISABLE_AP / MDNS_STOP / APO_RESTORE / ACTIVITY_EXIT） |
| `SERVICE_DESTROYED` | MainActivity.onDestroy 末尾 | STOPPING | DESTROYED |
| `UI_AP_REQUEST` | MainActivity「WiFi AP」行（OFF 方向） | RUNNING | ENABLE_PENDING + ENABLE_AP |
| `UI_AP_STOP` | MainActivity「WiFi AP」行（ON 方向） | RUNNING 且 wifi ∈ {ENABLE_PENDING, GROUP_PENDING, AP_READY, FAILED} | OFF + MDNS_STOP + DISABLE_AP + APO_RESTORE（**不退出 App**） |
| `UI_STOP_ALL` | MainActivity.requestExit | 任意 | SERVICE_STOP 路径 |
| `WIFI_DIRECT_ENABLED` | Monitor 广播 | ENABLE_PENDING | GROUP_PENDING + START_GO |
| `WIFI_GROUP_OK(ssid,ip)` | Monitor 广播 | GROUP_PENDING | AP_READY + APO_SUPPRESS + MDNS_START |
| `WIFI_GROUP_FAIL` | Monitor 广播 / enableAp 失败 | ENABLE_PENDING 或 GROUP_PENDING | FAILED + APO_RESTORE |
| `WIFI_STA_IP(ssid,ip)` | Monitor 广播 | STA_CONNECTING | STA_READY + MDNS_START（STA 轴保留但无生产触发，DirectManager 无 infra-STA） |
| `PTP_LISTENING` | PtpIpServer 回调 | STARTING | LISTENING |
| `PTP_STOPPED` | PtpIpServer 回调 | STOPPING | STOPPED |
| `MDNS_STARTED` | MdnsAnnouncer 回调 | STARTING | ANNOUNCING |
| `MDNS_FAILED` | MdnsAnnouncer 回调（绑定/组播/锁失败） | STARTING / ANNOUNCING | FAILED（STOPPING 下忽略） |
| `MDNS_STOPPED` | MdnsAnnouncer 回调 | STOPPING | STOPPED |

**关键决策 D3**：事件携带必要数据（ssid/ip），Reducer 不调用 `IpAddressProvider` 等外部读取函数。这样归约可复现、可静态推导。

### 2.4 Effect 目录（唯一输出）

```
DISPLAY_HOLD_START / DISPLAY_HOLD_STOP
WIFI_MONITOR_ACQUIRE / WIFI_MONITOR_RELEASE
WIFI_ENABLE_AP / WIFI_DISABLE_AP / WIFI_START_GO
PTP_START / PTP_STOP
MDNS_START(ip) / MDNS_STOP
APO_SUPPRESS / APO_RESTORE
ACTIVITY_EXIT                 // 让 Activity finish()（执行器会判 isFinishing 防重入）
UI_RENDER                     // 通知观察者刷新
```

Effect 由 `EffectExecutor.execute(Effect[], BridgeState)` 按数组顺序执行。执行器是**唯一**允许调用 socket/线程/广播/Notification 的地方。

---

## 3. 转换表（核心迁移）

```
(NEW|DESTROYED, SERVICE_CREATE)      → CREATED（所有轴归零；退出后再次启动靠这条再武装）
(CREATED,       SERVICE_START)       → RUNNING   + [DISPLAY_HOLD_START, WIFI_MONITOR_ACQUIRE, PTP_START, UI_RENDER]
(RUNNING,       UI_AP_REQUEST)       → ENABLE_PENDING + [WIFI_ENABLE_AP, UI_RENDER]
(ENABLE_PENDING,WIFI_DIRECT_ENABLED) → GROUP_PENDING + [WIFI_START_GO, UI_RENDER]
(GROUP_PENDING, WIFI_GROUP_OK)       → AP_READY    + [APO_SUPPRESS, MDNS_START(ip), UI_RENDER]   // mdns → STARTING（已 ANNOUNCING 则保持）
(ENABLE_PENDING|GROUP_PENDING, WIFI_GROUP_FAIL) → FAILED + [APO_RESTORE, UI_RENDER]
(AP_READY,      WIFI_STA_IP)         → STA_READY   + [MDNS_START(ip), UI_RENDER]   // 预留，无生产触发
(AP_READY|…,    UI_AP_STOP)          → OFF         + [MDNS_STOP, WIFI_DISABLE_AP, APO_RESTORE, UI_RENDER]
(任意,         SERVICE_STOP)        → STOPPING    + [MDNS_STOP, WIFI_DISABLE_AP, APO_RESTORE, ACTIVITY_EXIT, UI_RENDER]
(STOPPING,     SERVICE_DESTROYED)    → DESTROYED

// 迟到的/重复的广播：原状态返回，effects 为空
(AP_READY,      WIFI_GROUP_OK)       → 原状态 + []
(OFF,           WIFI_GROUP_OK)       → 原状态 + []
(STOPPING,      WIFI_DIRECT_ENABLED) → 原状态 + []
```

`SERVICE_STOP` 的**资源释放**由 `LifecycleScope.release()` 在 `onPause` 逆序统一执行；Effect 只负责停子系统（AP/mDNS/APO）、通知 Activity 退出和刷新 UI，避免"释放逻辑两处写"。

---

## 4. 资源生命周期模型

### 4.1 Resource 接口

```
interface Resource {
    void acquire();      // 幂等
    void release();      // 幂等
    boolean isAcquired();
}
```

### 4.2 LifecycleScope

- 内部 `List<Resource>`，按注册顺序保存。
- `acquireAll()` 正序调用；`releaseAll()` **逆序**调用。
- 单个 Resource 抛异常时记录到 `Log` 并继续释放其余资源（best-effort，绝不中断链）。
- `releaseAll()` 幂等；重复调用不重复执行。

### 4.3 资源注册顺序（Service.onCreate）

```
1  SdLogResource          → ServerLog.closeSdCardLog
2  WifiMonitorResource    → WifiStateMonitor.start/stop（8 个 Receiver）
3  ApManagerResource      → DirectManager 反射初始化；release 时 enableAp(false)
4  PtpServerResource      → PtpIpServer.acquire/release：ServerSocket + accept 线程 + 所有 client socket
5  MdnsResource           → MdnsAnnouncer.acquire/release：UDP socket + listener 线程
6  ForegroundResource     → startForeground / stopForeground(true)
7  ApoResource            → release 时强制 APO/NORMAL
```

逆序释放保证：先拆网络入口（PTP/mDNS），再拆状态源（WiFi/APO），最后关日志与通知。

### 4.4 资源实现约束

- `PtpIpServer` 把 `ServerSocket` 提升为字段；`release()` 先 `close()`（唤醒阻塞的 `accept()`）再 `interrupt()`；所有已 accept 的 client socket 记录在同步集合里，release 时逐个 close。
- `MdnsAnnouncer` 的 `listenerLoop()` 用**局部 socket 引用**快照，receive 前不持锁；`release()` 先 `running=false` 再 `socket.close()`（唤醒 receive），最后 join 线程。提供 `isAcquired()` 供 UI 读取真实状态。
- 连接级资源（PTP client）由 `PtpConnection` 自己实现 `Resource`，挂在 PtpServerResource 下。

---

## 5. PTP 连接并发模型（修 A2）

```
PtpConnection (per accepted socket)
  ├── readerThread : readPacket() ──┬── CANCEL(0x0B) ─▶ handler.cancelCurrentTransaction()
  │                                 └── 其它包 ─▶ LinkedBlockingQueue<IpPacket>
  └── workerThread : queue.take() ─▶ dispatchCommand() ─▶ handler.handle()
                                                       └─▶ sender.stream() 阻塞时仍可收 CANCEL

写响应只由 workerThread 执行（writer 单写者）。
release(): close(socket) → interrupt 两线程 → 清空队列。
```

`PtpCommandHandler.activeDataSender/activeTid` 保持 volatile；reader 线程只调用 `cancel()` 设置 volatile 标志，`DataPhaseSender.stream()` 逐块检查。

---

## 6. 函数化复用规范

"方法尽可能函数化"的落地标准（Java 6 下可行的程度）：

| 做法 | 示例 |
| --- | --- |
| 纯工具方法 declared `static`，参数显式传入，不读实例可变字段 | `IpAddresses.toDottedQuad(int)`、`StateText.wifiLabel(WifiPhase)`、`LogViews.truncate(String,int)` |
| 状态迁移集中在 `Reducer`，其它类不得写 `BridgeState` | 所有 `mode = ...` / `apRequested = ...` 移除 |
| 事件工厂只做数据封装，不做判断 | `BridgeEvent.groupCreated(ssid, ip)` |
| 集合返回不可变快照 | `getRecent()` 已有；新增 `StateStore.snapshot()` |
| 避免静态可变状态 | 仅 `ServerLog.INSTANCE` 保留（历史约束），其 listener 通知改为锁外执行 |

---

## 7. 线程模型

| 线程 | 职责 | 状态访问方式 |
| --- | --- | --- |
| main / looper | Service/Activity 生命周期、广播回调、UI | `store.dispatch(event)`，不直接改状态 |
| PTP accept | accept + 起连接 | 只通过回调事件通知 |
| PTP reader | 读包、识别 CANCEL | 只调用 handler.cancel()（volatile） |
| PTP worker | 命令分发、写响应 | 不触碰 Store |
| mDNS listener | 收包、回包 | 不触碰 Store |

Store 的 `dispatch` 在 synchronized 内完成归约与提交，在锁外执行 Effect 与通知观察者。

---

## 8. 审计缺陷 → 新设计对照

| 审计 ID | 新设计中的消解方式 |
| --- | --- |
| A1 端口不释放 | §4.4 PtpServerResource.release() 关闭 ServerSocket + 所有 client socket |
| A2 CANCEL 死路 | §5 reader/worker 双线程，CANCEL 由 reader 直接处理 |
| A3 mDNS 永不启动 | §3 `WIFI_GROUP_OK` 归约出 `MDNS_START(ip)`，在 AP 真正 ready 后执行；STA 走 `WIFI_STA_IP` 的同一 effect。启动实现按端点而非模式，且失败上报 `MDNS_FAILED` |
| A4 listener 泄漏 | §7 `StateObserver` 显式 add/remove；Activity 持有 observer 引用并配 `destroyed` 标志 |
| A5 mDNS 锁竞态 | §4.4 局部 socket 快照 + close 唤醒 receive，receive 不持锁 |
| A6 UI 无门禁 | §7 观察者 post 前检查 `destroyed` |
| A7 Exit 不彻底 | §3 `SERVICE_STOP` → `ACTIVITY_EXIT` → Activity unbind → finish → Service.onDestroy |
| A8 APO 不自愈 | §4.3 ApoResource 初始化无条件发一次 `APO/NORMAL`，release 再发一次 |
| A9 AP 广播残留 | §2.1 D2 相位门禁 + §4.3 WifiMonitorResource 先 release 再 stopAll |
| A10 bind 回调晚到 | §7 onServiceConnected 检查 destroyed，若已销毁立即 unbind |
| A11 持锁磁盘 IO | §6 ServerLog.emit 在锁内只做追加+裁剪+快照，锁外通知 listener |
| A12 无用状态 | §2.2 状态字段精简；UI 文本用 §6 纯函数，删除 `lastRenderedEventCount` 等 |

---

## 9. 验收标准

1. 静态扫 `pmca/src/main/java`：`BridgeState` 字段全 `final`；除 `StateStore` 外无 `BridgeState` 写入点。
2. `Reducer` 无 `import android.*`、无 `java.net.*`、无 `java.io.*`、无 `System.currentTimeMillis()`。
3. 每个 `Resource` 实现类的 `release()` 幂等；`LifecycleScope.releaseAll()` 只调用一次。
4. `PtpIpServer` 有 public `stop()` 且关闭 `ServerSocket`；`MdnsAnnouncer` 有 `isAcquired()`。
5. `WifiGroupCreated` 在 `STOPPING/OFF` 相位下不产生任何 effect。
6. 全量 Java 6/API 10 兼容检查通过（无 diamond / lambda / try-with-resources / androidx）。
7. 云 CI 绿（不本地编译，按项目纪律）。

---

## 10. 实现落地记录（2026-12-07）

设计已在本轮落地到代码，未本地编译（按项目纪律），做了完整静态核对。

| 设计元素 | 实现文件 |
| --- | --- |
| `BridgeState` 五轴不可变快照 | `state/BridgeState.java` |
| `BridgeEvent` 事件目录 | `state/BridgeEvent.java` |
| `Effect` 副作用目录 | `state/Effect.java` |
| `Transition` | `state/Transition.java` |
| 纯 `Reducer` | `state/Reducer.java`（零 import、零 IO、零时钟） |
| `StateStore` 单一事实源（含进程级单例） | `state/StateStore.java` |
| `Resource` / `LifecycleScope` | `lifecycle/*.java` |
| 唯一 EffectExecutor + 逆序释放 | `server/PmcBridgeService.java` |
| PTP 显式 close + reader/worker | `iptp/PtpIpServer.java` |
| mDNS 显式 Resource + 局部 socket 快照 | `mdns/MdnsAnnouncer.java` |
| WiFi 事件化（无常驻副本状态） | `wifi/WifiModeController.java`、`wifi/WifiStateMonitor.java` |
| UI 只读快照 + 销毁门禁 | `iptp/MainActivity.java` |
| 纯函数文本层 | `util/StateText.java` |
| 锁外 IO + 锁外回调 | `server/ServerLog.java` |

静态核对结果：44 个 Java 文件括号全配平；Reducer 零 import 且无 `currentTimeMillis`/`Random`/`new`；全仓无 Java 7+ 语法；import 审计无缺失（`PTP_STARTING` 冗余 dispatch 已移除）；状态赋值仅存在于 `StateStore`（2 处）与 `Transition` 构造。

---

## 11. Change History

- 2026-12-07: 初版。从第一性原理定义单一事实源、不可变快照、纯归约、Effect 分离、显式资源域；给出五轴状态机、事件/Effect 目录、核心转换表、PTP 双线程模型、函数化规范，并逐条映射审计 A1–A12。
- 2026-12-07: 落地实现。新增 `state/`(6) + `lifecycle/`(2) + `util/StateText.java` 共 9 个文件；改造 Service / Activity / PTP / mDNS / WiFi / ServerLog / ExitReceiver 共 8 个文件；状态写入点收敛到 StateStore，PTP 端口可显式释放，CANCEL 改由独立 reader 线程处理，mDNS 改由 AP-ready 事件触发，退出改为 Store 单一入口。静态核对全通过，未本地编译、未提交。
- 2026-12-07: R3 落地（PTP 会话/事务轴显式化，见 `../review/PTP-RESPONDER-STATE-BENCHMARK.md`）。`BridgeState` 新增 `PtpSessionPhase{CLOSED,OPEN}` + `sessionId` + `activeTid`；`BridgeEvent` 新增 `PTP_SESSION_OPENED/PTP_SESSION_CLOSED/PTP_TXN_BEGIN/PTP_TXN_END`（value 载荷）；`Reducer` 新增四个 case + `SERVICE_STOP/PTP_STOPPED/SERVICE_DESTROYED` 强制会话与事务归零；`PtpCommandHandler` 删除隐式 `sessionOpen/currentSessionId`，会话门禁改快照判定（pre-session opcodes 白名单不变）、OpenSession 已开时回 `SESSION_ALREADY_OPEN`（新增 PtpStd 常量 0x201E/0x2019）、CloseSession 未开时回 `SESSION_NOT_OPEN`；流式事务经 `beginTransaction/endTransaction` 进出状态机，并发第二事务回 `DEVICE_BUSY`；新增 `releaseSessionIfOwner()`——连接意外断开时由 `PtpIpServer` 释放全局会话槽，防卡死重连。修改文件：BridgeState/BridgeEvent/Reducer/PtpCommandHandler/PtpIpServer/PtpStd/PmcBridgeService。静态核对（括号差值 vs HEAD、残留引用、Reducer 零 import）全过，未本地编译、未提交。
- 2026-12-08: mDNS 轴改为端点驱动并补失败相位。`MdnsPhase` 新增 `FAILED`，`BridgeEvent` 新增 `MDNS_FAILED`；`Reducer` 在 `WIFI_GROUP_OK` / `WIFI_STA_IP` 上通过 `withMdnsStarting()` 只在轴空闲时置 `STARTING`（已 `ANNOUNCING` 时保持，避免重复 `MDNS_START` 把相位卡在 `STARTING`）；新增 `MDNS_FAILED` case（`STARTING/ANNOUNCING → FAILED`，`STOPPING` 下忽略）。审计结论：`MDNS_START(ip)` 确实在 `AP_READY` 的同一次迁移中发出，即进入 hotap 即启用；问题在启动实现（未 joinGroup、无 multicast lock、报文 ID/cache-flush/FQDN 缺陷、一次性发送过早、失败静默）。详见 `mdns-announcer.md` §5–§7。
- 2026-12-08: mDNS 改为纯被动应答，轴语义注释同步。`ANNOUNCING` 现在只表示"已 join 组播组并正在应答查询"（`MdnsAnnouncer` 不再主动广播，也不再需要定时器）；`MDNS_STOPPED` 在端点撤销（`configure(..., ip=null)` → `release()`）时也会到达，归约器接受任意非 `STOPPED` 相位 → `STOPPED`。instance name 为 `PMCA-iPTP`，SRV port 固定 15740。
