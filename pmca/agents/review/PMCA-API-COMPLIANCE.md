# PMCA App — API 合规性审计（严格模式）

> **审计原则（2026-12-08 修订）**：PMCA 是叠加了 Sony OEM 层的 Android 2.3.7（API 10）。判断某个 API 是否可用，必须区分**两类完全不同的来源**：
>
> | 来源 | 覆盖范围 | 能否用来判断"设备上有没有" |
> |---|---|---|
> | `platforms/android-{compileSdk}/android.jar` | 公共 Android SDK（`android.*`、部分 `java.*` 签名） | 只能证明**编译期**可解析 |
> | `external/OpenMemories-Framework/stubs/`（`.j` 文件） | **仅** Sony 私有增量（`com.sony.*`） | **不能**。stubs 不是平台 API 白名单 |
>
> **早期版本的错误前提**：曾把"不在 stubs 里"推成"设备上不存在"，据此禁用 `ListView` / `Button` / `LinearLayout` / `WifiManager` 等。该推断不成立 —— stubs 从设计上只补公共 SDK 缺失的 Sony 类，`android.*` 永远不在其中，却始终由平台提供。证据与更正见 §九。
>
> **证据标注约定（强制）**：本文档每条结论必须带标签 —— `✅ 已实测`（真机行为）、`📄 已读源码`（stubs / PMCADemo / 本仓构建配置）、`❔ 未验证`（推断，无直接证据）。**未验证的内容必须显式写"未验证"，不得表述为结论，也不得据此删除代码。**
>
> struct 调研文档（`pmca/agents/struct/*.md`）只覆盖 Sony scalar 私有 API，**不覆盖 Android 标准 API 的支持情况**。
>
> 审计时间：2026-12-07 相机启动仍会死机重启 — 本文档旨在定位根因。

---

## 一、API 分类体系（四类）

| 类别 | 判定标准 | 处理策略 |
|---|---|---|
| ✅ **Sony Stub 验证** | external stubs `.j` 文件里有签名，PMCADemo 实际调用过 | 强类型 import，compileOnly stub |
| ❔ **待测（stubs 未覆盖、PMCADemo 未调用）** | 公共 SDK 有签名，但 PMCADemo 与 struct 文档均无使用记录 | 记为待测项，**不得**直接判定设备不支持，更不得据此删除 |
| 📝 **Java SE 1.0（Open Question）** | `java.io.*`、`java.net.*`、`java.util.*` 基础类。Android 1.0 就有，但 PMCA 是否完整实现需真机确认 | 暂保留，记为 Open Question |
| 🔴 **Java SE 5+（Open Question）** | `java.util.concurrent.*`、`java.util.concurrent.atomic.*`。Android 2.3.7 Dalvik 是 Java 5 VM，理论上有，但 stubs/PMCADemo 零使用 | 暂保留，记为 Open Question |

---

## 二、逐文件 import 合规性核查

### 2.1 PmcBridgeService.java — 🔴 整体问题最多

| import | 类别 | 证据 | 状态 |
|---|---|---|---|
| `android.app.Service` | ✅ 平台 SDK | `📄` PMCADemo 未使用；`✅` 本仓声明该组件后真机必崩（§八） | 删除 —— **唯一有实测支持的兼容性问题** |
| `android.content.Intent` | ✅ 平台 SDK | Intent 本身 PMCA 有（BroadcastReceiver 用它） | ✅ 可保留 |
| `android.os.Binder` | ✅ 平台 SDK | `📄` PMCADemo 未使用；属 Service 机制的一部分 | 随 Service 一并删除（`❔` 单独可用性未验证） |
| `android.os.IBinder` | ✅ 平台 SDK | `📄` PMCADemo 未使用；属 Service 机制的一部分 | 随 Service 一并删除（`❔` 单独可用性未验证） |
| `com.sony.jp.androidsystemstateservice.AndroidSystemStateService` | ✅ Sony Stub | `📄` stubs 有签名；`📄` PMCADemo 零使用（BaseActivity 用的是 framework `DisplayManager` wrapper）。`✅` **本仓真机实测**：ILCE-7 上构造 + `resume()` + `suspend()` 均不抛异常、不崩溃（`MainActivity.java:194-243`） | ✅ 可用；`❔` 返回值语义与"是否真的维持显示子系统"未验证 |

**Service 类本身在 PMCADemo 里完全不存在**。`📄` 引 `✅` 本仓实测：声明 `Service` 组件的版本必崩。**至于为什么** —— "PMCA 框架对带 Service 组件的 App 做特殊检查或直接拒绝" 属 `❔ 未验证` 的机制猜测，没有任何日志或反汇编证据。

### 2.2 MainActivity.java — ⚠️ Service 绑定（UI 控件一项已澄清，见 §九）

| import | 类别 | 证据 | 状态 |
|---|---|---|---|
| `android.app.Activity` | ✅ 平台 SDK | PMCADemo BaseActivity 继承它 | ✅ 保留（基础类） |
| `android.content.ServiceConnection` | ✅ 平台 SDK | `📄` PMCADemo 未使用；属 Service 机制的一部分 | 随 Service 一并删除（`❔` 单独可用性未验证） |
| `android.os.IBinder` | ✅ 平台 SDK | `📄` PMCADemo 未使用；属 Service 机制的一部分 | 随 Service 一并删除（`❔` 单独可用性未验证） |
| `android.os.Bundle` | ✅ 平台 SDK | Activity.onCreate 必须 | ✅ 保留 |
| `android.content.Intent` | ✅ 平台 SDK | BroadcastReceiver / sendBroadcast | ✅ 保留 |
| `android.content.IntentFilter` | ✅ 平台 SDK | registerReceiver 必须 | ✅ 保留 |
| `android.content.ComponentName` | ✅ 平台 SDK | getComponentName() 是 Activity 方法 | ✅ 保留 |
| `android.content.Context` | ✅ 平台 SDK | 基础类 | ✅ 保留 |
| `android.view.KeyEvent` | ✅ 平台 SDK | PMCADemo BaseActivity.onKeyDown 用它 | ✅ 保留 |
| `android.view.View` | ✅ 平台 SDK | setOnClickListener 等 | ✅ 保留 |
| `android.widget.TextView` | ✅ 平台 SDK | `📄` PMCADemo `activity_wifi.xml`（`@+id/logView`）、`log.xml`、`ListAdapter.getView` 直接使用；真机渲染正常（§八） | ✅ 保留 |
| `android.widget.Button` / `ScrollView` / `LinearLayout` | ✅ 平台 SDK | `📄` `LinearLayout` 出现在 `image_list_item.xml`；`Button`/`ScrollView` 无使用记录 → `❔ 未验证`。三者与 `ListView` 同属 `android.widget`/`android.view`、同一 classloader —— "PMCADemo 未使用" 推不出 "PMCA 不存在" | ❔ 未验证（无证据表明不可用） |
| `com.sony.scalar.hardware.avio.DisplayManager` | ✅ Sony Stub | stubs 有，PMCADemo BaseActivity 实际用 | ✅ |
| `com.sony.scalar.sysutil.didep.Gpelibrary` | ✅ Sony Stub | stubs 有，PMCADemo BaseActivity 实际用 | ✅ |

