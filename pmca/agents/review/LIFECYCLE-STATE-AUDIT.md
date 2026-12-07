# PMCA App 完整生命周期与内部状态流转审计

- 后续设计: 本报告审计出的 A1–A12 已在 [`pmca/agents/design/state-management.md`](../design/state-management.md) 中逐条给出目标状态设计与消解方案，且该设计已于 2026-12-07 落地到代码（设计文档 §10 有实现落地表）。本文件描述**改造前现状**，设计文件描述**目标与落地结果**，两者互为对照。
- 基准版本: `558feea` (main, 2026-12-07)
- 审计方式: 纯静态代码阅读，未本地编译、未真机验证
- 涉及源码: `pmca/src/main/java/**` 全部 35 个 Java 文件 + `AndroidManifest.xml`
- 结论摘要: 状态主干设计清晰，但存在 **3 项确定缺陷**（PTP 端口不可释放、mDNS 永不启动、CANCEL 协议死路）、**5 项释放/泄漏隐患**、**3 项竞态**。当前实现**不算状态干净**。

---

## 1. 状态所有权总表

| 状态 | 持有者 | 生命周期 | 写入点 | 读取点 | 线程 |
| --- | --- | --- | --- | --- | --- |
| PMCA 握手 | Boot/Exit Receiver | 广播瞬时 | onReceive | — | main |
| Activity↔Service bind | `MainActivity.bound/service` | Activity | onServiceConnected/Disconnected | refreshStatus/按钮 | main |
| Service 存活 | `PmcBridgeService.running` | Service | onStartCommand/onDestroy | `isRunning()`→UI dot | main |
| PTP 监听 | `PtpIpServer` 局部 `ServerSocket ss` | serveForever() | 构造 | accept loop | PTP daemon |
| PTP 会话 | `PtpCommandHandler.sessionOpen/currentSessionId` | 单 TCP 连接 | OpenSession/CloseSession | opcode 门禁 | PTP handler daemon |
| PTP 取消 | `activeDataSender/activeTid` (volatile) | 单事务 | GetObject/GetPartialObject | CANCEL 分支 | PTP handler |
| mDNS | `MdnsAnnouncer.running/socket/listenerThread` | start→stop | start/stop | UI 推断(日志) | main + mDNS daemon |
| WiFi 模式 | `WifiModeController.mode/apRequested` (synchronized) | Service | startAp/onGroupCreated/stopAll | UI/Binder | main |
| APO | `PmcBridgeService.apoDisabled` | Service | ModeListener/onDestroy | 幂等守卫 | main |
| 日志环 | `ServerLog` static INSTANCE | 进程 | 所有子系统 emit | Activity listener | 任意线程 |

---

## 2. 完整状态流转记录（纯文本）

### S1. 进程启动 / PMCA 握手

```
[相机开机]
  └─ DAConnectionManagerService.BootCompleted 广播
       └─ BootCompletedReceiver.onReceive()            (BootCompletedReceiver.java:28)
            └─ ServerLog.info("PMCA","BootCompleted")  [纯日志，不改变任何内部状态]

[用户点 Launcher]
  └─ MainActivity.onCreate()                           (MainActivity.java:67)
       ├─ setContentView(activity_home)
       ├─ startService(PmcBridgeService)                (:73)  → 见 S3
       ├─ bindService(BIND_AUTO_CREATE)                  (:74)  → 见 S2
       ├─ new CameraKeyDispatcher + addListener(匿名)   (:77-83)
       └─ findViewById ×9 + setOnClickListener ×3       (:86-105)

[每次回到前台]
  └─ MainActivity.onResume()                            (:109)
       ├─ notifyPmcaAppInfo() → 广播 AppInfoReceive(package_name, class_name)  (:125-134)
       └─ refreshStatus()                                (:115)
```

### S2. Activity ↔ Service 绑定

```
bindService ──异步──▶ onServiceConnected(name, IBinder)   (MainActivity.java:157)
                       ├─ service = binder.getService()
                       ├─ bound = true
                       ├─ setupLogListener()               (:172)
                       │    ├─ log.getRecent(log.currentSize()) → logView.setText(历史)
                       │    ├─ lastRenderedEventCount = log.totalEventCount()
                       │    └─ log.addListener(logListener) (:205)   ← 注意 A4
                       └─ refreshStatus()

onServiceDisconnected ──▶ service = null; bound = false   (:166-169)  ← 未 removeListener

logListener.onServerEvent(event)                          (:176)
  └─ runOnUiThread → appendLogLine + logScroll.post(fullScroll) + refreshStatus()
                                                                       ← 注意 A6
```

