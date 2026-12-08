# UI 模块设计

> 参考: `external/PMCADemo/app/src/main/res/layout/` (简单 TextView + LogView)

---

## 0. 实现现状（权威，优先于下文所有示意）

**本文第 4–12 节的 Compose / 多屏幕 / 通知栏内容是早期设想，未实现，也不得照抄**：

- PMCA 运行时**没有 Compose**（无 JUnit/Robolectric/Compose 运行时，AGP 2.2.3 也不支持）。实际代码是 **Java 6 + Activity + XML 布局**。
- 实装 UI（`pmca/src/main/res/layout/activity_home.xml` + `iptp/MainActivity.java`）是**三分带、不滚动**的单屏：

  ```
  ┌───────────────────────────────────────────────┐
  │ Press MENU to exit.  ● WiFi: OFF | IP: -- ... │  status_hint + status_info
  ├───────────────────────────────────────────────┤
  │ 日志尾部（按实际像素高度算行数，底边对齐）    │  log_view，weight 1
  ├───────────────────────────────────────────────┤
  │ [ AP ]  [ STA ]                               │  op_standby（weight 1，与日志等高）
  │ SSID: …  PASS: …  PTP: <ip>:15740             │  op_hotap（同区域，互斥显示）
  └───────────────────────────────────────────────┘
  ```

  `log_view` 与 `op_area` 各 `layout_weight=1`，两者平分剩余高度；根布局 `match_parent` 且**不含 `ScrollView`**——嵌入式 LCD 上基本不可能滚动，所有内容必须在屏内一次显示完。
- **两态**（`ui/UiMode`，由 `BridgeState.WifiPhase` 派生，不重复存储）：
  - `STANDBY`：WiFi 未启动。操作区显示 AP/STA 两个按钮；提示 "Press MENU to exit."；MENU = 退出 App。
  - `HOTAP`：Sony Direct GO 已就绪。操作区改为展示 SSID / PASS / PTP 端点；提示 "Press MENU to stop."；MENU = 关闭 Direct 组、回到 STANDBY（不退出 App）。
- **`Button` 已获用户破例（2026-12-08）**：本屏允许使用 `android.widget.Button`，且只允许 `op_standby` 里的两个按钮。此前"禁止 Button、用 `> ` 光标行"的限制作废。其他组件若需破例（例如将来想用 `ListView`），**必须先问用户**，不得自行引用未在 `review/PMCA-API-COMPLIANCE.md` 中证明可用的类。
- 组件证据：`LinearLayout` 📄（PMCADemo `image_list_item.xml`）、`TextView` 📄、`RelativeLayout` 📄、`ListView` 📄；**`Button` ✅ 真机实测可用**（2026-12-08：渲染 / `requestFocus` + 方向键 / 确认键点击 / `setEnabled` 全部正常，见 `review/PMCA-API-COMPLIANCE.md` §八）；`ScrollView` 仍 ❔ 但**不使用**（也就不需要验证）。
- **日志容量分两层，且必须是两层**：
  1. `ServerLog.DEFAULT_CAPACITY = 300` 是 RAM ring 上限；`MainActivity.LOG_BUFFER_MAX_LINES = 300` 是 UI 侧字节缓冲上限，两者都只管"存多少"。
  2. **屏上显示多少不由常量决定**：`MainActivity.logLineCapacity` 在布局完成后按 `log_view` 的实际像素高度 `contentHeight / getLineHeight()` 算出**整数**行数（weight 分到的高度不是行高的整数倍，写死 12 必然溢出一截）。`onWindowFocusChanged` 与每次渲染前都会重算。
  3. 只按 `\n` 数行还不够：超宽的一行会**折行**成两行视觉行，仍会顶出面板。`renderLogTail()` 因此用 `StaticLayout` 量出真实视觉行数，超了就从头丢整行，直到 ≤ 容量；`log_view` 的 `gravity="bottom"` 让结果贴底，最新一行永远完整。
  4. 追加日志走 `scheduleLogRender()`（合并突发、`post` 到布局之后执行），不做逐条同步重绘。