**结论**：`ServiceConnection` + `IBinder` + `bindService/unbindService/startService/stopService` 整套随 Service 一并移除，MainActivity 改成 Activity-only。**依据是"声明 `Service` 组件会崩"这一条 `✅` 实测结论**（§八 第 1 条），而不是"这些类不存在" —— 它们都属于标准 SDK。

### 2.3 WifiModeController.java — ⚠️ WifiManager + NetworkInfo

| import | 类别 | 证据 | 状态 |
|---|---|---|---|
| `android.net.wifi.WifiManager` | ✅ 平台 SDK | `📄` **PMCADemo 在用** —— `WifiActivity.java:10,20,34,63-66,79,105,130`：`getSystemService(WIFI_SERVICE)`、`setWifiEnabled()`、`getConnectionInfo()`、`WIFI_STATE_CHANGED_ACTION` | ⚠️ 可用。本仓改走 `DirectManager` 是**产品选择**（P2P-only），不是兼容性约束 |
| `android.net.NetworkInfo` | ✅ 平台 SDK | `📄` PMCADemo `WifiActivity.java:7,53` 读取 `EXTRA_NETWORK_INFO` 并取 `getDetailedState()` | ⚠️ 可用 |
| `com.sony.wifi.direct.DirectManager` | ✅ Sony Stub | stubs 有，PMCADemo WifiDirectActivity 用 | ✅ |
| `com.sony.wifi.direct.DirectConfiguration` | ✅ Sony Stub | stubs 有，PMCADemo WifiDirectActivity 用 | ✅ |

### 2.4 WifiStateMonitor.java — ⚠️ 3 个 WifiManager 广播 + SupplicantState

| import | 类别 | 证据 | 状态 |
|---|---|---|---|
| `android.net.wifi.WifiManager` | ✅ 平台 SDK | `📄` PMCADemo 在用（`WifiActivity.java:34,63-66`） | ⚠️ 可用 |
| `android.net.wifi.WifiInfo` | ✅ 平台 SDK | `📄` PMCADemo 在用（`WifiActivity.java:9,46,130-132`，含 `WifiInfo.getDetailedStateOf`） | ⚠️ 可用 |
| `android.net.wifi.SupplicantState` | ✅ 平台 SDK | `📄` PMCADemo 在用（`WifiActivity.java:8,46`，强转 `EXTRA_NEW_STATE`） | ⚠️ 可用 |
| `android.net.NetworkInfo` | ✅ 平台 SDK | `📄` PMCADemo 在用（`WifiActivity.java:7,53`） | ⚠️ 可用 |
| `com.sony.wifi.direct.DirectManager` | ✅ Sony Stub | stubs 有 | ✅ |
| `com.sony.wifi.direct.DirectConfiguration` | ✅ Sony Stub | stubs 有 | ✅ |

**WifiStateMonitor 注册了 8 个 BroadcastReceiver，其中 3 个是 WifiManager/WifiInfo/SupplicantState 的。** `📄` 同类广播在 PMCADemo `WifiActivity.java:63-65` 中被正常注册（`WIFI_STATE_CHANGED_ACTION` / `SUPPLICANT_STATE_CHANGED_ACTION` / `NETWORK_STATE_CHANGED_ACTION`），无失败记录。删掉它们属于**产品收敛**（本仓只走 P2P，不监听 STA 状态），不是兼容性必需。

### 2.5 IpAddressProvider.java — 📄 产品上删除（不走 STA；与兼容性无关）

| import | 类别 | 状态 |
|---|---|---|
| `android.net.wifi.WifiManager` | ✅ 平台 SDK | 删除 |
| `android.net.wifi.WifiInfo` | ✅ 平台 SDK | 删除 |

**PMCA 不走 STA 模式，IP 地址从 `DirectConfiguration` 取或用 GO 默认 IP（192.168.122.1）**。
准确说法（2026-12-08 以 stub 复核，详见 `pmca/agents/struct/OPENMEMORIES-API-WIFI.md` §6）：`DirectManager` 只建模 GO / P2P-Client 两种**P2P 角色**，没有“加入既有 AP”的 infra-STA 路径；infra STA 属 `WifiSettingManager`（另一系统服务，未采用）。因此本仓库只有 AP(GO) 一种联网形态，STA 相关 Phase（`STA_CONNECTING`/`STA_READY`）与 `WIFI_STA_IP` 事件为将来预留，当前无生产代码触发。

### 2.6 StaManager.java — 📄 产品上删除（不走 STA；与兼容性无关）

PMCA 不走 STA，只走 AP (DirectManager)。

### 2.7 StoragePaths.java — ⚠️ `Environment.getExternalStorageDirectory()`

| import | 类别 | 证据 | 状态 |
|---|---|---|---|
| `android.os.Environment` | ✅ 平台 SDK | `📄` **PMCADemo 在用，不是硬编码**：`Logger.java:8-9` = `new File(Environment.getExternalStorageDirectory(), "PMCADEMO/LOG.TXT")`，并 `mkdirs()` + `FileWriter` 追加写 | ⚠️ 可用；本仓改硬编码路径属**产品选择**（避开 Environment 返回 `null` 的边界），不是兼容性必需 |

### 2.8 ExitCompletedReceiver.java + BootCompletedReceiver.java — ✅ 干净

纯 `BroadcastReceiver` + `android.os.Process.killProcess()`。PMCADemo 完全一致。

