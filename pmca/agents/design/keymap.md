# 按键映射模块设计

> 参考: `external/PMCADemo/app/src/main/java/com/github/ma1co/pmcademo/app/BaseActivity.java` (Sony ScalarInput 扫描码映射)

---

## 0. 实现现状（权威，优先于下文所有示意）

下方 §3–§10 的 Kotlin 片段是早期设计稿（含已废弃的 `Back`、`TOGGLE_*` 动作）；**真实实现是 Java，位于 `pmca/src/main/java/io/github/fotlab/pmca/keymap/`**，且从 2026-12-08 起改为**三层链路**：

```
scanCode ──KeymapTable.resolve──▶ KeymapAction ──VirtualKey.from──▶ VirtualKey
         ──UiKeyRouter.resolve(mode, focus)──▶ UiAction ──▶ MainActivity 执行
```

- `KeymapAction`（现有取值）：`NAV_UP / NAV_DOWN / NAV_LEFT / NAV_RIGHT / SELECT / MENU / UNKNOWN`。**`Back`、`TOGGLE_WIFI_MODE`、`TOGGLE_PTP_SERVER`、`SHOW_LOG`、`PLAY_PAUSE` 已全部删除**。
- `VirtualKey`（`keymap/VirtualKey.java`）：`FOCUS_UP / FOCUS_DOWN / FOCUS_LEFT / FOCUS_RIGHT / CONFIRM / MENU`。
- `SonyIlce7KeymapTable` 现表：

  | 扫描码 | KeymapAction |
  |--------|--------------|
  | UP / DOWN / LEFT / RIGHT（103/108/105/106） | `NAV_*` |
  | ENTER / PLAY（232/207） | `SELECT` |
  | **MENU / SK1（514/229）** | **`MENU`** |
  | DELETE / SK2 / FN / C1 / STASTOP / 快门 / AEL / 拨盘 / 模式拨盘 | `UNKNOWN`（不映射，交回平台） |

- **MENU 是唯一退出键**。PMCADemo 用 DELETE 当 back 是它自己的手动实现、不是平台行为，本项目**不抄**；DELETE/SK2 现在完全不参与退出。
- 语义由 `ui/UiKeyRouter` 按 `UiMode` 决定：`STANDBY + MENU → EXIT_APP`，`HOTAP + MENU → STOP_AP`。换物理键只改 keymap 表；改某态语义只改 router；两者互不影响——这就是"先把 MENU 映射成虚拟键、再关联到不同状态动作"的落点。
- 拦截点：`MainActivity.dispatchKeyEvent()`，早于 view 树，并对 mapped 键的 `ACTION_UP` 与 auto-repeat 一并吞掉（`CameraKeyDispatcher.isMapped()`）。

---

## 1. 目标

将相机物理按键的 **扫描码 (scancode)** → **高层语义动作** 的映射解耦:

```
┌───────────────────────┐     ┌──────────────────────┐     ┌──────────────────┐
│ Android KeyEvent       │────▶│ CameraKeyDispatcher  │────▶│ Keymap 语义事件   │
│ (scancode 原始值)      │     │ (scancode → 动作)    │     │ (NAV_UP, etc.)   │
└───────────────────────┘     └──────────────────────┘     └────────┬─────────┘
                                                                      │
                                                                      ▼
                                                            ┌──────────────────┐
                                                            │ UI / Business    │
                                                            │ (只关心语义事件)  │
                                                            └──────────────────┘
```

**关键**: UI 层只与 `Keymap` 事件打交道，不知道也不关心底层扫描码是什么。
不同相机型号 (ILCE-7, ILCE-7M2, ILCE-7M4...) 只需换一份 `KeymapTable`。

---

## 2. Sony ScalarInput 扫描码定义

**唯一依据**：`external/OpenMemories-Framework/stubs/src/main/jasmin/com/sony/scalar/sysutil/ScalarInput.j`。
`KeyEvent.getScanCode()` 返回的是**十进制小整数**（103、108、232…），不是位域常量。PMCADemo 也是直接引用 `ScalarInput.ISV_KEY_*` 的同一个值。

