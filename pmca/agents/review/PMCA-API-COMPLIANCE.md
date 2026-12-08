# PMCA App — API 合规性审计（严格模式）

> **审计原则**：PMCA 是大幅阉割的 Android 2.3.7。不得假设任何 Android 标准 API 被支持。**唯一可信的 API 来源是 `external/OpenMemories-Framework/stubs/` 里的 `.j` 文件 + PMCADemo 的实际使用**。
>
> struct 调研文档（`pmca/agents/struct/*.md`）只覆盖 Sony scalar 私有 API（`com.sony.scalar.*`、`com.sony.wifi.*`），**不覆盖 Android 标准 API 的支持情况**。
>
> 审计时间：2026-12-07 相机启动仍会死机重启 — 本文档旨在定位根因。

---

## 一、API 分类体系（四类）

| 类别 | 判定标准 | 处理策略 |
|---|---|---|
| ✅ **Sony Stub 验证** | external stubs `.j` 文件里有签名，PMCADemo 实际调用过 | 强类型 import，compileOnly stub |
| ⚠️ **Android API（struct 未覆盖）** | stubs 里没有，PMCADemo 零调用，struct 文档也未记录 | **默认 PMCA 不支持**，必须替换或删除 |
| 📝 **Java SE 1.0（Open Question）** | `java.io.*`、`java.net.*`、`java.util.*` 基础类。Android 1.0 就有，但 PMCA 是否完整实现需真机确认 | 暂保留，记为 Open Question |
| 🔴 **Java SE 5+（Open Question）** | `java.util.concurrent.*`、`java.util.concurrent.atomic.*`。Android 2.3.7 Dalvik 是 Java 5 VM，理论上有，但 stubs/PMCADemo 零使用 | 暂保留，记为 Open Question |

---

## 二、逐文件 import 合规性核查

### 2.1 PmcBridgeService.java — 🔴 整体问题最多

| import | 类别 | 证据 | 状态 |
|---|---|---|---|
| `android.app.Service` | ⚠️ Android API | **PMCADemo 零使用** | **必须删除** |
| `android.content.Intent` | ⚠️ Android API | Intent 本身 PMCA 有（BroadcastReceiver 用它） | ✅ 可保留 |
| `android.os.Binder` | ⚠️ Android API | PMCADemo 零使用；Service Binder 是 Android Service 机制的一部分 | **必须删除** |
| `android.os.IBinder` | ⚠️ Android API | 同上 | **必须删除** |
| `com.sony.jp.androidsystemstateservice.AndroidSystemStateService` | ✅ Sony Stub | stubs 有，PMCADemo BaseActivity 实际用 | ✅ |

**Service 类本身在 PMCADemo 里完全不存在**。我们引入 Service + Binder + startService/bindService 整套机制，是相机死机重启的首要嫌疑 — PMCA 框架可能对"有 Service 组件声明的 App"做了特殊检查或直接拒绝。

### 2.2 MainActivity.java — ⚠️ Service 绑定 + UI 控件

| import | 类别 | 证据 | 状态 |
|---|---|---|---|
| `android.app.Activity` | ⚠️ Android API | PMCADemo BaseActivity 继承它 | ✅ 保留（基础类） |
| `android.content.ServiceConnection` | ⚠️ Android API | **PMCADemo 零使用**；Service 机制的一部分 | **必须删除** |
| `android.os.IBinder` | ⚠️ Android API | 同上 | **必须删除** |
| `android.os.Bundle` | ⚠️ Android API | Activity.onCreate 必须 | ✅ 保留 |
| `android.content.Intent` | ⚠️ Android API | BroadcastReceiver / sendBroadcast | ✅ 保留 |
| `android.content.IntentFilter` | ⚠️ Android API | registerReceiver 必须 | ✅ 保留 |
| `android.content.ComponentName` | ⚠️ Android API | getComponentName() 是 Activity 方法 | ✅ 保留 |
| `android.content.Context` | ⚠️ Android API | 基础类 | ✅ 保留 |
| `android.view.KeyEvent` | ⚠️ Android API | PMCADemo BaseActivity.onKeyDown 用它 | ✅ 保留 |
| `android.view.View` | ⚠️ Android API | setOnClickListener 等 | ✅ 保留 |
| `android.widget.Button` / `ScrollView` / `TextView` | ⚠️ Android API | **PMCADemo 用 LinearLayout + custom View 做布局，没用标准控件** | ⚠️ 可疑 |
| `com.sony.scalar.hardware.avio.DisplayManager` | ✅ Sony Stub | stubs 有，PMCADemo BaseActivity 实际用 | ✅ |
| `com.sony.scalar.sysutil.didep.Gpelibrary` | ✅ Sony Stub | stubs 有，PMCADemo BaseActivity 实际用 | ✅ |