### 2.9 CameraKeyDispatcher.java — ✅ 干净

只用 `android.view.KeyEvent`，PMCADemo 同样模式。

---

## 三、非 import 但运行时调用的 Android API

即使 import 没显式声明（内联调用），也必须核查：

| 运行时调用 | 位置 | 证据 | 状态 |
|---|---|---|---|
| `startService(Intent)` | MainActivity.onCreate | `📄` PMCADemo 未使用；随 Service 移除 | 删除 |
| `bindService(Intent, ServiceConnection, BIND_AUTO_CREATE)` | MainActivity.onCreate | `📄` PMCADemo 未使用；随 Service 移除 | 删除 |
| `unbindService(ServiceConnection)` | MainActivity.onDestroy + releaseBridge | `📄` PMCADemo 未使用；随 Service 移除 | 删除 |
| `stopService(Intent)` | MainActivity.releaseBridge | `📄` PMCADemo 未使用；随 Service 移除 | 删除 |
| `Service.onStartCommand()` | PmcBridgeService | `📄` PMCADemo 未使用；随 Service 移除 | 删除 |
| `Service.onBind()` | PmcBridgeService | `📄` PMCADemo 未使用；随 Service 移除 | 删除 |
| `Service.onCreate()` / `onDestroy()` | PmcBridgeService | `📄` PMCADemo 未使用；随 Service 移除 | 删除 |
| `Context.getSystemService(Context.WIFI_SERVICE)` | WifiModeController / IpAddressProvider / StaManager | `📄` **PMCADemo 在用**（`WifiActivity.java:34`） | ⚠️ 可用；本仓不用仅因产品只走 P2P |
| `Context.getSystemService("wifi-direct")` | WifiModeController.initDirect | PMCADemo WifiDirectActivity 用 ✅ | **保留** |
| `registerReceiver(IntentFilter)` / `unregisterReceiver` | 多处 | PMCADemo 用 ✅ | 保留 |
| `sendBroadcast(Intent)` | notifyPmcaAppInfo + APO + Exit | PMCADemo 用 ✅ | 保留 |
| `Activity.runOnUiThread(Runnable)` | MainActivity | PMCADemo 没显式用，但 Activity 标准方法 | Open Question |
| `android.graphics.Color.parseColor(String)` | MainActivity.setDot | PMCADemo 没显式用 | Open Question |

---

## 四、Sony Stub API 验证（签名层 `📄`；运行期行为 `❔`）

我们的 stub 签名已在 commit `d0efa3f` 阶段逐项对照 external stubs `.j` 文件核查过：

| Sony API | .j 文件路径 | 核心方法/常量 | 状态 |
|---|---|---|---|
| `com.sony.scalar.sysutil.didep.Gpelibrary` | `stubs/.../Gpelibrary.j` | `changeFrameBufferPixel(GS_FRAMEBUFFER_TYPE)` + `ABGR8888` / `RGBA4444` | ✅ |
| `com.sony.scalar.hardware.avio.DisplayManager` | `stubs/.../avio/DisplayManager.j` | `finish()` + `releaseDisplayStatusListener()` + `<init>()` | ✅ |
| `com.sony.jp.androidsystemstateservice.AndroidSystemStateService` | `stubs/.../AndroidSystemStateService.j` | `resume()` + `suspend()` | ✅ 签名 `📄` / 调用不崩 `✅` 本仓真机 |
| `com.sony.wifi.direct.DirectManager` | `stubs/.../DirectManager.j` | `WIFI_DIRECT_SERVICE` + 8 个广播常量 + `setDirectEnabled/getConfigurations/startGo/removeGroup` | ✅ |
| `com.sony.wifi.direct.DirectConfiguration` | `stubs/.../DirectConfiguration.j` | `implements Parcelable` + `CREATOR`/`describeContents`/`writeToParcel`/`toString` + 8 个 getter（`getSsid/getPreSharedKey/getGoDevAddress/getP2PIfAddress/getIfName/getNetworkId/getFreq/getOperatingMode`）+ 4 个内嵌常量类 | ✅ 签名 `📄`；Parcel 字段布局 `❔ 未验证`（stub 为 no-op，真机走 boot classpath 真类） |

---

## 五、Open Questions（暂保留，真机验证后定论）

### 5.1 Java SE 1.0 类

| 类 | 使用位置 | 状态 |
|---|---|---|
| **`java.io.File` / `FileInputStream` / `FileOutputStream`** | FileSystemDcimProvider（DCIM 枚举 + 文件读取） | `📄` **PMCADemo 在用**：`Logger.java:8-19` 用 `Environment.getExternalStorageDirectory()` 拼出日志路径，`mkdirs()` + `FileWriter` 追加写；工程 import 面含 `java.io.*` / `File` / `FileInputStream` / `FileOutputStream`。**"Framework + PMCADemo 零使用 File" 是错的。** 但"能否读写 DCIM 具体目录"仍 `❔ 未验证`（权限与挂载点未测） |
| `java.io.IOException` / `InputStream` / `OutputStream` | 全项目 | `📄` `IOException` PMCADemo 在用（`WifiActivity.java:15` import、`:69` catch；`Logger.java:19` catch）；`InputStream`/`OutputStream` 属同一 libcore 包，无证据表明缺失 |
| `java.io.ByteArrayInputStream` / `ByteArrayOutputStream` | DnsCodec / MdnsRecords / PacketReader / PacketWriter | `📄` Framework 用了 `ByteArrayInputStream`（ImageInfo） |
| **`java.net.ServerSocket` / `Socket`** | PtpIpServer（PTP/IP TCP/15740） | `📄` **有强间接证据**：PMCADemo 在设备上跑 `HttpServer extends NanoHTTPD`（`WifiActivity.onResume` 启动、端口 8080），nanohttpd 内部依赖 `java.net.ServerSocket` + `Socket`。**"PMCADemo 不做网络服务器" 是错的。** 运行时是否启动成功 `❔ 未验证`（异常被吞掉：`catch (IOException e) {}`） |
| **`java.net.DatagramSocket` / `DatagramPacket`** | MdnsAnnouncer（mDNS UDP/5353） | ❔ **未验证** —— PMCADemo 无 UDP 使用记录，也没有反证。UDP socket 是否暴露未知 |
| `java.net.InetAddress` / `UnknownHostException` | MdnsRecords | ❔ **未验证** —— 无 PMCADemo 或 Framework 使用记录 |
| `java.util.ArrayList` / `List` / `Arrays` / `Collections` | 全项目 | ✅ Framework + PMCADemo 都用 |
| `java.util.HashMap` / `Map` | FileTypeMapper | ✅ Framework BiMap 用 HashMap |
| `java.util.Date` | ObjectInfoBuilder / ServerEvent | ✅ Framework ImageInfo 用 Date |