### S3. Service 生命周期

```
onCreate()                                                (PmcBridgeService.java:89)
  ├─ log = ServerLog.getInstance()          [static 单例，跨 Service 存活]
  ├─ StoragePaths.ensureDirectories + log.enableSdCardLog
  ├─ dcimProvider = FileSystemDcimProvider
  ├─ catalog      = PtpObjectCatalog(dcimProvider)
  ├─ ptpServer    = PtpIpServer(dcimProvider, catalog, log)
  ├─ mdnsAnnouncer = MdnsAnnouncer + setLog
  ├─ wifiController = WifiModeController(this)
  │    └─ new ApManager / StaManager / WifiStateMonitor
  │       └─ monitor.addListener(内部 listener)          (WifiModeController.java:130)
  ├─ wifiController.setModeListener(匿名)                (:104-111)
  │    └─ onModeChanged(mode) → setAutoPowerOffEnabled(mode != AP)
  └─ wifiController.startMonitoring()                    (:112)
       └─ registerReceiver ×8                            (WifiStateMonitor.java:186-224)

onStartCommand()                                          (:118)
  ├─ if (running) return START_NOT_STICKY                 [幂等守卫]
  ├─ running = true
  ├─ startForeground(NOTIF_ID, notification)             (:126)
  ├─ new Thread(ptpServer::serveForever).setDaemon(true).start()  (:131-137)
  └─ return START_NOT_STICKY

onDestroy()                                               (:158)
  ├─ ptpThread.interrupt()                               (:163)  ← 注意 A1
  ├─ mdnsAnnouncer.stop()                                (:164)
  ├─ wifiController.setModeListener(null)                (:165)
  ├─ wifiController.stopAll()                            (:166)
  ├─ wifiController.stopMonitoring() → unregisterReceiver ×8  (:167)
  ├─ setAutoPowerOffEnabled(true)                        (:168)  ← 注意 A8
  ├─ log.closeSdCardLog()                                (:171)
  ├─ stopForeground(true)                                (:173)
  └─ running = false
```

### S4. PTP/IP 会话状态机

```
serveForever()                                            (PtpIpServer.java:88)
  ├─ ss = new ServerSocket(15740)                        (:91)   ← 局部变量，无外部引用
  └─ while (!currentThread.isInterrupted())              (:98)
       ├─ client = ss.accept()                           (:101)  ← 阻塞点，不响应 interrupt
       └─ new Thread(ConnectionHandler).setDaemon(true).start()  (:106-109)

ConnectionHandler.run()                                   (:125)  [单线程串行]
  ├─ setSoTimeout(120000)                                (:129)
  ├─ doInitHandshake(): INIT_COMMAND_REQUEST(1) → INIT_COMMAND_ACK(2)  (:202-245)
  └─ while (!currentThread.isInterrupted())              (:147)
       ├─ pkt = reader.readPacket()                      (:150)  ← 唯一读包点
       ├─ case COMMAND_REQUEST(6) → dispatchCommand → handler.handle()  (:165)
       │    └─ 若 GetObject/GetPartialObject → sender.stream() 同步阻塞  (:402/:469)
       │         ← 注意 A2：流传输期间本线程无法回到 readPacket()
       ├─ case CANCEL(0x0B) → handler.cancelCurrentTransaction()  (:168-175)
       │                       ← 注意 A2：此分支在流传输期间永远到不了
       └─ default → debug log

PtpCommandHandler 会话状态
  ├─ OpenSession  → sessionOpen=true, currentSessionId=hint|now  (:164-182)
  │                  └─ catalog.build() 重建整棵 DCIM 树
  ├─ 普通 opcode  → if (!sessionOpen) SESSION_NOT_OPEN  (:107-110)
  ├─ GetObject    → activeDataSender=sender, activeTid=tid  (:398-400)
  │                  → sender.stream(...)  [cancelled volatile 逐块检查]
  │                  → activeDataSender=null; activeTid=-1  (:403)
  └─ CloseSession → sessionOpen=false, currentSessionId=0  (:184-189)

连接结束 → finally { socket.close() }                     (:183-186)
```

### S5. mDNS 状态机