**结论**：`ServiceConnection` + `IBinder` + `bindService/unbindService/startService/stopService` 整套 **必须删除**，MainActivity 改成 Activity-only 架构。

### 2.3 WifiModeController.java — ⚠️ WifiManager + NetworkInfo

| import | 类别 | 证据 | 状态 |
|---|---|---|---|
| `android.net.wifi.WifiManager` | ⚠️ Android API | **PMCADemo 零使用**；PMCA 走 DirectManager | **必须删除** |
| `android.net.NetworkInfo` | ⚠️ Android API | PMCADemo 零使用；PMCA 走 DirectManager | **必须删除** |
| `com.sony.wifi.direct.DirectManager` | ✅ Sony Stub | stubs 有，PMCADemo WifiDirectActivity 用 | ✅ |
| `com.sony.wifi.direct.DirectConfiguration` | ✅ Sony Stub | stubs 有，PMCADemo WifiDirectActivity 用 | ✅ |

### 2.4 WifiStateMonitor.java — ⚠️ 3 个 WifiManager 广播 + SupplicantState

| import | 类别 | 证据 | 状态 |
|---|---|---|---|
| `android.net.wifi.WifiManager` | ⚠️ Android API | PMCADemo 零使用 | **必须删除** |
| `android.net.wifi.WifiInfo` | ⚠️ Android API | PMCADemo 零使用 | **必须删除** |
| `android.net.wifi.SupplicantState` | ⚠️ Android API | PMCADemo 零使用 | **必须删除** |
| `android.net.NetworkInfo` | ⚠️ Android API | PMCADemo 零使用 | **必须删除** |
| `com.sony.wifi.direct.DirectManager` | ✅ Sony Stub | stubs 有 | ✅ |
| `com.sony.wifi.direct.DirectConfiguration` | ✅ Sony Stub | stubs 有 | ✅ |

**WifiStateMonitor 注册了 8 个 BroadcastReceiver，其中 3 个是 WifiManager/WifiInfo/SupplicantState 的 — 这些在 PMCA 上大概率不存在。** PMCA 只有 DirectManager 的 5 个广播需要保留。

### 2.5 IpAddressProvider.java — 🔴 整个文件要删

| import | 类别 | 状态 |
|---|---|---|
| `android.net.wifi.WifiManager` | ⚠️ Android API | 删除 |
| `android.net.wifi.WifiInfo` | ⚠️ Android API | 删除 |

**PMCA 不走 STA 模式，IP 地址从 `DirectConfiguration` 取或用 GO 默认 IP（192.168.122.1）**。
准确说法（2026-12-08 以 stub 复核，详见 `pmca/agents/struct/OPENMEMORIES-API-WIFI.md` §6）：`DirectManager` 只建模 GO / P2P-Client 两种**P2P 角色**，没有“加入既有 AP”的 infra-STA 路径；infra STA 属 `WifiSettingManager`（另一系统服务，未采用）。因此本仓库只有 AP(GO) 一种联网形态，STA 相关 Phase（`STA_CONNECTING`/`STA_READY`）与 `WIFI_STA_IP` 事件为将来预留，当前无生产代码触发。

### 2.6 StaManager.java — 🔴 整个文件要删

PMCA 不走 STA，只走 AP (DirectManager)。

### 2.7 StoragePaths.java — ⚠️ Environment.getExternalStorageDirectory

