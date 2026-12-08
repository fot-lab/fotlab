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
  │ 日志尾部（最多 12 行）                        │  log_view，weight 1
  ├───────────────────────────────────────────────┤
  │ [ AP ]  [ STA ]                               │  op_standby（weight 1，与日志等高）
  │ SSID: …  PASS: …  PTP: 192.168.122.1:15740    │  op_hotap（同区域，互斥显示）
  └───────────────────────────────────────────────┘
  ```

  `log_view` 与 `op_area` 各 `layout_weight=1`，两者平分剩余高度；根布局 `match_parent` 且**不含 `ScrollView`**——嵌入式 LCD 上基本不可能滚动，所有内容必须在屏内一次显示完。
- **两态**（`ui/UiMode`，由 `BridgeState.WifiPhase` 派生，不重复存储）：
  - `STANDBY`：WiFi 未启动。操作区显示 AP/STA 两个按钮；提示 "Press MENU to exit."；MENU = 退出 App。
  - `HOTAP`：Sony Direct GO 已就绪。操作区改为展示 SSID / PASS / PTP 端点；提示 "Press MENU to stop."；MENU = 关闭 Direct 组、回到 STANDBY（不退出 App）。
- **`Button` 已获用户破例（2026-12-08）**：本屏允许使用 `android.widget.Button`，且只允许 `op_standby` 里的两个按钮。此前"禁止 Button、用 `> ` 光标行"的限制作废。其他组件若需破例（例如将来想用 `ListView`），**必须先问用户**，不得自行引用未在 `review/PMCA-API-COMPLIANCE.md` 中证明可用的类。
- 组件证据：`LinearLayout` 📄（PMCADemo `image_list_item.xml`）、`TextView` 📄、`RelativeLayout` 📄、`ListView` 📄；`Button`/`ScrollView` 为 ❔ 未验证 —— `Button` 经用户批准使用，`ScrollView` **不使用**（也就不需要验证）。
- **日志容量两层**：`ServerLog.DEFAULT_CAPACITY = 300` 是 ring 上限；`MainActivity.LOG_VIEW_MAX_LINES = 12` 是屏上可见行上限（一行日志 ≈ 12dip 高，半屏可容纳），初次回填与逐条追加都走 `StateText.truncateTail(..., LOG_VIEW_MAX_LINES)`。
- **焦点**：只有 `btn_ap` / `btn_sta` 可聚焦。方向键 LEFT/UP → AP，RIGHT/DOWN → STA，HOTAP 态下除 MENU 外全部无效。屏幕上没有第三个可聚焦控件，相机 D-pad 不会跑偏。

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
│ Press MENU to stop. ● WiFi: AP(DIRECT-xxxx)  │
├──────────────────────────────────────────────┤
│ 12:31:05 INFO WiFi WiFi Monitor acquired      │  log_view
│ 12:31:08 INFO WiFi AP mode ready SSID=…       │
├──────────────────────────────────────────────┤
│ SSID: DIRECT-xxxx:FotLab-PMCA                 │  op_hotap
│ PASS: xxxxxxxxxxxx                            │
│ PTP: 192.168.122.1:15740                      │
└──────────────────────────────────────────────┘
```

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