- **焦点**：只有 `btn_ap` / `btn_sta` 可聚焦。方向键 LEFT/UP → AP，RIGHT/DOWN → STA，HOTAP 态下除 MENU 外全部无效。屏幕上没有第三个可聚焦控件，相机 D-pad 不会跑偏。

---

## 0.1 AP 启动的调用顺序（真机踩坑记录）

**症状**（2026-12-08 真机）：STANDBY 下选中 AP、按确认，日志出现 `AP mode requested`，但 SSID 不出现、热点没起、操作区不切换。按钮与按键链路本身正常（`Button` 已实测可用），问题在 WiFi 调用。

**根因**：`DirectManager.setDirectEnabled(true)` 自己**不会**把 WiFi 无线电打开。无线电关着时 `DIRECT_STATE_CHANGED` 广播永远不会来，状态机就停在 `ENABLE_PENDING`，UI 一直显示 STARTING 且按钮被禁用——正是看到的现象。

**正确顺序**（与 `external/PMCADemo/.../WifiDirectActivity.java:94-95` 一致；关闭时严格反序）：

```
开启： WifiManager.setWifiEnabled(true)
       → DirectManager.setDirectEnabled(true)
       → [DIRECT_STATE_CHANGED = ENABLED 广播] → startGo(lastConfig.getNetworkId())
       → [GROUP_CREATE_SUCCESS 广播] → SSID / PSK / GO IP(192.168.122.1) → AP_READY

关闭： DirectManager.removeGroup()
       → DirectManager.setDirectEnabled(false)
       → WifiManager.setWifiEnabled(false)
```

**广播兜底**：广播可能丢或晚到，`WifiModeController` 用 `enableWatchdog` 每 500ms 轮询 `isDirectEnabled()`，总预算 15s；先到者（广播或轮询成功）推进状态机，超预算才发 `WIFI_GROUP_FAIL`。轮询成功/失败都通过 `postEvent` 异步派发，避免在 effect 执行栈里重入 `StateStore.dispatch`。

**日志可见性**：上述每一步都写进 `log_view`（`WifiManager.setWifiEnabled → true/false`、`setDirectEnabled → …`、`getConfigurations` 为空、`startGo → …`），真机一次运行即可定位断点，不必再猜。

### 0.1.1 展示区的 SSID / PASS 从哪来

PMCADemo 的做法（`WifiDirectActivity.java:150-155`）是**只从 `GROUP_CREATE_SUCCESS` 广播里取**：

```
groupCreated(DirectConfiguration cfg) → cfg.getSsid() / cfg.getPreSharedKey()
```

本仓对齐这一点，并且是唯一真相来源：`WifiStateMonitor.groupSuccessReceiver` 把 `cfg.getSsid()` / `cfg.getPreSharedKey()` 交给 `WifiModeController`，后者存入 `lastSsid` / `lastPsk` **同时**放进 `WIFI_GROUP_OK` 事件（`BridgeState.ssid`）。`render()` 的 hotap 分支按 `BridgeState.ssid → lastSsid → readSsid()`（`getConfigurations()` 最后一条）三级兜底，PSK 同理（`lastPsk → readPsk()`）。三级兜底只用于广播缺字段的坏情况；正常路径与 PMCADemo 同源。

> 注意 `getConfigurations()` 返回的是**下一次**要用的配置，理论上可能与广播里那一条不同，因此它只作兜底，不作首选。

### 0.1.2 无线电的完整生命周期（不许"开了不关"）

`WifiModeController.radioTouched` 记录"这套无线电是不是我们自己开的"：只有它为 true 才允许关，关完立即清零。据此得到下表，与 PMCADemo 的 `onResume` / `onPause` 对称：