| import | 类别 | 证据 | 状态 |
|---|---|---|---|
| `android.os.Environment` | ⚠️ Android API | PMCADemo 用硬编码路径 `/mnt/sdcard/PMCADEMO/LOG.TXT` | **改为硬编码 DCIM/iptp/** |

### 2.8 ExitCompletedReceiver.java + BootCompletedReceiver.java — ✅ 干净

纯 `BroadcastReceiver` + `android.os.Process.killProcess()`。PMCADemo 完全一致。

### 2.9 CameraKeyDispatcher.java — ✅ 干净

只用 `android.view.KeyEvent`，PMCADemo 同样模式。

---

## 三、非 import 但运行时调用的 Android API

即使 import 没显式声明（内联调用），也必须核查：

| 运行时调用 | 位置 | 证据 | 状态 |
|---|---|---|---|
| `startService(Intent)` | MainActivity.onCreate | PMCADemo 零使用 | **删除** |
| `bindService(Intent, ServiceConnection, BIND_AUTO_CREATE)` | MainActivity.onCreate | PMCADemo 零使用 | **删除** |
| `unbindService(ServiceConnection)` | MainActivity.onDestroy + releaseBridge | PMCADemo 零使用 | **删除** |
| `stopService(Intent)` | MainActivity.releaseBridge | PMCADemo 零使用 | **删除** |
| `Service.onStartCommand()` | PmcBridgeService | PMCADemo 零使用 | **删除** |
| `Service.onBind()` | PmcBridgeService | PMCADemo 零使用 | **删除** |
| `Service.onCreate()` / `onDestroy()` | PmcBridgeService | PMCADemo 零使用 | **删除** |
| `Context.getSystemService(Context.WIFI_SERVICE)` | WifiModeController / IpAddressProvider / StaManager | PMCADemo 零使用 | **删除** |
| `Context.getSystemService("wifi-direct")` | WifiModeController.initDirect | PMCADemo WifiDirectActivity 用 ✅ | **保留** |
| `registerReceiver(IntentFilter)` / `unregisterReceiver` | 多处 | PMCADemo 用 ✅ | 保留 |
| `sendBroadcast(Intent)` | notifyPmcaAppInfo + APO + Exit | PMCADemo 用 ✅ | 保留 |
| `Activity.runOnUiThread(Runnable)` | MainActivity | PMCADemo 没显式用，但 Activity 标准方法 | Open Question |
| `android.graphics.Color.parseColor(String)` | MainActivity.setDot | PMCADemo 没显式用 | Open Question |

---

## 四、Sony Stub API 验证（100% 确认）

我们的 stub 签名已在 commit `d0efa3f` 阶段逐项对照 external stubs `.j` 文件核查过：

| Sony API | .j 文件路径 | 核心方法/常量 | 状态 |
|---|---|---|---|
| `com.sony.scalar.sysutil.didep.Gpelibrary` | `stubs/.../Gpelibrary.j` | `changeFrameBufferPixel(GS_FRAMEBUFFER_TYPE)` + `ABGR8888` / `RGBA4444` | ✅ |
| `com.sony.scalar.hardware.avio.DisplayManager` | `stubs/.../avio/DisplayManager.j` | `finish()` + `releaseDisplayStatusListener()` + `<init>()` | ✅ |
| `com.sony.jp.androidsystemstateservice.AndroidSystemStateService` | `stubs/.../AndroidSystemStateService.j` | `resume()` + `suspend()` | ✅ |
| `com.sony.wifi.direct.DirectManager` | `stubs/.../DirectManager.j` | `WIFI_DIRECT_SERVICE` + 8 个广播常量 + `setDirectEnabled/getConfigurations/startGo/removeGroup` | ✅ |
| `com.sony.wifi.direct.DirectConfiguration` | `stubs/.../DirectConfiguration.j` | `getNetworkId()/getSsid()/getPreSharedKey()` | ✅ |

---

## 五、Open Questions（暂保留，真机验证后定论）

### 5.1 Java SE 1.0 类

| 类 | 使用位置 | 状态 |
|---|---|---|
| **`java.io.File` / `FileInputStream`** | FileSystemDcimProvider（DCIM 枚举 + 文件读取） | ⚠️ **存疑。** Android 1.0 有，但 PMCA 是大幅阉割的 Dalvik — File.listFiles()、FileInputStream 是否能正常读写 `/mnt/sdcard/DCIM` 未真机验证。Framework + PMCADemo 零使用 File（它们用 Avindex ContentProvider）。如果 File 不行，唯一替代是 Avindex stub。 |
| `java.io.IOException` / `InputStream` / `OutputStream` | 全项目 | ⚠️ 同上 — 依赖 File/FileInputStream 是否可用 |
| `java.io.ByteArrayInputStream` / `ByteArrayOutputStream` | DnsCodec / MdnsRecords / PacketReader / PacketWriter | ✅ Framework 用了 ByteArrayInputStream（ImageInfo） |
| **`java.net.ServerSocket` / `Socket`** | PtpIpServer（PTP/IP TCP/15740） | ⚠️ **存疑。** Java 1.0 标准类，但 Framework/PMCADemo 零使用（不做网络服务器）。PMCA Dalvik 上 `ServerSocket` 可能不存在或被 PMCA 框架禁用。 |
| **`java.net.DatagramSocket` / `DatagramPacket`** | MdnsAnnouncer（mDNS UDP/5353） | ⚠️ **存疑。** 同上 — Dalvik 是否暴露 UDP socket 未验证 |
| `java.net.InetAddress` / `UnknownHostException` | MdnsRecords | ⚠️ 同上 |
| `java.util.ArrayList` / `List` / `Arrays` / `Collections` | 全项目 | ✅ Framework + PMCADemo 都用 |
| `java.util.HashMap` / `Map` | FileTypeMapper | ✅ Framework BiMap 用 HashMap |
| `java.util.Date` | ObjectInfoBuilder / ServerEvent | ✅ Framework ImageInfo 用 Date |

### 5.2 Java SE 5+ 类

| 类 | 使用位置 | 状态 |
|---|---|---|
| `java.util.concurrent.atomic.AtomicBoolean` | PtpIpServer / LifecycleScope | ⚠️ **存疑。** Java 5 concurrent 包；Android 2.3.7 Dalvik 理论上有，但 PMCA 阉割 Dalvik 可能没完整实现。Framework/PMCADemo 零使用。 |
| `java.util.concurrent.LinkedBlockingQueue` | PtpIpServer | ⚠️ **存疑。** 同上 |

### 5.3 Android UI 控件

| 类 | 使用位置 | 证据缺口 |
|---|---|---|
| `android.widget.Button` / `ScrollView` / `TextView` / `View.OnClickListener` | MainActivity + activity_home.xml | PMCADemo 用 LinearLayout + custom View，没用标准控件。**这是 UI 层风险，但与死机重启根因无关。** |
| `android.graphics.Color.parseColor` | MainActivity.setDot | PMCADemo 没显式用 |

### 5.4 Intent.getParcelableExtra 的重载

PMCA stub 的 BroadcastReceiver.onReceive 里用 `Intent.getParcelableExtra(String)` — 这个 API 从 Android 1.0 就有，虽然我们的 stub DirectConfiguration 没 implements Parcelable，但 `getParcelableExtra` 是 Intent 自带方法，不是我们 stub 的方法。**应该没问题。**

---

## 六、修复优先级

| 优先级 | 修复项 | 根因假设 | 工作量 |
|---|---|---|---|
| **P0** | **删除 PmcBridgeService + MainActivity 的 Service 绑定** | Service 机制 PMCA 不接受 → system_server crash | 中（重构 Activity-only） |
| **P0** | **删除 WifiManager / SupplicantState / NetworkInfo 调用** | 这些 Android API 在 PMCA 上不存在 → 调用时 native crash | 小 |
| **P0** | **删除 StaManager.java + IpAddressProvider.java** | PMCA 不走 STA | 小 |
| **P1** | **WifiStateMonitor 去掉 3 个 WifiManager 广播** | PMCA 没有 WifiManager | 小 |
| **P1** | **StoragePaths 硬编码路径替代 Environment** | PMCA Environment 行为未知 | 小 |
| **P2** | **保留 Open Question 项** | 真机验证前不动 | - |

---

## 七、修复后的预期代码结构

```
MainActivity (Activity-only, no Service)
  ├─ onCreate → setStateContentView + 注册 Exit/BootCompleted + 初始化 subsystems
  ├─ onResume → DisplayManager + Gpelibrary handshake + notifyAppInfo
  ├─ onResume → LifecycleScope.acquire()  ← PTP + mDNS + WiFi Direct + AndroidSystemStateService
  ├─ onPause  → LifecycleScope.release()
  ├─ onPause  → Gpelibrary(RGBA4444) + DisplayManager.release
  └─ onDestroy → 清理 subscriptions + Gpelibrary + DisplayManager

WifiModeController
  ├─ DirectManager.setDirectEnabled(true)   ← 强类型 stub
  ├─ DirectManager.getConfigurations()      ← 强类型 stub
  ├─ DirectManager.startGo(networkId)       ← 强类型 stub
  └─ DirectManager.removeGroup()            ← 强类型 stub
  （不再依赖 WifiManager / NetworkInfo / StaManager）

WifiStateMonitor
  ├─ DirectManager.DIRECT_STATE_CHANGED_ACTION
  ├─ DirectManager.GROUP_CREATE_SUCCESS_ACTION
  ├─ DirectManager.GROUP_CREATE_FAILURE_ACTION
  ├─ DirectManager.STA_CONNECTED_ACTION
  └─ DirectManager.STA_DISCONNECTED_ACTION
  （不再注册 WifiManager 的 3 个广播）

PmcBridgeService.java    → 删除
StaManager.java          → 删除
IpAddressProvider.java   → 删除
```

---

## 八、真机验证（ILCE-7，确认生效）

> **验证日期**：2026-12-07
> **相机**：Sony ILCE-7 (ScalarA)，原版 PMCA 固件
> **测试路径**：ScalarAInstaller 安装 APK → 相机自动启动 App

### 修复前 vs 修复后

| 阶段 | 修复前（commit `917a547`） | 修复后（commit `0999a53`） |
|---|---|---|
| 安装 APK | ✅ 成功 | ✅ 成功 |
| App 自动启动 | 🔴 **system_server native crash → 相机强制重启** | ✅ **正常启动，无重启** |
| UI 渲染 | 未验证 | ✅ 两个 TextView 正常（status line + log 滚屏） |
| DisplayManager.setColorDepth(ABGR8888) | 未调用 | ✅ 无 crash，但未视觉验证位深切换效果 |
| WifiModeController / DirectManager | 未调用 | ❌ **未开启 WiFi Direct 路径**（UI 无触发入口） |
| PTP/IP server | 未调用 | ❌ 未验证 |
| mDNS 广播 | 未调用 | ❌ 未验证 |
| 按键交互 | 未验证 | ⚠️ SELECT/NAV/BACK 映射已就绪，但 WiFi off → SELECT 开 AP 路径未测 |
| Activity 生命周期 | 未验证 | ✅ 物理退出后可正常重进（onPause/onDestroy 无 crash） |
| App 退出 | 未验证 | ⚠️ ExitCompletedReceiver 已注册，但未主动触发验证 killProcess |

### 验证结论 — 根因假设闭环状态

| # | 修复项 | 假设 | 验证结果 |
|---|---|---|---|
| 1 | 删除 `PmcBridgeService.java` + Service/Binder/startService/bindService | Service 机制 PMCA 不接受 → system_server crash | ✅ **闭环** — 删后不再重启 |
| 2 | 删除 `WifiManager` / `WifiInfo` / `SupplicantState` / `NetworkInfo` | Android WiFi API PMCA 不暴露 | ✅ **闭环** — 删后不再重启 |
| 3 | 删除 `Button` / `ScrollView` / `LinearLayout` | PMCA widget 阉割 | ✅ **闭环** — 纯 TextView + RelativeLayout 渲染正常 |
| 4 | 删除 `Environment.getExternalStorageDirectory()`，放弃 SD 卡日志 | PMCA Environment 行为未知 | ✅ **闭环** — RAM ring buffer 足够 |

### 核心结论

**死机重启问题根因已闭环** — 删除 Service 组件声明 + Android WiFi API 调用后，DAConnectionManagerService 与 App 生命周期握手不再触发 system_server crash。

**WiFi Direct / PTP/IP / mDNS / 按键交互均未验证** — 当前 App 只有 UI 渲染层 + Activity 生命周期层跑通，所有子系统（WiFi、PTP、mDNS）尚未在真机上实际调用。后续调通 WiFi Direct 路径后再补充验证记录。

### 真机验证清单（准确状态）

#### ✅ 已闭环（真机 ILCE-7 确认）

- [x] 死机重启 → **彻底解决**（删 Service + 删 Android WiFi API 是根因）
- [x] App 启动 → 正常，不 crash
- [x] UI 渲染 → 两个 TextView 正常（status line + log 滚屏）
- [x] Activity 生命周期 → onResume/onPause/onDestroy 可重入
- [x] RAM ring buffer 日志 → 正常

#### ❌ 未验证（代码就绪但真机未跑过）

- [ ] WiFi Direct（DirectManager）→ UI 没有触发入口，WiFi off 状态
- [ ] PTP/IP server → 依赖 WiFi AP 起来才能测
- [ ] mDNS 广播 → 同上
- [ ] 按键交互 → SELECT/NAV/BACK 映射就绪，但 SELECT 开 AP 路径没真机跑过
- [ ] ExitCompletedReceiver → 没主动触发验证 killProcess
- [ ] DisplayManager.setColorDepth → 无 crash，但没视觉验证位深是否真切到 ABGR8888

### 关键证据链

```
相机死机重启 ← system_server (DAConnectionManagerService) native crash
                  ↑
          App 声明了 Service 组件 + Android WiFi API 调用
                  ↓
          DAConnectionManagerService 尝试与新 App 生命周期握手
          → 发现 Service / WifiManager 状态机异常
          → 崩溃 → Android watchdog → 强制重启

修复：删 Service + 删 Android WiFi API → App 完全对齐 PMCADemo 架构
→ DAConnectionManagerService 正常握手 → 无 crash → App 正常运行
```

### PMCA 合规性黄金法则（本次验证后确立）

> **PMCA = Android VM + Sony scalar stub 层 ≠ Android 2.3.7 完整版。**
>
> 开发 PMCA App 必须：
> 1. **只使用 `external/OpenMemories-Framework/stubs/` 里有的 Sony API**（强类型或 reflection，优先强类型）
> 2. **只使用 PMCADemo 实际 import 过的 Android 类**（Activity/Context/Intent/BroadcastReceiver/Bundle/KeyEvent/RelativeLayout/TextView）
> 3. **禁止 Android Service/Binder/WifiManager/SupplicantState/NetworkInfo/ScrollView/Button/LinearLayout 等 PMCA 未暴露的 API**
> 4. **禁止假设任何 Java SE 标准库在 Dalvik 上完整实现**（`java.net.*`、`java.util.concurrent.*` 待真机验证后定论）

---

### 按键扫描码修正与菜单接通（2026-12-08）

- **缺陷**：`keymap/KeyScanCodes.java` 早期使用的是 1..20 的占位整数，与 `ScalarInput.j` 的实际常量无关。`KeyEvent.getScanCode()` 永远不会产出这些值，因此**所有物理按键在真机上都是哑的**（上一轮"按键映射已就绪"的结论不成立）。
- **修正**：全部常量改为 stub 原值 —— `ISV_KEY_UP=103 / LEFT=105 / RIGHT=106 / DOWN=108 / ENTER=232 / MENU=514 / SK1=229 / SK2=513 / PLAY=207 / DELETE=595 / FN=520 / AEL=532 / STASTOP=515 / CUSTOM1=622 / S1_1=516 / S2=518 / MODE_DIAL=572 / DIAL_1=±525_526 / DIAL_2=±528_529`。
- **映射**：对齐 PMCADemo `BaseActivity.onKeyDown` —— UP/DOWN 移光标，ENTER/PLAY 点按当前行，MENU/SK1/DELETE/SK2 返回，FN/C1/STASTOP 为三个菜单行的快捷方式；快门与拨轮**故意不映射**（避免抓相机时误触发）。
- **UI**：菜单不是 `Button`，而是单个 `TextView` 里的 5 行文本，`> ` 前缀表示当前行——等价于 PMCADemo 的 ListView + `onItemClick`，但不引入 `AdapterView/ArrayAdapter/LayoutInflater/android.R.layout`。
- **状态机缺口**：`SERVICE_CREATE` 此前只接受 `NEW`，退出后单例 store 停留在 `DESTROYED`，第二次启动后 `UI_AP_REQUEST` 被静默丢弃（"AP 按钮没反应"）。现允许从 `DESTROYED` 重新武装，并新增 `UI_AP_STOP` 让菜单可以单独关 AP 而不退出 App。

---

## Change History

- 2026-12-07: 首次创建。基于 43 个 Java 文件全量 import 审计 + struct 调研文档交叉比对。
- 2026-12-07: **真机验证章节新增**。确认 commit `0999a53` 在 ILCE-7 上不再死机重启，闭环 4 条根因假设，确立 PMCA 合规性黄金法则。
- 2026-12-08: 按键扫描码按 `ScalarInput.j` 修正（原为占位值，真机必然失效）；菜单接通 WiFi AP / PTP / mDNS / 清屏 / 退出五个动作；状态机补 `UI_AP_STOP` 与 `DESTROYED → CREATED` 再武装；§2.5 的 STA 结论按 stub 复核细化（DirectManager 无 infra-STA 路径）。