### 5.2 Java SE 5+ 类

| 类 | 使用位置 | 状态 |
|---|---|---|
| `java.util.concurrent.atomic.AtomicBoolean` | PtpIpServer / LifecycleScope | ❔ **未验证** —— Java 5 concurrent 包，Android 2.3.7 Dalvik 理论上有；`📄` PMCADemo 未使用（其 `Timer`/`TimerTask` 是 `java.util` 而非 concurrent）。不得写成"可能没实现"的定论 |
| `java.util.concurrent.LinkedBlockingQueue` | PtpIpServer | ❔ **未验证** —— 与上条同源，无使用记录亦无失败记录 |

### 5.3 Android UI 控件

| 类 | 使用位置 | 证据 |
|---|---|---|
| `android.widget.TextView` | `activity_home.xml` | `📄` PMCADemo 直接使用 → `✅ 已实测`（真机渲染正常） |
| `android.widget.ListView` / `ArrayAdapter` / `LayoutInflater` / `android.R.layout.*` | 未使用（当前用 TextView 菜单） | `📄` PMCADemo 全在用：`list.xml` 有 `<ListView>`，`MainActivity:65-67` `setAdapter`/`setOnItemClickListener`，`ListAdapter` 用 `LayoutInflater` + `android.R.layout.simple_list_item_2`。`android.R` 资源只能由设备框架解析 → 平台提供。本仓未实测，但无证据不可用 → `❔ 未验证（有强间接证据）` |
| `android.widget.Button` | `activity_home.xml`（`btn_ap` / `btn_sta`），`MainActivity` 里 `setOnClickListener` + `setEnabled` + `requestFocus` | ✅ **已实测（2026-12-08，ILCE-7 真机）** —— 焦点在按钮间移动、确认键触发按钮点击、`setEnabled(false)` 生效、点击回调到达业务层，全部正常。PMCADemo 无使用记录，但"未使用"不等于"不可用"，此处由真机实测直接证明可用 |
| `android.widget.ScrollView` | 未使用（本屏明确不允许滚动） | ❔ **未验证** —— PMCADemo 无使用记录；本仓不需要它，因此不必验证 |
| `android.widget.LinearLayout` | 未使用 | `📄` PMCADemo `image_list_item.xml` 在用 |
| `android.graphics.Color.parseColor` | 早期 `MainActivity.setDot`（当前已无此调用） | `❔ 未验证` —— `android.graphics.Color` 是纯 Java 静态工具类，风险低但本仓未实测 |

### 5.4 Intent.getParcelableExtra 的重载

`Intent.getParcelableExtra(String)` 从 Android 1.0 起就存在，它本身不依赖任何 stub。真正需要对齐的是**被取出的对象**：`WifiStateMonitor` 里 `(DirectConfiguration) i.getParcelableExtra(EXTRA_DIRECT_CONFIG)` 是「接口 `Parcelable` → 类 `DirectConfiguration`」的强转，编译期合法（`Parcelable` 是接口、目标类非 final），运行期拿到的是框架真类的实例。

上游 `DirectConfiguration.j:3` 明确 `.implements android/os/Parcelable`，因此 stub 曾经缺这一接口属于**声明面与上游不一致**（不是崩溃点，但会让 stub 描述出一个设备上并不存在的类型）。已修正为与上游同形：`implements Parcelable` + `CREATOR` + `describeContents/writeToParcel`。`writeToParcel` 没有实现 parcel 布局（上游 .j 无方法体，PMCADemo 也无写-读往返用例），标 `❔ 未验证`；真机上 parent-first 委派保证加载的是 boot classpath 真类，stub 方法体不会执行。

---

## 六、修复优先级

| 优先级 | 修复项 | 依据 | 证据级别 |
|---|---|---|---|
| **P0** | **删除 PmcBridgeService + MainActivity 的 Service 绑定** | 声明 `Service` 组件会导致 system_server crash | ✅ 已实测（但未与其他修复隔离） |
| **P0** | **删除 StaManager.java + IpAddressProvider.java** | 本仓只做 P2P（GO），不做 infra-STA | 📄 产品决策 |
| **P1** | **WifiStateMonitor 去掉 3 个 WifiManager 广播** | 本仓只监听 DirectManager 事件 | 📄 产品收敛（**不是**兼容性必需） |
| **P1** | **StoragePaths 硬编码路径替代 Environment** | `Environment` 在 PMCA 上的行为未测 | ❔ 未验证 |
| **P2** | **保留 Open Question 项** | 真机验证前不动 | — |

> **已从本表移除的项**：原 "P0 删除 `WifiManager` / `SupplicantState` / `NetworkInfo`"（依据写作"PMCA 上不存在 → native crash"）。该依据已被 `📄` 证据推翻（PMCADemo `WifiActivity` 正常使用），降级为产品收敛项，不再是修复项。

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
| 按键交互 | 未验证 | ✅ **Button 上真实可用**（2026-12-08 复测，见下节）：方向键在两枚 `Button` 间移动焦点、确认键触发 `OnClickListener`、MENU 走虚拟键链路退出/停止；⚠️ 但"确认键 → 真的开出热点"当时未成功，见下一版记录 |
| Activity 生命周期 | 未验证 | ✅ 物理退出后可正常重进（onPause/onDestroy 无 crash） |
| App 退出 | 未验证 | ⚠️ ExitCompletedReceiver 已注册，但未主动触发验证 killProcess |

### 2026-12-08 补充实测 —— 标准控件 `android.widget.Button` 在 PMCA 上可用

界面对齐规范后重新上真机，本轮要验证的核心问题就是 **`android.widget` 下的 `Button` 到底能不能用**（历史上 `Button` 曾被连同 `Service` 一起删除，但归因从未隔离，见上表第 3 项）。结论是**可以用**，这推翻了"PMCA widget 阉割"的假设：