| 场景 | 路径 | 结果 |
|---|---|---|
| STANDBY + MENU（退出 App） | `requestExit → SERVICE_STOP → WIFI_DISABLE_AP` | 无线电没开过 → `enableAp(false)` 直接跳过（不会误关相机自己的 WiFi） |
| HOTAP + MENU（退出 AP 模式） | `stopAp → UI_AP_STOP → WIFI_DISABLE_AP` | `removeGroup → setDirectEnabled(false) → setWifiEnabled(false)`，回到 STANDBY |
| ENABLE_PENDING / GROUP_PENDING + MENU | `EXIT_APP → SERVICE_STOP`（同上） | 半启动状态下也照样关，不留半开 |
| FAILED（radio 已开但组没起来） | `stopAp` 现在也接受 FAILED；`stopAll` 同 | 关无线电后回 OFF，可重新按 AP 重试 |
| 任何时刻 Activity 走 `onPause` | 状态机 `stopAp()` + `shutdownRadio()` 硬件兜底 | PMCADemo 同样在 `onPause` 关；即使状态机没跑起来，硬件也会被关 |
| `onDestroy`（系统强杀路径） | `shutdownRadio()`（不再经 effect executor） | 幂等，重复调用无副作用 |

**为什么不是"凡是退出就无条件关"**：相机自身的 WiFi 可能是用户在相机菜单里开的，本 App 没碰过就不该关。`radioTouched` 是这条边界的唯一开关，避免"打开 App 再退出，把相机的 WiFi 一起关了"。

### 0.1.3 探针表：哪些步骤可探查，哪些不可探查

原则：**能被框架观测到的步骤才放探针**，观测不到的步骤不伪造日志。PMCADemo 只注册了 `WIFI_STATE_CHANGED` + 4 个 Direct 广播（`WifiDirectActivity.java:88-93`），这就是硬件的可观测上限。下表的"日志行"只写消息体，行首 `[L]` 与 `HH:MM:SS` 见 [`logging.md`](logging.md) §5.3（如 `[I] 14:32:07 radio state → ENABLED`）。

可探查 —— 每一步都有日志：

| 步骤 | 观测源 | 日志行 |
|---|---|---|
| 用户按 AP | `OnClickListener` | `AP mode requested (button)` / `AP mode requested (confirm key)` |
| 请求开无线电 | `setWifiEnabled` 返回值 | `WifiManager.setWifiEnabled(true) → true` —— **只代表请求被接受** |
| 无线电真的开了 | `WIFI_STATE_CHANGED` 广播 | `radio state → ENABLING` → `radio state → ENABLED` |
| 请求 Direct | `setDirectEnabled` 返回值 | `DirectManager.setDirectEnabled(true) → true` |
| Direct 真的开了 | `DIRECT_STATE_CHANGED` 广播 | `DirectManager state → ENABLING` → `… ENABLED` |
| 启动热点 | `startGo` 返回值 | `DirectManager.startGo(networkId=N) → true` + `GO starting — waiting for GROUP_CREATE_SUCCESS` |
| 热点成功 | `GROUP_CREATE_SUCCESS` 广播 | `Group created SSID=… PSK=… IP=…` + `AP mode ready SSID=… IP=…` |
| 热点失败 | `GROUP_CREATE_FAILURE` 广播 | `Group create FAILED` / `AP mode FAILED — Group create failed` |
| 客户端接入/离开 | `STA_CONNECTED` / `STA_DISCONNECTED` | `Station connected: <mac>` / `Client joined AP: …` |
| 广播丢了 | 轮询 `isDirectEnabled()` | `DirectManager up after 1500ms (no broadcast seen) — continuing` |
| 关无线电 | 返回值 + 广播 | `setDirectEnabled(false) → true`、`WifiManager.setWifiEnabled(false) → true`、`radio state → DISABLING / DISABLED` |

不可探查 —— 因此**没有**探针，也不写"XX% 进度"：

| 步骤 | 为什么 |
|---|---|
| `setWifiEnabled` 内部（驱动加载、`wpa_supplicant` 启动） | 框架只发 ENABLING / ENABLED 两个状态，没有任何中间回调；没有任何 API 能问到"进度" |
| `startGo` 之后到 `GROUP_CREATE_SUCCESS` 之间的组网（GO negotiation、beacon 建立） | DirectManager 只发成功/失败，无中间广播。所以只写一行 `GO starting — waiting for …`，不伪造阶段 |
| 射频/信道实际生效值 | 本仓无 stub、PMCADemo 也无调用 |

