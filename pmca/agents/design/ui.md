# UI 模块设计

> 参考: `external/PMCADemo/app/src/main/res/layout/` (简单 TextView + LogView)

---

## 0. 实现现状（权威，优先于下文所有示意）

**本文第 4–12 节的 Compose / 多屏幕 / 通知栏内容是早期设想，未实现，也不得照抄**：

- PMCA 运行时**没有 Compose**（无 JUnit/Robolectric/Compose 运行时，AGP 2.2.3 也不支持）。实际代码是 **Java 6 + Activity + XML 布局**。
- 实装 UI（`pmca/src/main/res/layout/activity_home.xml` + `iptp/MainActivity.java`）只有三个 `TextView`：
  `status_line`（WiFi/IP/PTP/mDNS 一行）、`menu_view`（5 行菜单）、`log_view`（日志尾）。
- 没有独立的多屏幕、没有 `WifiSetupScreen`、没有 Notification。所有操作都在这一屏的菜单里完成。
- **禁止 `Button`**：菜单是把 5 行文本塞进一个 `TextView`，`> ` 前缀标出光标行。等价于 PMCADemo 的 `ListView + onItemClick`，但不引入 `AdapterView / ArrayAdapter / LayoutInflater / android.R.layout`（这些类在 PMCA 上是否可用未经验证）。
- **日志容量两层统一为 300**：`ServerLog.DEFAULT_CAPACITY = 300` 是 ring 上限，`MainActivity.LOG_VIEW_MAX_LINES = ServerLog.DEFAULT_CAPACITY` 是 `log_view` 可见行上限；初次回填与逐条追加都走 `StateText.truncateTail(..., LOG_VIEW_MAX_LINES)`。改一处即改两层，见 `pmca/agents/design/ui.md` 与 `server/ServerLog.java` 注释。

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
│ WiFi: AP(DIRECT-xxxx) | IP: 192.168.122.1    │  status_line
│   | PTP: LISTEN | mDNS: ON                    │
├──────────────────────────────────────────────┤
│ > WiFi AP       ON (GO)                       │  menu_view
│   PTP server    LISTEN :15740                 │  （> = 当前行）
│   mDNS beacon   ON                            │
│   Clear log                                   │
│   Exit                                        │
├──────────────────────────────────────────────┤
│ 12:31:07 INFO WiFi DirectManager state → ENA… │  log_view
│ 12:31:08 INFO WiFi Group created SSID=…       │  （尾部对齐）
└──────────────────────────────────────────────┘
```

按键语义（列 = 菜单行，值 = 激活后的真实动作）：

| 行 | 激活后 |
|----|--------|
| WiFi AP | OFF→`UI_AP_REQUEST`（enable → startGo）；ON→`UI_AP_STOP`（只关 GO，不退出 App） |
| PTP server | 停止/启动 15740 监听（`PtpIpServer.acquire/release`） |
| mDNS beacon | 有 IP 才可开；无 IP 时行内提示 `needs AP` |
| Clear log | 清空 `log_view`（ring buffer 保留） |
| Exit | `SERVICE_STOP` → 全量释放 → `finish()` |

导航：D-pad UP/DOWN 循环移动 `>`；ENTER/PLAY 激活；MENU/SK1 退出；FN/C1/MOVIE 为前三行的快捷方式。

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