| 验证点 | 方法 | 结果 |
|---|---|---|
| 控件能否实例化 / 渲染 | `activity_home.xml` 里 `btn_ap` / `btn_sta` 两枚 `Button`，交给 `LayoutInflater` 解析 | ✅ 正常显示，无 crash |
| 是否可获得焦点 | `requestFocus()` + 方向键 LEFT/RIGHT | ✅ 焦点在 AP / STA 之间切换，视觉焦点框正常 |
| 确认键能否触发点击 | 扫描码 232 → `VirtualKey.CONFIRM` → `UiAction.ACTIVATE` | ✅ `OnClickListener` 回调到达业务层（日志出现 "AP mode requested"） |
| `setEnabled` 是否生效 | AP 生效后禁掉两枚按钮 | ✅ 灰色不可聚焦 |
| 是否有 `android.widget` 相关 crash | 全程观察 | ✅ 无 |

**因此**：§5.3 中 `Button` 由 `❔ 未验证` 升级为 `✅ 已实测`。`ScrollView` 仍为 `❔`，但本屏按产品要求整屏不滚动，不需要它，无需验证。注意这次实测**只覆盖 `Button`**，`ListView` / `ArrayAdapter` / `ImageView` 等的"可用"仍只是 `📄` 级间接证据。

> 同一轮实测暴露的**非控件问题**：确认键确实点到了按钮、日志也写了"要进 AP 模式"，但热点没起来、操作区没切展示区。控件层无误，问题在 WiFi 调用链 —— 详见 `pmca/agents/design/ui.md` 的 AP 启动小节。

### 验证结论 — 根因假设状态

| # | 修复项 | 假设 | 验证结果 |
|---|---|---|---|
| 1 | 删除 `PmcBridgeService.java` + Service/Binder/startService/bindService | Service 机制 PMCA 不接受 → system_server crash | ✅ **已实测** —— 删后不再重启。**但有混淆**：与第 2–4 项同处 commit `0999a53`，未做单项隔离 |
| 2 | 删除 `WifiManager` / `WifiInfo` / `SupplicantState` / `NetworkInfo` | Android WiFi API PMCA 不暴露 | ❔ **前提被推翻** —— `📄` PMCADemo `WifiActivity` 全面在用（含 `setWifiEnabled`、`getConnectionInfo`、`Formatter.formatIpAddress`）。"删后不再重启" 只说明删除无害，**不能**反推这些 API 会导致 crash |
| 3 | 删除 `Button` / `ScrollView` / `LinearLayout` | PMCA widget 阉割 | ❔ **归因无依据** —— 与 1/2 同处 commit `0999a53`，未做单项隔离；且 `📄` PMCADemo 使用 `ListView`/`ArrayAdapter`/`LinearLayout`/`ImageView` 均正常 |
| 4 | 删除 `Environment.getExternalStorageDirectory()`，放弃 SD 卡日志 | PMCA Environment 行为未知 | ❔ **归因无依据** —— `📄` PMCADemo import 了 `android.os.Environment`；同批提交，未隔离。保留 RAM ring buffer 是产品选择，不是兼容性必需 |

### 核心结论

**死机重启：只有第 1 条（Service）是 `✅ 已实测` 的候选根因；第 2–4 条均为 `❔ 未验证`。** 四条修复在同一 commit `0999a53` 中一起落地，**没有做单项隔离**，因此在逻辑上无法排除"只删 Service 就已足够"。`📄` 证据（PMCADemo 真机使用 `WifiManager`/`ListView`/`LinearLayout`）使第 2、3 条的前提更可能不成立。若要收紧结论，需构造"保留 WiFi API、只删 Service"的对照版本单独复验 —— **在此之前，不要把"删 WiFi API / 删标准控件"写成已验证的根因。**

**WiFi Direct / PTP/IP / mDNS / 按键交互均未验证** — 当前 App 只有 UI 渲染层 + Activity 生命周期层跑通，所有子系统（WiFi、PTP、mDNS）尚未在真机上实际调用。后续调通 WiFi Direct 路径后再补充验证记录。

### 真机验证清单（准确状态）

#### ✅ 已实测（真机 ILCE-7 确认）

- [x] 死机重启 → **不再复现**（`0999a53` 之后未再重启）。⚠️ 归因未隔离：该 commit 同时删了 Service、WiFi API、标准控件、Environment 四类东西，**不能**据此认定"四者都是根因"
- [x] App 启动 → 正常，不 crash
- [x] UI 渲染 → 两个 TextView 正常（status line + log 滚屏）
- [x] Activity 生命周期 → onResume/onPause/onDestroy 可重入
- [x] RAM ring buffer 日志 → 正常
- [x] **`android.widget.Button`（2026-12-08）** → 渲染、聚焦、方向键导航、确认键点击回调、`setEnabled` 全部正常（详见上一节）
- [x] **按键三层链路（2026-12-08）** → 扫描码 → `VirtualKey` → `UiAction` 通路成立；MENU（514）在 standby 态退出 App、在 hotap 态退出 AP

#### ❌ 未验证（代码就绪但真机未跑过）

- [ ] WiFi Direct（DirectManager）→ UI 没有触发入口，WiFi off 状态
- [ ] PTP/IP server → 依赖 WiFi AP 起来才能测
- [ ] mDNS 广播 → 同上
- [ ] 按键交互 → 映射与点击已实测可用；**AP 启动链路本身**仍未跑通（2026-12-08 复测：热点未起，正在修）
- [ ] ExitCompletedReceiver → 没主动触发验证 killProcess
- [ ] DisplayManager.setColorDepth → 无 crash，但没视觉验证位深是否真切到 ABGR8888

### 关键证据链（`❔ 未验证` —— 这是假设，不是已证实的调用链）

> 下方"握手失败"的中间环节**没有任何日志或反汇编证据**：`DAConnectionManagerService` 的具体崩溃点、它是否读取 App 的 manifest、watchdog 触发条件，全部是推断。`✅` 只有两端：修复前必重启、修复后不重启。

```
相机死机重启 ← system_server (DAConnectionManagerService) native crash
                  ↑                                    ❔ 未验证：崩溃点与触发条件
          App 声明了 Service 组件 + Android WiFi API 调用      ❔ 未验证：WiFi API 一项已被 PMCADemo 反证
                  ↓
          DAConnectionManagerService 尝试与新 App 生命周期握手  ❔ 未验证：握手机制本身未被观测到
          → 崩溃 → Android watchdog → 强制重启
```