| 常量 | 值 | 含义 |
|------|----|------|
| `ISV_KEY_UP` | 103 | D-pad 上 |
| `ISV_KEY_LEFT` | 105 | D-pad 左 |
| `ISV_KEY_RIGHT` | 106 | D-pad 右 |
| `ISV_KEY_DOWN` | 108 | D-pad 下 |
| `ISV_KEY_ENTER` | 232 | 中央 OK |
| `ISV_KEY_PLAY` | 207 | 回放 |
| `ISV_KEY_MENU` | 514 | MENU |
| `ISV_KEY_SK1` | 229 | MENU 的软键别名（PMCADemo 同等处理） |
| `ISV_KEY_SK2` | 513 | 与 DELETE 同组 |
| `ISV_KEY_DELETE` | 595 | 删除 |
| `ISV_KEY_FN` | 520 | Fn |
| `ISV_KEY_AEL` | 532 | AEL |
| `ISV_KEY_STASTOP` | 515 | 录制开始/停止 |
| `ISV_KEY_CUSTOM1` | 622 | C1 |
| `ISV_KEY_S1_1` / `ISV_KEY_S2` | 516 / 518 | 快门半按 / 全按 |
| `ISV_KEY_MODE_DIAL` | 572 | 模式拨盘 |
| `ISV_DIAL_1_CLOCKWISE` / `COUNTERCW` | 525 / 526 | 前拨轮 ± |
| `ISV_DIAL_2_CLOCKWISE` / `COUNTERCW` | 528 / 529 | 后拨轮 ± |

> ⚠️ 本文档 2026-12-07 版曾列出 `0x00010000` 之类的位域值，**那是错的**：那些值不会出现在 `getScanCode()` 里，照此实现会导致"按键完全没反应"。任何新增按键都必须从 `ScalarInput.j` 抄值并在本表登记。

**注意**：扫描码按机型稳定，但不同机型仍可能缺键/换键；换机型时只替换 `KeymapTable` 实现，`KeyScanCodes` 保持与 stub 一致。

---

## 3. Keymap 语义动作定义

```kotlin
sealed interface KeymapAction {
    // 方向导航
    data object NavUp : KeymapAction
    data object NavDown : KeymapAction
    data object NavLeft : KeymapAction
    data object NavRight : KeymapAction
    
    // 确认 / 取消
    data object Select : KeymapAction      // Enter / OK
    data object Back : KeymapAction        // Trash / Delete (退出当前页面)
    data object Menu : KeymapAction        // Menu 键
    data object Fn : KeymapAction          // Fn 功能键
    
    // 快门 (通常 UI 不响应)
    data object ShutterHalfPress : KeymapAction
    data object ShutterFullPress : KeymapAction
    
    // 其他
    data object PlayPause : KeymapAction   // Play 键
    data object MovieToggle : KeymapAction // 录制/停止
    data object Custom1 : KeymapAction     // C1
    
    // 拨盘 (步进)
    data class Dial1(val steps: Int) : KeymapAction   // +N / -N
    data class Dial2(val steps: Int) : KeymapAction
    data class ModeDial(val position: Int) : KeymapAction
    
    // 生命周期
    data object LensAttached : KeymapAction
    data object LensDetached : KeymapAction
}
```

---

## 4. KeymapTable — 映射表接口

```kotlin
/**
 * 扫描码 → 语义动作 映射表。
 * 每个相机型号可以有自己的实现。
 */
interface KeymapTable {
    
    /** scancode → KeymapAction? (未映射返回 null) */
    fun mapScanCode(scanCode: Int): KeymapAction?
    
    /** 拨盘状态查询 (PMCADemo 用 ScalarInput.getKeyStatus) */
    fun getDialStatus(scanCode: Int): Int? = null
    
    companion object {
        /** 默认 Sony ILCE-7 / ILCE-7 II 映射 */
        val DEFAULT: KeymapTable = SonyILCE7KeymapTable()
    }
}

/**
 * 默认 Sony ILCE-7 / ILCE-7 II 系列按键映射。
 */
class SonyILCE7KeymapTable : KeymapTable {
    
    override fun mapScanCode(scanCode: Int): KeymapAction? = when (scanCode) {
        // 方向键 → 导航
        KeyScanCodes.ISV_KEY_UP       -> KeymapAction.NavUp
        KeyScanCodes.ISV_KEY_DOWN     -> KeymapAction.NavDown
        KeyScanCodes.ISV_KEY_LEFT     -> KeymapAction.NavLeft
        KeyScanCodes.ISV_KEY_RIGHT    -> KeymapAction.NavRight
        
        // Enter / Play → 确认（"点按"当前行）
        KeyScanCodes.ISV_KEY_ENTER    -> KeymapAction.Select
        KeyScanCodes.ISV_KEY_PLAY     -> KeymapAction.Select

        // Menu / SK1 / Delete / SK2 → Back（PMCADemo 的约定）
        KeyScanCodes.ISV_KEY_MENU,
        KeyScanCodes.ISV_KEY_SK1,
        KeyScanCodes.ISV_KEY_DELETE,
        KeyScanCodes.ISV_KEY_SK2      -> KeymapAction.Back

        // 快捷键：直接开关对应菜单行
        KeyScanCodes.ISV_KEY_FN       -> KeymapAction.TOGGLE_WIFI_MODE
        KeyScanCodes.ISV_KEY_CUSTOM1  -> KeymapAction.TOGGLE_PTP_SERVER
        KeyScanCodes.ISV_KEY_STASTOP  -> KeymapAction.SHOW_LOG

        // 快门 / AEL / 拨盘：故意不映射（会误触发），见实现类注释
        KeyScanCodes.ISV_KEY_S1_1,
        KeyScanCodes.ISV_KEY_S2,
        KeyScanCodes.ISV_KEY_AEL,
        KeyScanCodes.ISV_KEY_MODE_DIAL,
        KeyScanCodes.ISV_DIAL_1_CLOCKWISE,
        KeyScanCodes.ISV_DIAL_1_COUNTERCW,
        KeyScanCodes.ISV_DIAL_2_CLOCKWISE,
        KeyScanCodes.ISV_DIAL_2_COUNTERCW -> null // 特殊处理
        
        else -> null
    }
}
```