"启动中"这件事本身由**状态机**表达（`BridgeState.WifiPhase.ENABLE_PENDING / GROUP_PENDING` → 状态栏 `WiFi: AP…`），不靠日志刷进度。

---

## 1. 设计原则

PMCA 设备 (Sony ILCE-7 系列) 的 UI 特点:
- **没有触摸** — 只能用方向键/确认/菜单按键导航
- **屏幕小** — ILCE-7 系列 LCD 约 3"
- **无虚拟导航键** — 需要完全用物理按键
- **色彩深度可能受限** — BaseActivity 有 `setColorDepth(true)`

UI 设计必须:
1. **Compose 实现** — 项目主 app 用了 Compose，保持一致
2. **按键友好** — 每个屏幕必须有键盘导航逻辑
3. **大字体 / 高对比度** — 在小屏幕相机上可读性优先
4. **快速响应** — 物理按键导航应该感觉跟手，无延迟

---

## 2. 屏幕清单

| 屏幕 | 作用 | 必备按键 |
|------|------|---------|
| **HomeScreen** | 主状态页 — 显示 WiFi 模式、SSID、IP、连接状态、操作入口 | Enter (进入), Menu (菜单) |
| **WifiSetupScreen** | WiFi 模式选择 + SSID/密码输入 + 启动 | Up/Down (选模式), Enter (确认) |
| **MdnsStatusScreen** | mDNS 广播状态 + 已连接 PTP 客户端列表 | Up/Down (滚动), Enter, Back |
| **PtpLogScreen** | PTP server 运行日志 (调试用) | Up/Down (滚动), Back |

屏幕之间用简单的栈式导航 (不需要 NavHost，自己维护 stack)。

---

## 3. HomeScreen — 主屏幕布局（已实现）

```
┌──────────────────────────────────────────────┐
│ Press MENU to exit. ● WiFi: AP(DIRECT-xxxx)  │  status_hint / status_info
│                       | IP: 192.168.122.1 …   │
├──────────────────────────────────────────────┤
│ 12:31:07 INFO WiFi DirectManager state → ENA… │  log_view（尾部对齐，12 行）
│ 12:31:08 INFO WiFi AP mode ready SSID=…       │
├──────────────────────────────────────────────┤
│ ┌───────────────┐ ┌───────────────┐           │  op_standby（STANDBY）
│ │      AP       │ │      STA      │           │
│ └───────────────┘ └───────────────┘           │
└──────────────────────────────────────────────┘
```

HOTAP 态同一片区域换成展示：

```
┌──────────────────────────────────────────────┐
│ Press MENU to stop. ● WiFi: DIRECT-xxxx      │
│            | IP: 192.168.122.1 | PTP: 15740  │
├──────────────────────────────────────────────┤
│ 12:31:05 INFO WiFi WiFi Monitor acquired      │  log_view
│ 12:31:08 INFO WiFi AP mode ready SSID=…       │
├──────────────────────────────────────────────┤
│ SSID: DIRECT-xxxx:FotLab-PMCA                 │  op_hotap
│ PASS: xxxxxxxxxxxx                            │
│ PTP: 192.168.122.1:15740                      │
└──────────────────────────────────────────────┘
```

状态栏三段（`StateText.statusSummary(s, ptpPort)`）的取值规则：

| 段 | 规则 | 例 |
|----|------|----|
| `WiFi:` | AP 侧（`AP_READY` / `GROUP_PENDING`）且已知 SSID 时**直接显示网络名**，不写 `AP`、不加括号；其余相位回落 `OFF` / `AP…` / `STA` / `FAILED` | `WiFi: DIRECT-xxxx:FotLab-PMCA` |
| `IP:` | 端点 IP，未知时 `--` | `IP: 192.168.122.1` |
| `PTP:` | `LISTENING` 时显示**实际绑定的端口号**（`PtpIpServer.listenPort()`，取 `ServerSocket.getLocalPort()`），不再写 `LISTEN`；其余相位 `START` / `STOP` / `OFF` | `PTP: 15740` |