**可下的最小结论（`✅`）**：声明 `Service` 组件的 PMCA App 在 ILCE-7 上会导致 system_server 崩溃重启；不声明则不崩。**其余因果细节待单独复验。**

### PMCA 合规性黄金法则（本次验证后确立）

> **PMCA = Sony OEM 层（`com.sony.*`）叠加在 Android 2.3.7（API 10）之上，不是另起的虚拟机。**
>
> 开发 PMCA App：
> 1. **Sony 私有 API** 只能来自 `external/OpenMemories-Framework/stubs/`（`com.sony.*`），优先强类型。`📄`
> 2. **Android 标准 API 来自平台，不来自 stubs。** 判定可用性只有两个源：编译期 `android.jar`（`compileSdk`）、运行期设备 bootclasspath。`📄`
> 3. **"PMCADemo 没 import" ≠ "PMCA 不支持"。** PMCADemo 是样例不是 API 全集；stubs 只补公共 SDK 缺失部分，永远不能当白名单用。`📄`
> 4. **已知不兼容**：目前唯一有实测支持的是 **声明 `Service` / `Binder` 组件**（`✅`，§八 第 1 条）。`WifiManager` 系列已被 PMCADemo 反证可用。其余全部记为 `❔ 未验证`。
> 5. **Java SE 标准库**（`java.net.*`、`java.util.concurrent.*`、`java.io.File`）在 PMCA Dalvik 上的完整性 `❔ 未验证` —— 需真机确认，不得写成定论。
> 6. **`compileSdk` 应与设备 API level 对齐。** 本仓 `compileSdk 25` vs 设备 API 10：javac 会放过 API 11–25 才有的符号，运行时才会 `NoSuchMethodError` / `NoClassDefFoundError`。这是"设备上到底有没有"最现实的风险源（`❔` 本仓尚未做 API 10 校验）。
> 7. **删除任何代码前，必须有"设备不支持"的直接证据。** "stubs 里没有"、"样例没用过"、"删了就不崩"都不构成充分证据（后者缺单项隔离）。

---

### 按键扫描码修正与菜单接通（2026-12-08）

- **缺陷**：`keymap/KeyScanCodes.java` 早期使用的是 1..20 的占位整数，与 `ScalarInput.j` 的实际常量无关。`KeyEvent.getScanCode()` 永远不会产出这些值，因此**所有物理按键在真机上都是哑的**（上一轮"按键映射已就绪"的结论不成立）。
- **修正**：全部常量改为 stub 原值 —— `ISV_KEY_UP=103 / LEFT=105 / RIGHT=106 / DOWN=108 / ENTER=232 / MENU=514 / SK1=229 / SK2=513 / PLAY=207 / DELETE=595 / FN=520 / AEL=532 / STASTOP=515 / CUSTOM1=622 / S1_1=516 / S2=518 / MODE_DIAL=572 / DIAL_1=±525_526 / DIAL_2=±528_529`。
- **映射**：对齐 PMCADemo `BaseActivity.onKeyDown` —— UP/DOWN 移光标，ENTER/PLAY 点按当前行，MENU/SK1/DELETE/SK2 返回，FN/C1/STASTOP 为三个菜单行的快捷方式；快门与拨轮**故意不映射**（避免抓相机时误触发）。
- **UI**：菜单不是 `Button`，而是单个 `TextView` 里的 5 行文本，`> ` 前缀表示当前行——等价于 PMCADemo 的 ListView + `onItemClick`，但不引入 `AdapterView/ArrayAdapter/LayoutInflater/android.R.layout`。
  - ⚠️ **该取舍的前提已被推翻（2026-12-08）**：当初的"不引入"是为满足"只许 TextView"这条过度收紧的规则（见 §九）。`📄` PMCADemo 的 `list.xml` + `ListAdapter` 证明这套控件在真机上可用。代价是丢掉了系统选中高亮、两行排版与滚动——**这是自加限制换来的，不是平台限制**。若要恢复原生列表体验，改用 `ListView` + `ArrayAdapter` + `android.R.layout.simple_list_item_2` 属 `❔ 未验证但证据充分`，建议先在真机上单独试一次。
- **状态机缺口**：`SERVICE_CREATE` 此前只接受 `NEW`，退出后单例 store 停留在 `DESTROYED`，第二次启动后 `UI_AP_REQUEST` 被静默丢弃（"AP 按钮没反应"）。现允许从 `DESTROYED` 重新武装，并新增 `UI_AP_STOP` 让菜单可以单独关 AP 而不退出 App。

---

## 九、证据修正：Android 标准控件从哪来（2026-12-08）

> 组件级逐条证据（哪些是 OpenMemories wrapper、哪些直接调 stub、哪些直接调 Android，各自在哪个文件第几行）见 [`pmca/agents/struct/PMCADEMO-API-INVENTORY.md`](../struct/PMCADEMO-API-INVENTORY.md)。本节只保留结论与未验证项。

### 9.1 已确认（`📄`）

- **PMCADemo 编译目标是 API 10**：`external/PMCADemo/app/build.gradle` → `compileSdkVersion 10`，依赖仅 `framework` / `stubs(provided)` / `nanohttpd`，**没有任何第三方 UI 库**。
- **PMCADemo 大量使用 `android.widget.*`**（`📄` 源码）：`list.xml` 含 `<ListView>`；`MainActivity.java:65-67` 做 `findViewById(R.id.listView)` + `setAdapter` + `setOnItemClickListener`；`ListAdapter` 继承 `ArrayAdapter`，用 `LayoutInflater` 与 `android.R.layout.simple_list_item_2` / `android.R.id.text1,text2`；`WifiActivity` 用 `WifiManager` / `WifiInfo` / `SupplicantState` / `NetworkInfo` / `Formatter`；`image_list_item.xml` 含 `<LinearLayout>`。
- **`android.R` 是平台资源表**，只能由 `platforms/android-10/android.jar` 提供，任何 stub 或第三方库都提供不了。它能编译、能 inflate，说明运行时由设备框架提供资源与类。
- **安装方式是 PackageManager 装真 APK**（`external/Sony-PMCA-RE/docs/AppInstallation.md`：ScalarAInstaller "installs it using the package manager"），App 运行在相机 system_server 的进程模型与资源体系内。