```
MainActivity.startAp()                                    (MainActivity.java:294)
  ├─ wifiController.startAp()   [异步！返回时 mode 仍 OFF]
  ├─ refreshStatus()
  ├─ ip = wifiController.currentIp()   [mode==OFF → 返回 null]  ← 注意 A3
  └─ if (ip != null) service.startMdns(...)               (:300-302)  ← 几乎不执行

MdnsAnnouncer.start()                                     (MdnsAnnouncer.java:76)
  ├─ if (running) return
  ├─ announcementPacket = MdnsRecords.buildAnnouncement(...)
  ├─ socket = new DatagramSocket(null)
  │    → setReuseAddress(true) → bind(5353) → setBroadcast(true)  (:95-98)
  ├─ running = true
  ├─ sendAnnouncement()   [一次主动公告]
  └─ new Thread(listenerLoop).setDaemon(true).start()

listenerLoop()                                            (:155)
  └─ while (running)
       ├─ socket.setSoTimeout(1000)                       (:161)  ← 锁外，注意 A5
       ├─ synchronized(this) { socket.receive(dp) }       (:164)  ← 持锁阻塞 ≤1s
       └─ handleIncoming() → synchronized(this) { socket.send(reply) }  (:203)

stop()                                                    (:117)
  ├─ running = false
  ├─ socket.close(); socket = null                        (:119-122)
  ├─ listenerThread.interrupt(); listenerThread = null    (:123-126)
  └─ log.info("mDNS","stopped")
```

### S6. WiFi AP/STA 状态机

```
WifiModeController.mode ∈ { OFF, AP, STA } ; apRequested ∈ {true,false}

startAp()                                                 (WifiModeController.java:144)
  ├─ case AP: return true
  ├─ case STA: staManager.disconnect()
  ├─ currentSsid=null; currentIp=null
  ├─ ok = apManager.enableAp(true)
  │    ├─ WifiManager.setWifiEnabled(true)                (ApManager.java:119-124)
  │    └─ DirectManager.setDirectEnabled(true)  [反射]    (:126)
  └─ if (ok) apRequested = true                           (:160)
       [mode 保持 OFF — 防止 UI 过早报 ready]

WifiStateMonitor 广播回调（main looper）
  ├─ DIRECT_STATE_ENABLED(4)
  │    └─ onDirectEnabled()                               (:76-86)
  │         ├─ synchronized: if (!apRequested || mode==AP) return
  │         ├─ apRequested = false   [一次性]
  │         └─ startGroupOwner() [锁外调用]                (:84)
  │              ├─ DirectManager.getConfigurations()
  │              └─ DirectManager.startGo(lastNetworkId)  (ApManager.java:152-173)
  ├─ GROUP_CREATE_SUCCESS
  │    └─ onGroupCreated(ssid, psk, goIp)                 (:87-95)
  │         ├─ mode=AP; currentSsid=ssid; currentIp=GO_IP
  │         └─ notifyModeChanged() → APO 抑制
  ├─ GROUP_CREATE_FAILURE → onGroupCreateFailed()          (:96-104)
  │         └─ mode=OFF; 清空缓存; notifyModeChanged() → APO 恢复
  └─ NETWORK_STATE CONNECTED
       └─ if (mode==STA) 刷新 currentSsid/currentIp        (:105-116)

stopAll()                                                 (:199-215)
  ├─ case AP → apManager.enableAp(false) → removeGroup + setDirectEnabled(false)
  ├─ case STA → staManager.disconnect()
  ├─ mode=OFF; apRequested=false; 清空缓存
  └─ notifyModeChanged() → APO 恢复
```

### S7. APO（自动断电）状态机

```
apoDisabled 初值 = false                                  (PmcBridgeService.java:79)

setAutoPowerOffEnabled(enable)  [synchronized]            (:187-194)
  ├─ if (!apoDisabled == enable) return    [幂等]
  ├─ sendBroadcast("DAConnectionManagerService.apo",
  │                 apo_info = enable ? "APO/NORMAL" : "APO/NO")
  └─ apoDisabled = !enable

触发源（唯一）= WifiModeController.ModeListener
  ├─ mode==AP  → enable=false → APO/NO   [AP 起来才禁自动断电]
  └─ 其它/销毁 → enable=true  → APO/NORMAL
```

### S8. 退出（4 条路径，最终应汇聚到 S3.onDestroy）