`op_hotap` 的端点行同样把端口作为参数传入（`ap_endpoint_fmt` = `PTP: %1$s:%2$d`），
避免字符串里再抄一份 15740，屏幕上出现的端口永远是 socket 真正绑定的那个。

按键语义（唯一可聚焦控件 = 两个按钮）：

| 状态 | 按键 | 动作 |
|------|------|------|
| STANDBY | MENU / SK1 | `EXIT_APP` → `SERVICE_STOP` + `finish()` |
| STANDBY | LEFT / UP | 焦点 → AP |
| STANDBY | RIGHT / DOWN | 焦点 → STA |
| STANDBY | ENTER / PLAY | 焦点在 AP → `START_AP`（`UI_AP_REQUEST`）；焦点在 STA → 无动作 |
| HOTAP | MENU / SK1 | `STOP_AP` → `UI_AP_STOP`，回 STANDBY，App 不退出 |
| HOTAP | 其余 | 无动作（展示区无焦点） |

- **STA 未接通**：Sony PMCA 的 WiFi 栈只有 `DirectManager`（Group Owner），没有 infrastructure-STA 通路，所以 STA 按钮只写一条 warn 日志。
- **DELETE 不再退出**：PMCADemo 用 DELETE 当 back 是它自己的手动实现，不是平台行为；本项目统一只认 MENU，`SonyIlce7KeymapTable` 里 DELETE 映射为 `UNKNOWN`。
- **按键三层链路**：`scanCode → KeymapAction（per-model 表）→ VirtualKey → UiAction`。换物理键只改 keymap 表；改某态下 MENU 的语义只改 `ui/UiKeyRouter`。详见 [`keymap.md`](keymap.md)。
- **按键拦截位置**：`MainActivity.dispatchKeyEvent()` 在 view 树之前拦截，避免获得焦点的 `Button` 把 ENTER 吃掉造成"按钮点击 + UiAction 执行"双触发；mapped 键的 `ACTION_UP` 与 auto-repeat 一并吞掉。

---

## 4. 状态指示灯 (状态 dot)

```kotlin
@Composable
fun StatusDot(
    state: ConnectionState,
    modifier: Modifier = Modifier,
) {
    val color = when (state) {
        ConnectionState.Running -> Color.Green
        ConnectionState.Idle   -> Color.Gray
        ConnectionState.Error  -> Color.Red
        ConnectionState.Starting -> Color.Yellow // 闪烁
    }
    Box(
        modifier = modifier
            .size(8.dp)
            .clip(CircleShape)
            .background(color)
    )
}
```

---

## 5. WifiSetupScreen — WiFi 模式选择

```
┌──────────────────────────────────┐
│  Wi-Fi Setup                      │
│  ───────────────────────────────  │
│                                    │
│  ○ AP Mode (Hotspot)              │ ← 焦点在第一项
│  ○ STA Mode (Join existing)       │
│                                    │
│  ───────────────────────────────  │
│                                    │
│  AP Settings:                      │
│    SSID:  [FotLab-PMCA        ]   │ ← 可编辑
│    Pass:  [fotlab1234         ]   │ ← 可编辑
│                                    │
│  ───────────────────────────────  │
│                                    │
│  ▸ [Start Wi-Fi]  [Back]          │
└──────────────────────────────────┘
```

**注意**: 文本框编辑需要一个特殊的"相机输入法" — 参考 PMCADemo 的 WebView 如何处理。简化方案:
- SSID / 密码先用硬编码默认值，暂不支持在线编辑
- 后续可以加一个简易字符选择器 (方向键选字母，Enter 确认)

---

## 6. MdnsStatusScreen — mDNS + 客户端列表