**结论（`📄`）**：`android.*` 控件由相机自带的 Android 框架（bootclasspath）提供 —— 不在 stubs、不在本仓 APK、也不是 Java 桌面 GUI（Dalvik 没有 AWT/Swing）。

### 9.2 未验证（`❔`）—— 显式标注，不得当结论用

| 断言 | 状态 | 说明 |
|---|---|---|
| 运行期具体是 `/system/framework/framework.jar` | ❔ 未验证 | 按 AOSP Gingerbread 默认布局推断，**未在本机固件上核实**。且 `java.*` 实际来自 `core.jar`（libcore），`android.*` 才在 `framework.jar`；bootclasspath 还含 `ext.jar` / `android.policy.jar` / `services.jar` 等 |
| `scalar.jar` / `wifi-direct.jar` / `scalar-sysutil.jar` 的确切路径 | ❔ 未验证 | 来自本仓 `src/sony-stub/**` 的类注释，非固件证据 |
| Sony 是否裁剪过 `android.*` 的某些类 | ❔ 未验证 | 目前只有"常用控件可用"的正面样例，无失败清单 |
| `Button` 可用性 | ✅ **已实测（2026-12-08）** | 见 §八「2026-12-08 补充实测」：渲染、聚焦、方向键导航、确认键点击、`setEnabled` 全部正常。历史假设"PMCA widget 阉割"对 `Button` 已被推翻 |
| `ScrollView` 可用性 | ❔ 未验证 | PMCADemo 未使用；本屏按产品要求整屏不滚动，不需要它，故不列为待验证项 |

### 9.3 如何定论（按成本排序）

1. **App 内一行（推荐，零风险）**：在已能启动的版本里打印 `System.getProperty("java.boot.class.path")` + `Build.VERSION.SDK_INT` + `Build.VERSION.RELEASE`，输出到现有 `log_view`。Dalvik 会返回真实 bootclasspath 字符串。
2. **解固件**：`fwtool.py` 解包 → `0700_part_image` → Android 分区 → `system/framework/` 与 `system/build.prop`（`dalvik.vm.boot-classpath` / `init.rc` 的 `BOOTCLASSPATH`），再对 jar 做 `jar tf` 查类。
3. 两者都未做时，相关文档**只能写 `❔ 未验证`**。

### 9.4 按键与方向键导航（详见独立审计文档）

> 完整证据链已独立成文：[`KEYMAP-NAVIGATION-AUDIT.md`](KEYMAP-NAVIGATION-AUDIT.md)。本节只留结论，避免两处维护同一份证据。

- `📄` **键值通道**：相机键到 View 层时 `keyCode` 可能为 0（`WebView.java:13-24` 有特判），可靠通道是 `scanCode`；本仓已在 Activity 层按 `scanCode` 派发，不看 `keyCode`。
- `📄` **导航归属**：PMCADemo 全仓零 `requestFocus`/`setFocusable`/`nextFocus*`/`setSelection`/`performItemClick`，`MainActivity.java:65-67` 只做 `setAdapter` + `setOnItemClickListener`；`BaseActivity.java:143-173` 默认处理器一律 `return false`，事件交给 view 树。
- `❔` **猜测（不是结论）**："PMCADemo 用 `RelativeLayout` 是为了方便方向键导航"——证据不支持。`list.xml`/`log.xml` 的 `RelativeLayout` 单子 View 且无规则，`image_list_item.xml` 反而用 `LinearLayout`，`activity_wifi.xml` 的规则是定位用途。**不得据此改布局。**
- `❔` **平台侧未核对**：焦点引擎的几何搜索、`AbsListView` 的 DPAD/`DPAD_CENTER` 行为。本机无 framework 源码与 SDK。
- 定论方式：真机跑 PMCADemo `KeyEventActivity`（打印 `keyCode + scanCode`），见审计文档 §6。

---

## 十、文件系统路径：运行期解析，不写死（2026-12-08）

**起因**：`FileSystemDcimProvider()` 默认构造器写死 `/mnt/sdcard/DCIM`。路径属于"设备事实"，字面量一改就要重新发版，且无法覆盖 ILCE-7R/II 或其他卷布局。

**现状**：新增 `pmca/src/main/java/io/github/fotlab/pmca/dcim/StoragePaths.java`，整个 `pmca-iptp` 只剩该文件里的一个 `❔ 未验证` 兜底字面量，其他代码零路径字面量（`grep '"/'` 全库可复核）。

| 解析顺序 | 候选 | 证据 |
|---|---|---|
| 1 | `Environment.getExternalStorageDirectory()` + `/DCIM` | 📄 已读源码 — PMCADemo `Logger.java:3,9` 用它拼 `PMCADEMO/LOG.TXT`，随后 `mkdirs()` + `FileWriter` 实际写入（`:14-15`）。说明该 API 在 PMCA 上可解析、且返回的是可写的外部存储根 |
| 2 | `/mnt/sdcard/DCIM` | ❔ 未验证 — 原来的硬编码值，**仅作最后兜底**，保证换实现不会比原来更差；不作为结论，也不据此删除任何代码 |

- ❔ **未验证**：`Environment` 在 ILCE-7 固件上返回 `/mnt/sdcard` 还是 `/sdcard`；该卷是否就是相机写照片的那一卷。解析只做"根 + `DCIM`"拼接，不依赖具体字面量，但结果会在启动时写进日志：`[DCIM] root=… (source: …)`。**一次真机运行即可把本条从 ❔ 升为 ✅**，届时可据证据删掉兜底分支。
- ❔ **未验证**：`Environment` 若整个类缺失，会以 `NoClassDefFoundError`（`Error` 而非 `Exception`）形式出现。`StoragePaths` 因此 `catch (Throwable)` 降级到兜底，避免在 `onCreate` 里把 App 打死；条目一旦验明可窄化为普通 `try/catch`。
- 附录：PTP 侧的 `"DCIM"`（`PtpObjectCatalog` 根对象 `ObjectFileName`）是**协议标签**，不是文件系统路径，不参与解析。

---

## Change History