---

## 5. CameraKeyDispatcher — 分发器

```kotlin
/**
 * 统一入口: 接收 Android KeyEvent, 查表, 派发 KeymapAction。
 *
 * 使用方法:
 *   override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
 *       return cameraKeyDispatcher.onKeyDown(event) || super.onKeyDown(keyCode, event)
 *   }
 *   override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
 *       return cameraKeyDispatcher.onKeyUp(event) || super.onKeyUp(keyCode, event)
 *   }
 */
class CameraKeyDispatcher(
    private val keymap: KeymapTable = KeymapTable.DEFAULT,
) {
    private val _actions = MutableSharedFlow<KeymapAction>()
    val actions: SharedFlow<KeymapAction> = _actions.asSharedFlow()
    
    /** 是否拦截该事件 (返回 true 表示已消费) */
    fun onKeyDown(event: KeyEvent): Boolean {
        val scanCode = event.scanCode
        val action = keymap.mapScanCode(scanCode) ?: return false
        
        // 拨盘特殊处理
        if (scanCode.isDialCode()) {
            val steps = keymap.getDialDelta(scanCode)
            if (steps != 0) {
                scope.launch { _actions.emit(KeymapAction.Dial1(steps)) }
            }
            return true
        }
        
        scope.launch { _actions.emit(action) }
        return true
    }
    
    fun onKeyUp(event: KeyEvent): Boolean {
        val scanCode = event.scanCode
        // 我们只在 keyDown 时派发语义事件 (Press)
        // keyUp 可留给需要的地方 (如长按检测)
        return scanCode in KeyScanCodes.ALL_MAPPED
    }
}
```

---

## 6. Compose 集成

```kotlin
@Composable
fun CameraKeypadHandler(
    dispatcher: CameraKeyDispatcher,
    // 每种语义动作的回调
    onNav: (Direction) -> Unit = {},
    onSelect: () -> Unit = {},
    onBack: () -> Unit = {},
    onMenu: () -> Unit = {},
) {
    LaunchedEffect(Unit) {
        dispatcher.actions.collect { action ->
            when (action) {
                KeymapAction.NavUp    -> onNav(Direction.UP)
                KeymapAction.NavDown  -> onNav(Direction.DOWN)
                KeymapAction.NavLeft  -> onNav(Direction.LEFT)
                KeymapAction.NavRight -> onNav(Direction.RIGHT)
                KeymapAction.Select   -> onSelect()
                KeymapAction.Back     -> onBack()
                KeymapAction.Menu     -> onMenu()
                else -> { /* 其他动作暂不处理 */ }
            }
        }
    }
}
```

---

## 7. 不同相机型号的替换策略

PMCA 各机型扫描码可能略有差异 (比如有的机型 Fn 和 AEL 对调了, 或者多了一个按键)。

替换方式:

```kotlin
// 方式 1: 在 flavor source set 里放专属 KeymapTable
// pmca/src/ilce7m1/kotlin/.../SonyILCE7M1KeymapTable.kt
// pmca/src/ilce7m2/kotlin/.../SonyILCE7M2KeymapTable.kt

// 方式 2: 在 Application 里按 BuildConfig.FLAVOR 选择
class App : Application() {
    val keymap: KeymapTable = when (BuildConfig.FLAVOR) {
        "ilce7m1" -> SonyILCE7KeymapTable()
        "ilce7m2" -> SonyILCE7M2KeymapTable()
        else -> SonyILCE7KeymapTable()
    }
}
```

**推荐方式 1** — 利用 pmca module 已有的 `productFlavors`:

```kotlin
// pmca/build.gradle.kts
android {
    productFlavors {
        create("ilce7m1") { }
        create("ilce7m2") { }
    }
}
```

每个 flavor source set 放自己的 `KeymapTable` 实现。

---

## 8. 拨盘处理 (PMCADemo 方式)

PMCADemo 用 `ScalarInput.getKeyStatus()` 读取拨盘的绝对位置:

```java
// PMCADemo BaseActivity.java
case ScalarInput.ISV_DIAL_1_CLOCKWISE:
case ScalarInput.ISV_DIAL_1_COUNTERCW:
    return onUpperDialChanged(getDialStatus(ScalarInput.ISV_DIAL_1_STATUS) / 22);
```

`/ 22` 是将扫描码变化量转换为 "步进数" (每 22 个单位 = 1 步)。

**我们的简化实现**:

```kotlin
interface KeymapTable {
    fun getDialDelta(scanCode: Int): Int = when (scanCode) {
        KeyScanCodes.ISV_DIAL_1_CLOCKWISE -> 1
        KeyScanCodes.ISV_DIAL_1_COUNTERCW -> -1
        KeyScanCodes.ISV_DIAL_2_CLOCKWISE -> 1
        KeyScanCodes.ISV_DIAL_2_COUNTERCW -> -1
        else -> 0
    }
}
```

更精确的实现需要调用 `ScalarInput.getKeyStatus()` (Sony 私有 API)。
先做简化版，后续有需要再补。

---

## 9. 长按检测

如果需要检测长按 (比如长按 Back 退出), 在 `CameraKeyDispatcher` 里加:

```kotlin
private val pressedAt = mutableMapOf<Int, Long>() // scanCode → press time

fun onKeyDown(event: KeyEvent): Boolean {
    pressedAt[event.scanCode] = System.currentTimeMillis()
    // ...
}

fun onKeyUp(event: KeyEvent): Boolean {
    val pressDuration = pressedAt.remove(event.scanCode)?.let {
        System.currentTimeMillis() - it
    } ?: 0
    
    if (pressDuration > LONG_PRESS_THRESHOLD_MS) {
        scope.launch { _actions.emit(KeymapAction.LongPress(...)) }
    }
    // ...
}
```

暂时**不实现长按**，先支持基本的短按。

---

## 10. 文件组织

```
keymap/
├── KeyScanCodes.kt         ← 所有扫描码常量定义 (无逻辑)
├── Keymap.kt               ← KeymapAction 语义枚举
├── KeymapTable.kt          ← 映射表接口 + 默认实现
└── CameraKeyDispatcher.kt  ← 分发器 + Flow 派发
```

---

## 变更记录

| 日期 | 变更 |
|------|------|
| 2026-12-07 | 初版，完整解耦设计：scancode → 语义动作 → UI |
| 2026-12-08 | **扫描码全部改为 stub 原值**（103/105/106/108/232/514…，旧版 `0x0001xxxx` 位域值无效）；映射对齐 PMCADemo `BaseActivity`（ENTER/PLAY=Select，MENU/SK1/DELETE/SK2=Back，FN/C1/STASTOP=菜单快捷方式，快门与拨轮不映射）；实际实现为 Java（`pmca/src/main/java/io/github/fotlab/pmca/keymap/`），文中 Kotlin 片段仅表达语义 |
| 2026-12-08 | 新增 §0「实现现状（权威）」：改为 `scanCode → KeymapAction → VirtualKey → UiAction` 四步链路；`KeymapAction` 收敛为 `NAV_*/SELECT/MENU/UNKNOWN`，删除 `Back` 与所有 `TOGGLE_*/SHOW_LOG/PLAY_PAUSE`；**MENU/SK1 为唯一退出与停止键**，DELETE/SK2 不再参与（不抄 PMCADemo 的 delete=back）；拦截点改为 `dispatchKeyEvent()` 并吞掉 mapped 键的 UP/repeat |