```
┌──────────────────────────────────┐
│  PTP Clients                      │
│  ───────────────────────────────  │
│                                    │
│  mDNS Status: ANNOUNCING          │
│  Service: _ptp._tcp.local.        │
│  Port: 15740                       │
│                                    │
│  ───────────────────────────────  │
│                                    │
│  Connected Clients (0):           │
│    (none connected yet)           │
│                                    │
│  ───────────────────────────────  │
│  ▸ [Back]                         │
└──────────────────────────────────┘
```

当有客户端连接时，动态列出每个 IP + sessionId。

---

## 7. 键盘导航实现

```kotlin
@Composable
fun CameraScreen(
    onBack: () -> Unit,
    content: @Composable (nav: CameraNavController) -> Unit,
) {
    val navController = rememberCameraNavController()
    val focusRequesters = remember { mutableStateMapOf<String, FocusRequester>() }
    
    CameraKeypadHandler { action ->
        when (action) {
            KeymapAction.NavUp    -> navController.focusUp()
            KeymapAction.NavDown  -> navController.focusDown()
            KeymapAction.NavLeft  -> navController.focusLeft()
            KeymapAction.NavRight -> navController.focusRight()
            KeymapAction.Select   -> navController.activateCurrent()
            KeymapAction.Back     -> onBack()
            KeymapAction.Menu     -> onBack() // 暂时等同于 Back
            else -> { }
        }
    }
    
    content(navController)
}

class CameraNavController {
    fun focusUp() { ... }
    fun focusDown() { ... }
    fun focusLeft() { ... }
    fun focusRight() { ... }
    fun activateCurrent() { ... } // 触发当前焦点项的 onClick
}
```

核心思路:
- 每个可聚焦组件用 `Modifier.onFocusChanged()` + `FocusRequester`
- CameraNavController 维护所有可聚焦组件的位置关系
- 方向键移动 → 找到相邻的下一个 focus requester → requestFocus()
- Enter → 触发当前焦点组件的 clickable

---

## 8. 相机文字输入

当需要输入 SSID / 密码等文本时，PMCA 设备没有触摸键盘。

**简化方案 (推荐, MVP 阶段)**:
- 所有可编辑值 (SSID, 密码) 用代码中硬编码的默认值
- 不做在线编辑，用户在源码里改
- UI 上只显示当前值

**进阶方案**: 字符选择器

```
┌──────────────────────────────────┐
│  SSID Input                       │
│  ───────────────────────────────  │
│                                    │
│  Current: FotLab-PMCA            │ ← 当前值
│                                    │
│  [A] [B] [C] [D] [E] [F] [G]     │
│  [H] [I] [J] [K] [L] [M] [N]     │
│  [O] [P] [Q] [R] [S] [T] [U]     │
│  [V] [W] [X] [Y] [Z] [0] [1]     │
│  [2] [3] [4] [5] [6] [7] [8]     │
│  [9] [ ] [-] [_] [.] [✔] [✕]    │
│                                    │
│  ▸ [Done]                         │
└──────────────────────────────────┘
```

方向键移动光标选择字符，Enter 确认添加。
右下角有 Done (✔) 和 Cancel (✕)。

**MVP 阶段不实现这个**，先硬编码默认值。

---

## 9. Foreground Service 通知

PTP Server 作为 Foreground Service 运行，需要一个常驻通知显示状态:

```kotlin
fun createNotification(context: Context): Notification {
    val builder = NotificationCompat.Builder(context, "pmca_ptp")
        .setContentTitle("FotLab PMCA")
        .setContentText("PTP Server running on ${ipAddress}:15740")
        .setSmallIcon(R.drawable.ic_camera)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setOngoing(true)
    return builder.build()
}
```

---

## 10. MainActivity 结构

```kotlin
class MainActivity : ComponentActivity() {
    
    private lateinit var cameraKeyDispatcher: CameraKeyDispatcher
    
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        
        cameraKeyDispatcher = CameraKeyDispatcher(KeymapTable.DEFAULT)
        
        setContent {
            CameraTheme {
                CameraScreenNavHost()
            }
        }
    }
    
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        return cameraKeyDispatcher.onKeyDown(event) || super.onKeyDown(keyCode, event)
    }
    
    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        return cameraKeyDispatcher.onKeyUp(event) || super.onKeyUp(keyCode, event)
    }
}
```