```
路径 1  MainActivity.onDestroy()                          (MainActivity.java:137)
          ├─ removeListener(logListener)                  (:140-142)
          ├─ unbindService(serviceConnection); bound=false (:143-146)
          └─ stopService(...)                             (:147)
路径 2  STOP ALL 按钮 → stopService(...) + finish()        (:305-310)
          └─ finish → 路径 1（重复 stopService，幂等）
路径 3  BACK/trash 键 → handleSemanticAction(BACK) → finish()  (:340-344)
          └─ finish → 路径 1
路径 4  ExitCompletedReceiver.onReceive()                  (ExitCompletedReceiver.java:28)
          └─ context.stopService(...)                     (:30)   ← 注意 A7
```

---

## 3. 缺陷审计

分级：**确定** = 静态证据充分，无需真机即可判定；**隐患** = 特定时序/异常路径下成立；**竞态** = 多线程/异步交错问题。

### A1【确定·严重】PTP 端口与监听线程不可释放

- 位置: `PtpIpServer.java:91,98,101` + `PmcBridgeService.java:163`
- 现象: `ServerSocket` 是 `serveForever()` 的局部变量，无 `stop()` 暴露，`onDestroy()` 只调 `ptpThread.interrupt()`。`ServerSocket.accept()` **不响应 Thread.interrupt()**，只有 `close()` 能解除阻塞。
- 后果: 循环条件 `!isInterrupted()` 在 accept 阻塞期间根本不会被求值；线程永久停在 `:101`，`ss` 永不 close，TCP/15740 在进程存活期间不释放。同一进程内 Service 重建（bind 已断但进程未死）会导致二次 bind 失败。
- 附带: 已 accept 的 client socket 也只靠 `setSoTimeout(120000)` 超时退出（`:129`），Service 销毁时最长残留 2 分钟。
- 修法方向: 把 `ServerSocket` 提升为字段，提供 `stop()` 做 `close()` + `interrupt()`；`onDestroy` 调 `ptpServer.stop()`；保存 handler socket 集合并在 stop 时逐个 close。

### A2【确定·严重】CANCEL 协议是死路（单线程命令循环无法在流传输中读包）

- 位置: `PtpIpServer.java:147-180` + `PtpCommandHandler.java:398-420,123-129` + `DataPhaseSender.java:67`
- 现象: `ConnectionHandler` 用**一个线程**串序执行 `readPacket → dispatchCommand → handler.handle → sender.stream()`。`sender.stream()` 是同步阻塞传输（大文件可达数十秒），期间线程回不到 `:150` 的 `readPacket()`。客户端此时发来的 CANCEL(0x0B) 堆积在 TCP 接收缓冲区。
- 后果: `case CANCEL`(`:168`) 在传输进行中永远到不了 → `cancelCurrentTransaction()` 永不命中 `activeDataSender`(非零概率返回时已被置 null) → `DataPhaseSender.cancelled` 不会被设置 → 协议要求的可取消事务失效。传输结束后堆积的 CANCEL 被当作下一条包读出，造成协议流错位。
- 修法方向: 独立 CANCEL 读线程 + 共享 `activeDataSender` 原子引用；或 NIO Selector；或至少在 stream 的每块写入间隙 `socket.setSoTimeout(0)` 探读控制包。

### A3【确定·严重】mDNS 永远不会启动

- 位置: `MainActivity.java:294-303` + `WifiModeController.java:144-166,233-237`
- 现象: `startAp()` 是**异步**的（只发 `setDirectEnabled(true)` 并置 `apRequested=true`），返回时 `mode` 仍为 `OFF`。紧接着 `currentIp()` 在 `mode==OFF` 时固定返回 `null`（`:236`），于是 `if (ip != null)` 恒为假。
- 后果: `service.startMdns(...)` 从不执行；`_ptp._tcp.local.` 发现功能完全不可用。UI 的 mDNS 点也因 `isMdnsRunning()` 靠最近 10 条日志推断（`:266-275`）而无法反映真实状态。
- 修法方向: 把 `startMdns()` 移到 `WifiModeController.onGroupCreated()` 的通知链（ModeListener 增加 AP-ready 事件），拿到 goIp 后再启动；同时给 `MdnsAnnouncer` 加 `isRunning()` 供 UI 读取。

### A4【隐患·中】Log listener 重复注册 / 重连泄漏

