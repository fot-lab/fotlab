# 按键映射模块设计

> 参考: `external/PMCADemo/app/src/main/java/com/github/ma1co/pmcademo/app/BaseActivity.java` (Sony ScalarInput 扫描码映射)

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

PMCADemo 使用 `com.sony.scalar.sysutil.ScalarInput` 常量。我们需要自己定义一份 (因为 pmca 不一定依赖 OpenMemories Framework)。

从 PMCADemo `BaseActivity.java` 中提取的完整扫描码列表:

```kotlin
// 方向键
const val ISV_KEY_UP        = 0x00010000
const val ISV_KEY_DOWN      = 0x00010001
const val ISV_KEY_LEFT      = 0x00010002
const val ISV_KEY_RIGHT     = 0x00010003

// 确认键
const val ISV_KEY_ENTER     = 0x00010004

// 功能键
const val ISV_KEY_FN        = 0x00010005
const val ISV_KEY_AEL       = 0x00010006
const val ISV_KEY_MENU      = 0x00010007
const val ISV_KEY_SK1       = 0x00010007  // 与 MENU 同值 (PMCADemo 映射相同)
const val ISV_KEY_SK2       = 0x0001000B

// 快门
const val ISV_KEY_S1_1      = 0x00010008  // 半按对焦 (onKeyDown)
const val ISV_KEY_S1_2      = 0x00010009  // 半按释放 (onKeyUp)
const val ISV_KEY_S2        = 0x0001000A  // 全按快门

// 其他
const val ISV_KEY_PLAY      = 0x0001000C
const val ISV_KEY_STASTOP   = 0x0001000D  // 录制/停止
const val ISV_KEY_CUSTOM1   = 0x0001000E  // C1 自定义键
const val ISV_KEY_DELETE    = 0x0001000B  // 与 SK2 同值 (PMCADemo 映射相同)

// 镜头插拔
const val ISV_KEY_LENS_ATTACH = 0x0001000F

// 拨盘 (步进)
const val ISV_DIAL_1_CLOCKWISE    = 0x00020000
const val ISV_DIAL_1_COUNTERCW    = 0x00020001
const val ISV_DIAL_2_CLOCKWISE    = 0x00020002
const val ISV_DIAL_2_COUNTERCW    = 0x00020003

// 模式拨盘
const val ISV_KEY_MODE_DIAL = 0x00030000
```

**注意**: 这些值是从 PMCADemo 源码中直接提取的，实际运行时需要在设备上用 `KeyEvent.getScanCode()` 验证。
PMCA 框架的扫描码可能因 Android 版本或相机型号略有不同。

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
        
        // Enter → 确认
        KeyScanCodes.ISV_KEY_ENTER    -> KeymapAction.Select
        
        // Trash/Delete → Back (PMCADemo 的约定)
        KeyScanCodes.ISV_KEY_DELETE,
        KeyScanCodes.ISV_KEY_SK2      -> KeymapAction.Back
        
        // Menu / SK1
        KeyScanCodes.ISV_KEY_MENU,
        KeyScanCodes.ISV_KEY_SK1      -> KeymapAction.Menu
        
        // Fn
        KeyScanCodes.ISV_KEY_FN       -> KeymapAction.Fn
        
        // 快门
        KeyScanCodes.ISV_KEY_S1_1     -> KeymapAction.ShutterHalfPress
        KeyScanCodes.ISV_KEY_S2       -> KeymapAction.ShutterFullPress
        
        // Play
        KeyScanCodes.ISV_KEY_PLAY     -> KeymapAction.PlayPause
        
        // Movie
        KeyScanCodes.ISV_KEY_STASTOP  -> KeymapAction.MovieToggle
        
        // C1
        KeyScanCodes.ISV_KEY_CUSTOM1  -> KeymapAction.Custom1
        
        // 镜头
        KeyScanCodes.ISV_KEY_LENS_ATTACH -> KeymapAction.LensAttached
        
        // 拨盘 → 由 CameraKeyDispatcher 处理 (需要查询状态)
        KeyScanCodes.ISV_DIAL_1_CLOCKWISE,
        KeyScanCodes.ISV_DIAL_1_COUNTERCW,
        KeyScanCodes.ISV_DIAL_2_CLOCKWISE,
        KeyScanCodes.ISV_DIAL_2_COUNTERCW,
        KeyScanCodes.ISV_KEY_MODE_DIAL -> null // 特殊处理
        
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