---

## 11. 文件组织

```
ui/
├── MainActivity.kt                 ← Entry point + 按键分发
├── CameraTheme.kt                  ← Compose theme (深色, 高对比度)
├── CameraScreen.kt                 ← 屏幕框架 + 键盘导航容器
├── HomeScreen.kt                   ← 主页 (WiFi 状态 + 操作入口)
├── WifiSetupScreen.kt              ← WiFi 模式选择页
├── MdnsStatusScreen.kt             ← mDNS + 客户端列表
├── PtpLogScreen.kt                 ← 日志查看
├── CameraNavController.kt          ← 键盘导航控制
├── CameraKeypadHandler.kt          ← Keymap 事件 → 导航动作
└── components/
    ├── StatusDot.kt                ← 状态指示灯
    ├── FocusableButton.kt          ← 按键可聚焦按钮
    └── LogView.kt                  ← 日志滚动视图
```

---

## 12. 与 PtpServerService 的连接

UI 通过 `ServiceConnection` 绑定 `PtpServerService` 获取状态:

```kotlin
@Composable
fun HomeScreen() {
    val serviceState by serviceObserver.ptpState.collectAsState()
    val wifiInfo by serviceObserver.wifiInfo.collectAsState()
    val connectedClients by serviceObserver.connectedClients.collectAsState()
    
    // 渲染状态
    StatusDot(state = wifiInfo.state.toConnectionState())
    Text(text = "IP: ${wifiInfo.ipAddress ?: "..."}")
    Text(text = "Connected: $connectedClients client(s)")
}
```

---

## 13. 变更记录

| 日期 | 变更 |
|------|------|
| 2026-12-07 | 初版，覆盖 4 个核心屏幕 + Compose 键盘导航 + 硬编码输入策略 |
| 2026-12-08 | 新增 §0「实现现状（权威）」并重写 §3：实装为 Java + 3 个 TextView（status/menu/log），菜单 5 行由 D-pad 移动 `>`、ENTER 点按，**不用 Button / ListView**；Compose 与多屏幕、通知栏章节标注为未实现设想 |
| 2026-12-08 | UI 规范化：改为**状态栏（"Press MENU to exit./stop." + 状态信息）+ 日志区 + 等高操作区**的三分带不滚动布局；引入 STANDBY / HOTAP 两态与 `ui/UiMode`、`ui/UiAction`、`ui/UiKeyRouter`、`keymap/VirtualKey` 三层按键链路；MENU 成为唯一退出/停止键（DELETE 退出作废）；**用户破例允许 `Button`**，仅限 standby 的 AP/STA 两个按钮；`LOG_VIEW_MAX_LINES` 由 300 降为 12 |
| 2026-12-08 | 真机复测后修两处：① **AP 起不来**——补 `WifiManager.setWifiEnabled(true)` 先于 `DirectManager.setDirectEnabled(true)`，加 500ms×30 的 `isDirectEnabled()` 轮询兜底，每步写日志，见 §0.1；② **日志区排版**——删除固定 12 行，改为按像素高度算整数行数 + `StaticLayout` 量视觉行（含折行）+ `gravity=bottom` 贴底，`LOG_VIEW_MAX_LINES` 作废、改 `LOG_BUFFER_MAX_LINES = 300` 只作存储上限。`Button` 升级为 ✅ 真机实测可用。 |
| 2026-12-08 | 补 §0.1.1（展示区 SSID/PASS 与 PMCADemo 同源：只取 `GROUP_CREATE_SUCCESS` 广播的 `DirectConfiguration`，`getConfigurations()` 仅作兜底）与 §0.1.2（无线电完整生命周期表）：新增 `WifiModeController.radioTouched`，`enableAp(false)` 在没开过无线电时跳过 teardown；`stopAp` 接受 FAILED；`onPause` 走 `stopAp()` + `shutdownRadio()` 双保险，`onDestroy` 再兜一次，确保"开了就一定关"。 |