- 2026-12-07: 首次创建。基于 43 个 Java 文件全量 import 审计 + struct 调研文档交叉比对。
- 2026-12-07: **真机验证章节新增**。确认 commit `0999a53` 在 ILCE-7 上不再死机重启，闭环 4 条根因假设，确立 PMCA 合规性黄金法则。
- 2026-12-08: 按键扫描码按 `ScalarInput.j` 修正（原为占位值，真机必然失效）；菜单接通 WiFi AP / PTP / mDNS / 清屏 / 退出五个动作；状态机补 `UI_AP_STOP` 与 `DESTROYED → CREATED` 再武装；§2.5 的 STA 结论按 stub 复核细化（DirectManager 无 infra-STA 路径）。
- 2026-12-08: `AndroidSystemStateService.java` 注释改为事实陈述：保留代码实现，删掉"PMCA 阉割了 startForeground"和"matches PMCADemo"两处无依据说法。现状记录为 —— `✅` 本仓在 ILCE-7 上构造 + `resume()`/`suspend()` 均不抛异常且不崩溃（`MainActivity.java:194-243`）；`❔` 返回布尔值的语义、以及是否真的维持显示子系统，仍无证据。PMCADemo 零使用这一事实保留，仅说明"本仓自用"而非"有先例"。
- 2026-12-08: 更正 `AndroidSystemStateService` 的"PMCADemo BaseActivity 实际用"——全量扫描 PMCADemo 零命中，BaseActivity 用的是 framework `DisplayManager` wrapper。stub 注释同步改正，标注该用法无先例。
- 2026-12-08: 新增 [`pmca/agents/struct/PMCADEMO-API-INVENTORY.md`](../struct/PMCADEMO-API-INVENTORY.md)：把 PMCADemo 实际用过的组件逐条落表，区分 OpenMemories wrapper / 直接 stub / 直接 Android / Sony 协议字符串四类，每条附 `文件:行` 证据。本文档 §二/§三/§五 的"PMCADemo 是否用过"一律以该表为准，不再在此处重复判断。
- 2026-12-08: 复核 §五 Open Questions 时又发现三处同类错误并更正：① `java.io.File` 被写作 "Framework + PMCADemo 零使用"，实际 `Logger.java:8-19` 用 `Environment.getExternalStorageDirectory()` + `File` + `FileWriter` + `mkdirs()` 写日志；② `java.net.ServerSocket` 被写作 "PMCADemo 不做网络服务器"，实际 `WifiActivity` 启动 `HttpServer extends NanoHTTPd`（端口 8080），nanohttpd 依赖 `ServerSocket`/`Socket`；③ §2.7 称 "PMCADemo 用硬编码路径"，实际是 `Environment.getExternalStorageDirectory()` 拼相对路径。三条均从"必须替换"降级为"可用，改动属产品选择"。
- 2026-12-08: 证据分级改造。新增 `✅ 已实测 / 📄 已读源码 / ❔ 未验证` 三级标注，全文逐条回填。修正三处把推断写成事实的地方：① §2.3/2.4 与 §八 称 "PMCADemo 零使用 WifiManager" —— 实为 `WifiActivity` 全面在用（`📄`）；② §2.2/§5.3 称 "PMCADemo 用 LinearLayout + custom View，没用标准控件" —— 实为 `list.xml` 有 `<ListView>`、`ListAdapter` 用 `ArrayAdapter` + `LayoutInflater` + `android.R.layout.*`（`📄`）；③ §八 四条根因"闭环" —— 实际四条修复同处一个 commit，**未做单项隔离**，只有 Service 一条有实测支持。新增 §九 记录控件来源与 `framework.jar` 等 `❔ 未验证` 断言。
- 2026-12-08: 新增 §十：`pmca-iptp` 不再写死文件系统路径。`FileSystemDcimProvider()` 改为经 `dcim/StoragePaths` 运行期解析（优先 `Environment.getExternalStorageDirectory()`，`📄` 有 PMCADemo `Logger.java` 先例；`/mnt/sdcard/DCIM` 降级为 `❔ 未验证` 兜底），启动日志记录实际取值与来源分支，供真机一次运行定论。
- 2026-12-08: 新增 §9.4，记录一条**猜测**（`❔` 非结论）："PMCADemo 用 `RelativeLayout` 是为了方便方向键导航"。查证结果偏否定 —— 全仓零 `requestFocus`/`setFocusable`/`nextFocus*`/`setSelection`/`performItemClick`（`📄`），`list.xml`/`log.xml` 的 `RelativeLayout` 单子 View 且无规则（`📄`，用它与 `FrameLayout` 等价），`image_list_item.xml` 反而用 `LinearLayout`（`📄`）。同时把"方向键的 `keyCode` 是否为 `KEYCODE_DPAD_*`"单列为 `❔`，并给出定论方式（真机跑 `KeyEventActivity`）；`pmca` 因在 Activity 层按 `scanCode` 派发，不受该 `❔` 约束。证据链现已独立成文：[`KEYMAP-NAVIGATION-AUDIT.md`](KEYMAP-NAVIGATION-AUDIT.md)，§9.4 只留结论与链接。
- 2026-12-08: **`Button` 真机可用性实测闭环**。新增 §八「2026-12-08 补充实测」小节，记 5 个验证点（渲染 / `requestFocus` + 方向键 / 确认键 → `OnClickListener` / `setEnabled` / 无 `android.widget` crash）。§5.3 把 `Button` 从 `❔ 未验证` 升为 `✅ 已实测`，`ScrollView` 保留 `❔` 并注明本屏不需要；§8「修复前 vs 修复后」的"按键交互"行与"真机验证清单"同步改写。同时记下同轮暴露的**非控件问题**：点击链路成立但 AP 热点没起、操作区没切换 —— 归因不在控件层，排到 WiFi 调用链。
- 2026-12-08: `DirectConfiguration` stub 与上游对齐：`.j` 声明 `.implements android/os/Parcelable` + `CREATOR` + `describeContents/writeToParcel/toString` + 8 个 getter + 4 个内嵌常量类，原 stub 只保留了 3 个 getter 且未实现 `Parcelable`（即 `getParcelableExtra` 强转的目标类型与上游声明面不一致）。已按 `.j` 补全；parcel 字段布局上游无方法体，`writeToParcel` 保持 no-op 并标 `❔ 未验证`。§四表格行与 §5.4 同步改写。