- 位置: `MainActivity.java:166-169,172-206` + `ServerLog.java:48,213-219`
- 现象: `onServiceDisconnected` 不清 listener；`setupLogListener()` 每次都 `new` 匿名 listener 并 `addListener()`，未先 remove 旧的。
- 后果: 若发生 Service 重连（进程内存不够杀 Service 但 Activity 存活，或 Binder 死亡），`ServerLog` static 单例累积旧 listener → 旧 listener 持有旧 Activity 匿名类引用 → Activity 泄漏；日志行重复渲染。
- 修法方向: `setupLogListener()` 开头先 `removeListener(logListener)`（若非 null）；`onServiceDisconnected` 也 remove。

### A5【竞态·中】mDNS stop() 与 listenerLoop 的锁/可见性

- 位置: `MdnsAnnouncer.java:117-128,155-179`
- 现象: `socket` 字段非 volatile，只在 synchronized 的 start/stop 中写，却在 listenerLoop 的锁外读（`:161` 的 `setSoTimeout`）。`if (socket != null) socket.setSoTimeout(...)` 的检查与使用非原子，stop() 可能在两者之间把 socket 置 null → NPE 逃逸（`catch` 只捕获 IOException）导致 listener 线程异常终止。另 `synchronized(this){socket.receive()}` 持锁阻塞 ≤1s，使 stop() 最多等待 1 秒。
- 后果: 停止时序不稳定，偶发线程异常；不影响主功能但对"显式回收"要求构成瑕疵。
- 修法方向: `socket` 声明 volatile；把 setSoTimeout 与 receive 一起放进 synchronized 块，或改用 short timeout + 不持锁的局部 socket 引用。

### A6【隐患·低】日志 UI 的 runOnUiThread 无生命周期门禁

- 位置: `MainActivity.java:176-191`
- 现象: listener 回调无条件 `runOnUiThread`。若 Activity 已 `onDestroy` 但 listener 未移除（A4），post 的 Runnable 仍会触碰已销毁的 View。
- 后果: 一般仅无视觉影响，但在销毁时序中可能触发 `BadToken`/NullPointerException。
- 修法方向: Activity 设 `destroyed` 标志，回调与 Runnable 内检查；onDestroy 置位。

### A7【确定·严重】ExitCompleted 无法真正销毁 Service

- 位置: `ExitCompletedReceiver.java:30`
- 现象: 同时 `startService` + `bindService` 的 Service，只有 **stopService 且所有 client 已 unbind** 才会走 `onDestroy()`。Receiver 只调 `stopService()`，未（也无法）让 MainActivity 先 unbind。
- 后果: 相机退出握手到达时，若 MainActivity 仍 bound，Service **不会 onDestroy** → PTP 端口、mDNS、WiFi Direct、APO 抑制、SD 日志、前台通知全部不释放 → 后台常驻耗电，与"退出协议"和"显式回收"目标直接冲突。
- 修法方向: 引入 `stopSelfResult` + 让 Activity 监听退出广播后 `finish()`/unbind；或 Service 在收到停止时主动 `unbindAll` 不可行，需由 Application/静态协调器通知 Activity 解绑后 stopService。

### A8【隐患·中】异常退出后的 APO 状态无法自愈

- 位置: `PmcBridgeService.java:79,187-194`
- 现象: `apoDisabled` 是进程内字段，初值 false；`setAutoPowerOffEnabled(true)` 的幂等守卫在 `apoDisabled==false` 时直接 return，不广播 `APO/NORMAL`。
- 后果: 若上次进程在 AP 抑制 APO 期间被强杀（`onDestroy` 未执行），相机 APO 停留在 `APO/NO`；新进程 `apoDisabled=false` 认为无需恢复，永不发送 `APO/NORMAL` → 相机不自动断电，持续耗电。
- 修法方向: 启动时无条件广播一次 `APO/NORMAL`（或用 SharedPreferences 持久化 apoDisabled，onCreate 读取后决定恢复）。

### A9【隐患·中】AP 启动中与销毁时的异步广播残留

- 位置: `WifiModeController.java:76-95,199-215` + `PmcBridgeService.java:165-167`
- 现象: `onDestroy()` 顺序是 `setModeListener(null)` → `stopAll()` → `stopMonitoring()`。在 `stopAll()` 与 `stopMonitoring()` 之间，若 `GROUP_CREATE_SUCCESS` 广播到达，`onGroupCreated()` 会把 `mode` 重新置为 `AP` 并缓存 ip/ssid。
- 后果: Service 销毁末尾内部状态被异步改回 AP；虽 mode listener 已 null 不再触发 APO，但残留状态违反"退出后状态干净"。
- 修法方向: 先 `stopMonitoring()` 再 `stopAll()`；或增加 `destroying` 标志，所有广播回调入口先检查。

### A10【竞态·低】bindService 回调晚于 Activity.onDestroy

- 位置: `MainActivity.java:73-74,137-149,155-170`
- 现象: `bindService` 异步；若用户极快按 BACK，`onDestroy` 执行时 `bound=false/service=null`，跳过 unbind 与 listener 移除，但 `onServiceConnected` 随后到达，`setupLogListener()` 仍会 addListener。
- 后果: 对已销毁 Activity 的引用泄漏 + 无效 UI 更新（与 A4/A6 叠加）。
- 修法方向: `onDestroy` 置 `destroyed=true`；`onServiceConnected` 开头若 destroyed 则立即 `unbindService` 并 return。

### A11【竞态·低】ServerLog.emit 持锁做磁盘 IO 与回调

- 位置: `ServerLog.java:169-183`
- 现象: `emit()` synchronized，内部 `writeSd()`（文件写入）后再遍历 listeners 同步回调。
- 后果: SD 卡慢写会阻塞所有日志生产线程（PTP/mDNS/WiFi）；回调若同步触碰 UI 会与主线程互等。当前 Activity 用 `runOnUiThread` 异步投递，暂无死锁，但耦合脆弱。
- 修法方向: 磁盘 IO 与 listener 通知移出 synchronized 块，或采用 copy-on-read 的 listener 快照。

### A12【低】无用的状态与死代码

- `MainActivity.lastRenderedEventCount` (`:60,182,203`) 只写不读。
- `PtpCommandHandler.FileInputStreamFD(raf.getFD(), raf)` (`:469,528`) 第一参数完全忽略。
- `MainActivity.togglePtp()` (`:286-292`) 仅 `refreshStatus()`，按钮文案随 `isRunning()` 变但点击不改变状态——"PTP ON/OFF"按钮名不副实。
- `Stop ALL` 与 `onDestroy` 重复 `stopService`（幂等，无害）。

---

## 4. 代码状态洁净度比对结论

| 维度 | 评价 | 依据 |
| --- | --- | --- |
| 状态所有权 | 基本清晰 | 每个子系统一个 owner，字段有明确写入点 |
| 线程安全声明 | 部分兑现 | `WifiModeController`/`ServerLog`/`MdnsAnnouncer` 用 synchronized；但 `socket` 字段、PTP accept 循环未覆盖 |
| 启动/停止配对 | **不干净** | `startService`+`bindService` 有配对；PTP ServerSocket **无 stop**；mDNS 启动点错误；APO 无自愈 |
| 资源释放 | **不干净** | 8 个 Receiver 有 unregister；SD writer 有 close；但 ServerSocket/client socket/listener 未完整释放 |
| 退出协议 | **不干净** | 4 条退出路径中 3 条可正确汇聚 onDestroy，ExitCompleted 路径因 bind 未解而失效 |
| 异步时序 | **不干净** | mDNS 早读 ip、AP 广播残留、bind 回调晚到三处 |
| 幂等设计 | 良好 | `running`、`apoDisabled`、`apRequested`、`started` 均有守卫 |
| 协议正确性 | **不干净** | CANCEL 分支不可达；端口不可释放 |

**总评**: 该实现适合"能跑通基本 PTP 读"的原型，但**不满足"状态干净且合理"的交付标准**。优先修复顺序建议:

```
P0  A1  PTP ServerSocket.stop()        —— 端口/线程泄漏
P0  A3  mDNS 移到 AP-ready 后启动      —— 功能完全不可用
P0  A7  ExitCompleted 解绑后 stop      —— 后台常驻耗电
P1  A2  CANCEL 独立读路径              —— 协议正确性
P1  A4/A10 listener 生命周期门禁       —— 内存泄漏
P1  A8  APO 启动自愈                   —— 耗电状态残留
P2  A5/A9/A11 锁与广播时序             —— 竞态收紧
P3  A6/A12 UI 门禁与死代码清理         —— 健壮性/整洁
```

---

## 5. Change History

- 2026-12-07: 初版。基于 `558feea` 全量静态阅读，记录 S1–S8 八条状态流转链，审计出 3 项确定缺陷、5 项隐患、3 项竞态，并给出代码洁净度比对与修复优先级。未真机验证。
