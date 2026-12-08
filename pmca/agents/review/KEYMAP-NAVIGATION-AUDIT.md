# PMCA 按键与方向键导航审计

- 审计方式: 纯静态阅读 —— Sony stub（`external/OpenMemories-Framework/stubs/**/*.j`）、参考实现 `external/PMCADemo`、本仓 `pmca/src/**`。**未编译、未真机验证**（本机无 JDK / Android SDK）。
- 涉及源码: `ScalarInput.j`（全文 381 行）、`KeyStatus.j`、OpenMemories `framework/src/main/java/**`（全量 grep，确认无按键层）、PMCADemo `BaseActivity` / `MainActivity` / `KeyEventActivity` / `WebView` / `res/layout/*`、`pmca/keymap/*`、`pmca/iptp/MainActivity.java`、`pmca/src/sony-stub/**`（确认无 `ScalarInput` stub）、`pmca/build.gradle`（系统版本）。
- 证据约定: `📄 已读源码` = 本次实际读到的文件与行；`❔ 未验证` = 推断或引用平台行为但本机无 framework 源码可核；`✅` = 真机实测（本文档**没有**任何 `✅` 条目）。
- 结论摘要: 相机按键的可靠通道是 **`scanCode`**，不是 `keyCode`；导航是**平台默认行为**，PMCADemo 没有任何自定义导航代码；"用 `RelativeLayout` 方便方向键"这条猜测**证据不支持**。本仓已在 Activity 层按 `scanCode` 派发，因此不受 `keyCode` 那条 `❔` 约束。**OpenMemories 框架层不提供任何按键/拨盘封装**，映射全部是 app 层代码；**拨盘是"事件给方向、状态给位置"的双通道**，与普通按键不同（§7）。

> 与 [`PMCA-API-COMPLIANCE.md`](PMCA-API-COMPLIANCE.md) 的分工：该文档管"API 能不能用"，本文档管"按键怎么进来、导航谁来处理"。§9.4 只保留结论与本文档链接。

---

## 0. 结论速览

| # | 结论 | 标签 | 证据位置 |
|---|---|---|---|
| K1 | stub 定义 178 个 `ISV_*` 整型常量：`ISV_KEY_*` 142、`ISV_DIAL_*` 12、`ISV_RING_*` 6、`ISV_CEC_*` 18 | 📄 | `ScalarInput.j` 全文件计数 |
| K2 | stub 是**全家族超集**，不能反推 ILCE-7 有哪些键；本机真实键集只能真机枚举 | 📄（超集）/ ❔（本机键集） | `ScalarInput.j`；对比 PMCADemo 仅引用 25 个常量 |
| K3 | PMCADemo 只引用 25 个常量：19 个键 + 6 个拨盘常量 | 📄 | 全仓 `ScalarInput\.(ISV_\w+)` 去重 |
| K4 | 相机键到达 View 层时 `keyCode` **可能为 0**，只有 `scanCode` 可靠 | 📄（存在特判）/ ❔（哪些键） | `WebView.java:13-24` |
| K5 | PMCADemo **零**自定义导航代码：无 `requestFocus`/`setFocusable`/`nextFocus*`/`setSelection`/`performItemClick` | 📄 | 全仓 java+xml grep 为空 |
| K6 | 导航由平台默认机制承担：`BaseActivity` 默认处理器一律 `return false`，事件落到 view 树 | 📄（返回语义）/ ❔（平台细节） | `BaseActivity.java:143-173` |
| K7 | 猜测"`RelativeLayout` 是为方便方向键导航"**证据不支持**，倾向是当根容器的习惯写法 | ❔ 猜测 | 本文 §4 |
| K8 | 本仓用 `scanCode` 派发（`CameraKeyDispatcher`），不依赖 `keyCode`，绕开 K4/K6 的 `❔` | 📄 | `pmca/keymap/*`、`MainActivity.onKeyDown` |
| K9 | Android 1.0 的方向键导航 = **焦点系统 + `FocusFinder` 几何搜索 + 未消费按键回退**，不是各控件自己实现 | ❔（外部知识） | §3.1 |
| K10 | ILCE-7 的系统是 **Android 2.3.7 Gingerbread**，与本机制同源（1.0 的直系后代） | 📄 | `pmca/build.gradle` 的 `minSdkVersion 10` 注释 |
| K11 | **OpenMemories-Framework 没有任何按键/拨盘封装**：framework 全量 grep `ScalarInput\|KeyStatus\|KeyEvent` 为 0 命中，README 的 wrapper 只有 DeviceInfo / DateTime / DisplayManager / MediaManager | 📄 | §6.1 |
| K12 | PMCADemo 的映射 = `BaseActivity` 的 **scanCode 双 switch + 22 个模板钩子**；钩子默认一律 `return false`（放行给 view 树），**唯一默认 `true` 的是 DELETE/SK2** | 📄 | `BaseActivity.java:40-137,143-181` |
| K13 | **拨盘是"事件 + 状态"双通道**：转一格发一个 `KeyEvent`（scanCode = CW/CCW 常量），**幅度不在事件里**，必须另读 `getKeyStatus(STATUS).status` | 📄 | `BaseActivity.java:76-83,139-141` |
| K14 | 拨盘**方向只由 scanCode 决定**；`status` 是位置/累计量而非有符号增量（CW/CCW 共用同一分支、传同一个值） | 📄（结构）/ ❔（语义） | §7.2 |
| K15 | 拨盘族的编码规律是 `STATUS / STATUS+1(CW) / STATUS+2(CCW)`，**但 `DIAL_3` 反序**（CCW=634 < CW=635）→ 方向必须看常量名，不能用算术推 | 📄 | `ScalarInput.j:43-66` |
| K16 | 本仓 `sony-stub` 只有 5 个类，**没有 `ScalarInput` / `KeyStatus`**，也没有任何 `ISV_DIAL_*_STATUS` 常量 → 当前代码连"读拨盘状态"的类都不存在 | 📄 | `pmca/src/sony-stub/java/**`、`KeyScanCodes.java` |
| K17 | `DIAL_1` / `DIAL_2` ↔ ILCE-7 前转盘/后转盘的对应关系未知（PMCADemo 只叫 upper / lower） | ❔ | §7.4 |

---

## 1. 按键常量全集（stub 是唯一真值源）

`external/OpenMemories-Framework/stubs/src/main/jasmin/com/sony/scalar/sysutil/ScalarInput.j` 的 `.field public static final ISV_XXX I = N` 形式：

| 分类 | 数量 | 说明 |
|---|---|---|
| `ISV_KEY_*` | 142 | 机身键 + D-pad + 快门 + 变焦 + LANC + IR 遥控 + 若干机型专有键 |
| `ISV_DIAL_*` | 12 | `DIAL_1/2/3` 的 `±`、`STATUS`、`KURU` |
| `ISV_RING_*` | 6 | 转环 / 镜头光圈环 |
| `ISV_CEC_*` | 18 | HDMI-CEC 遥控键 |

配套 `KeyStatus.j`（读键的**当前电平**，不是事件）：

| 成员 | 值 | 用途 |
|---|---|---|
| `status` / `valid` 字段 | — | `ScalarInput.getKeyStatus(code)` 返回值 |
| `INVALID` | 0 | — |
| `STATUS_INVALID` | 2147483647 | 未定义键 |
| `STATUS_OFF` / `STATUS_ON` | 0 / 1 | 按住/释放 |
| `VALID` | 1 | `valid` 的有效值 |

>`📄` PMCADemo 用它读拨盘：`getDialStatus(...) / 22`（`BaseActivity.java:76-83,139-141`）——拨盘不是离散键，而是**分量程的模拟值**，所以要用 `STATUS` 常量去读数，不能当事件处理。

### ILCE-7 家族扫描码真值（本仓采用值）

| 键 | scanCode | 键 | scanCode |
|---|---|---|---|
| UP | 103 | DOWN | 108 |
| LEFT | 105 | RIGHT | 106 |
| ENTER | 232 | MENU | 514 |
| SK1 | 229 | SK2 | 513 |
| PLAY | 207 | DELETE | 595 |
| FN | 520 | AEL | 532 |
| STASTOP | 515 | CUSTOM1 | 622 |
| S1_1（半按） | 516 | S2（全按） | 518 |
| MODE_DIAL | 572 | DIAL_1 CW/CCW | 525 / 526 |
| DIAL_2 CW/CCW | 528 / 529 | — | — |

> 早期版本 `KeyScanCodes.java` 用的是 1..20 的占位整数，与上表无关；`KeyEvent.getScanCode()` 永不返回那些值，等于**全部物理键哑火**。已在 2026-12-08 修正（见 `PMCA-API-COMPLIANCE.md` 对应小节）。

---

## 2. 事件到达路径

```
相机硬件 → 内核 input → InputManager
   → Activity.dispatchKeyEvent(KeyEvent{keyCode, scanCode})
        ├─ 我们的 MainActivity.onKeyDown → CameraKeyDispatcher.dispatchKeyDown(scanCode)  → 命中则消费
        └─ 未消费 → super.onKeyDown(keyCode, event)
                        → Window/DecorView
                              → 焦点 View（若有）→ AbsListView 等自身处理
```

- `📄` PMCADemo 走的是右分支：`BaseActivity.onKeyDown` switch 的 `default:` 与所有默认处理器都返回 `false`（`BaseActivity.java:84-86,143-173`），事件因此交给 view 树。**唯一的例外**是 `DELETE`/`SK2`：`onDeleteKeyDown()` 返回 `true` 直接吞掉，`onDeleteKeyUp()` 调 `onBackPressed()`（`:175-181`）——即"删除键当返回键"是**手动实现**的，不是平台给的。
- `❔` **哪些键的 `keyCode` 是 0**：`WebView.java:13-24` 对 `keyCode == 0` 特判返回 `false`（让事件上抛给 Activity），证明至少一部分相机键 `keyCode` 为 0。若 `keyCode` 全为 0，`ListView` 不会响应方向键，而 PMCADemo 首屏正是 `ListView` —— 故**反推** D-pad 的 `keyCode` 有效。**反推不是实测。**
- `📄` 定论工具现成：PMCADemo `KeyEventActivity` 的 `onKeyDown/onKeyUp` 会打印 `keyCode + event.getScanCode()`（`KeyEventActivity.java:33-44`），且逐个键打印名称（`:46-76`）。真机按一遍即得全表。

---

## 3. 导航：到底是谁在处理方向键

**`📄` 事实：PMCADemo 里没有任何导航代码。**

对整个 `external/PMCADemo`（`*.java` + `*.xml`）grep 以下 API，全部 0 命中：

`requestFocus` / `setFocusable` / `nextFocusUp|Down|Left|Right` / `focusSearch` / `descendantFocusability` / `android:focusable` / `setSelection` / `performItemClick`

**`📄` 主界面只有三行装配代码**（`MainActivity.java:65-67`）：

```java
ListView listView = (ListView) findViewById(R.id.listView);
listView.setAdapter(new ListAdapter<ActivityListItem>(this, activities));
listView.setOnItemClickListener(this);
```

没有 `setSelection(0)`、没有 `requestFocus()`、没有 `setItemsCanFocus`。点击回调（`:70-74`）只负责 `startActivity`。

**`❔` 平台侧细节**（本仓无 framework 源码、本机无 SDK，未核对）：焦点引擎按几何位置寻找下一个可聚焦 View；`AbsListView` 自身处理 `DPAD_UP/DOWN` 移动选中项、`DPAD_CENTER` 触发 `performItemClick`。这两句是"导航能用"的**全部来源**，但属平台行为，本文档不把它写成 `📄`。

**推论（`📄` 支撑）**：PMCADemo 的列表导航是"默认焦点 + 默认按键处理"的结果，与自定义代码无关。它对我们最大的价值不是"抄布局"，而是证明**这台机器上方向键能驱动标准 View 的焦点系统**（前提是 `keyCode` 有效，见 §2 的 `❔`）。

### 3.1 补：平台侧机制 —— Android 1.0 的方向键导航到底做了什么

> **证据等级**：本节把上面那两个 `❔`（"焦点引擎按几何位置找下一个 View"、"`AbsListView` 自己处理 DPAD"）展开成机制描述。内容来自 Android 1.0 起 View 系统的公开 API 与设计行为，**不是从本仓源码读出来的**，且本机无法访问 AOSP 1.0 源码（`raw.githubusercontent.com` 与 `android.googlesource.com` 均被网络拦截），**故整节统一标 `❔`**。
>
> **为什么对相机有效**：ILCE-7 系统是 **Android 2.3.7 Gingerbread**（`📄` `pmca/build.gradle` 的 `minSdkVersion 10` 注释），2.x 的焦点/按键框架是 1.0 的直系后代，算法与状态机没有换过（只改了 `InputStage` 的分层和 touch mode 细节）。

**一句话结论**：不是"每个控件自己写导航"，而是 View 系统内建的**焦点（focus）+ 几何焦点搜索（`FocusFinder`）+ 未消费按键回退**三件套。方向键 = "移动焦点"，确认键 = "点击当前焦点"。

#### 3.1.1 事件通路（"回退导航"就落在最后一步）

```
KeyEvent(ACTION_DOWN, KEYCODE_DPAD_UP/DOWN/LEFT/RIGHT/CENTER)
  → Activity.dispatchKeyEvent()
  → Window.superDispatchKeyEvent()
  → DecorView / ViewGroup.dispatchKeyEvent()      // 沿焦点链向下找
  → 焦点 View 的 dispatchKeyEvent()
       → OnKeyListener.onKey()
       → View.onKeyDown() / onKeyUp()
  → 全链路无人返回 true
  → 框架 focusSearch(direction) + requestFocus()  ← 导航在这里发生
```

四条要点（均 `❔`）：

1. 焦点是 **Window 内单一全局焦点**（`View.requestFocus()`）。`ViewGroup` 记住自己的 `mFocused` 子 View，键事件沿这条链走；**兄弟布局里的控件收不到**。
2. 回退导航（1.0 在 `ViewRoot`，后来在 `ViewRootImpl` 的 `ViewPostImeInputStage`）只对 D-pad 方向键与 TAB 生效：拿到焦点 View 调 `focusSearch(direction)`，非 null 就 `requestFocus()`，null 就什么都不发生 —— **"按了没反应"就是这么来的**。
3. 确认键（`KEYCODE_DPAD_CENTER` / ENTER）在 `View` 基类里被转成 `performClick()`（重复按下走 `performLongClick()`），所以任何 clickable View 天生支持"方向键选中 + 中心键确定"。
4. TAB / SHIFT+TAB 走 `FOCUS_FORWARD` / `FOCUS_BACKWARD`，按 `addFocusables` 收集顺序遍历。

#### 3.1.2 `FocusFinder` 的几何算法

`android.view.FocusFinder`（1.0 起存在）判定"下一个焦点"分四步：

1. **先看显式指定**：`View.getNextFocusUpId()` 等（XML `android:nextFocusUp/Down/Left/Right`），有就直接用，跳过几何计算。
2. **收集候选**：`addFocusables(views, direction)` —— **容器可以按方向只交出部分子 View**，`ListView` / `ScrollView` 就是靠这个把"内部滚动"与"焦点外跳"分开；候选还要可见、`focusable`、未被裁掉。
3. **光束法（beam）**：以当前焦点矩形为基准朝 `direction` 投一束光束，候选须在该方向的半平面内且与光束相交，`beamBeats()` 排除明显更偏的。
4. **打分**：`getWeightedDistanceFor(major, minor) = 13·major² + minor²` —— 主轴权重 13 倍，即"先保证确实在往上/下走，再比对齐度"。

这套算法对规则网格（Launcher 应用列表、九宫格）很好用，对复杂/不规则布局经常"跳错"，所以那个年代大量代码要手写 `nextFocus*` 纠偏。

#### 3.1.3 控制面（XML，全部 API 1 就有）

```xml
android:focusable="true|false"          <!-- TextView 默认 false；Button/CheckBox/ListView item 默认 true -->
android:focusableInTouchMode="true"     <!-- 基本只给 EditText 用 -->
android:nextFocusUp / Down / Left / Right
android:descendantFocusability="beforeDescendants|afterDescendants|blockDescendants"
```

1.0 时代没有 `RecyclerView`、没有焦点自动推断、没有 `focusedByDefault`，全靠这些属性手工编排。

#### 3.1.4 触摸模式（touch mode）—— 那个年代最容易踩的一环

`ViewRoot.ensureTouchMode()` 管着它：

| 触发 | 行为 |
| --- | --- |
| 手指触屏 | 进入 touch mode：**清焦点**、不画焦点高亮、`ListView` 的 `listSelector` 不显示、普通 View 的 `requestFocus()` **无效**（除非 `focusableInTouchMode`） |
| 按任意硬件键 | 退出 touch mode：重新给根视图请求焦点（默认向 `FOCUS_DOWN` 找可聚焦 View），焦点链与高亮恢复 |

典型手感：手指划过列表后再按方向键，**第一下往往只是"退出 touch mode + 恢复焦点"**，并没有真的移动。`View.isInTouchMode()` 可查此状态。

> `❔` 推论（对我们有用）：ILCE-7 机身无触摸屏（产品事实，本仓无源码可证），touch mode 很可能永不进入，因此焦点应始终存在、方向键第一下就该生效。**未真机确认**，已列入 §8 待验证清单（NV-11）。

#### 3.1.5 各控件对方向键的处理（§3 里"平台默认行为"的具体清单）

| 控件 | 方向键语义 |
| --- | --- |
| `Button` / `CheckBox` / 任意 clickable | 焦点高亮 + 中心键 `performClick()` |
| `ListView` | 上下移动内部 `mSelectedPosition`（`listSelector` 绘制），越界才滚动；**不改焦点** |
| `ScrollView` | 上下 `arrowScroll` 滚动；左右忽略 |
| `EditText` | 上下键在行间移光标，左右键移字符 |
| `RadioGroup` / `Spinner` / `TabHost` / `DatePicker` | 各自重写 `onKeyDown`，映射为换项 / 换列 / 展开 |
| `WebView` | 滚页面，或在链接间移动焦点 |

#### 3.1.6 对我们这个仓库的三点含义

1. PMCADemo 首屏 `ListView` 的上下导航**确实不需要任何代码**（§3 已证），靠的就是 `AbsListView` 自己消费 `DPAD_UP/DOWN` —— 这条现在有了机制解释，但仍是 `❔`（无 framework 源码、无真机）。
2. 我们把菜单做成单个 `TextView`（§5）等于**自愿放弃**这套东西：`TextView` 非 clickable、不处理方向键，一切靠 `CameraKeyDispatcher` 自己算。
3. 若改回 `ListView`，自己需要做的只有"让某行处于 selected 状态"（`setSelection`）+ 触发（`performItemClick`），按键消费仍可留在 `scanCode` 派发层（与 §5 最后一条一致）。

---

## 4. 猜测复核：`RelativeLayout` 是为方向键导航而选的吗？

> **状态：`❔` 猜测，不是结论。** 选容器类型属原作者主观选择，源码里不会留下理由；下列证据只能说明"没有支持它的痕迹"。

| 观察 | 标签 | 说明 |
|---|---|---|
| 全仓零焦点/零导航 API（见 §3） | 📄 | 若"为导航而选布局"，通常会配套出现 `requestFocus`/`nextFocus*` 之类的痕迹，一个都没有 |
| `list.xml`：`RelativeLayout` + **一个** `ListView`，零属性零 layout 规则 | 📄（结构）/ ❔（等价性推论） | 单子 View 无规则时它与 `FrameLayout` 无行为差异；这个用法不产生任何导航差异 |
| `log.xml`：`RelativeLayout` + **一个** `TextView`，仅 `android:gravity="bottom"` | 📄 | 同上，且 `gravity` 是文本对齐，不是焦点 |
| `activity_wifi.xml`：仅有 `layout_below="@+id/logView"` + `layout_alignParentBottom="true"` | 📄 | 规则动机是**定位**（TextView 在上、WebView 撑满剩余），与导航无关 |
| `image_list_item.xml`：行的容器是 **`LinearLayout`** | 📄 | 同 App 内两种容器并存，"导航必须靠 `RelativeLayout`"这一变体不成立 |
| `image.xml` / `activity_camera.xml`：均单子 View、无规则 | 📄 | 同上 |

**倾向（`❔`）**：证据不支持"为方向键导航而选 `RelativeLayout`"；更省事的解释是那个年代布局文件习惯拿它当根容器。

**对决策的要求**：不得以本条为据去改布局。要改 UI，理由是"观感/可用性"，并按需自行接管焦点或选中态。

---

## 5. 本仓的取舍（已落地）

- **`scanCode` 派发**：`CameraKeyDispatcher` → `KeymapTable.resolve(scanCode)` → `KeymapAction`。完全不看 `keyCode`，因此 §2 那条 `❔` 不约束我们。
- **映射表**（`SonyIlce7KeymapTable`）：UP/DOWN/LEFT/RIGHT → `NAV_*`；ENTER、PLAY → `SELECT`；MENU、SK1、DELETE、SK2 → `BACK`；FN → `TOGGLE_WIFI_MODE`；CUSTOM1 → `TOGGLE_PTP_SERVER`；STASTOP → `SHOW_LOG`。
- **故意不映射**：S1_1 / S1_2 / S2（快门）、AEL、MODE_DIAL、各拨盘。App 替换了拍摄 UI，半按/全按在此处无意义，绑成 `SELECT` 会在抓相机时误触发菜单。
- **UI 形态**：菜单是单个 `TextView` 里的 5 行文本（`> ` 作光标），不是 `Button`。代价是丢掉系统选中高亮与滚动；**这个代价来自我们自加的"只许 TextView"限制，不是平台限制** —— `📄` PMCADemo 的 `ListView + ListAdapter + android.R.layout.simple_list_item_2` 就是反例。相关取舍见 [`design/ui.md`](../design/ui.md) §0。
- **若改回 `ListView`**：保留 `scanCode` 派发，自己调 `setSelection()` + `performItemClick()`，不要赌 `keyCode` 成立（§2 的 `❔`）。这样既能拿回原生高亮/滚动，又不受平台 `keyCode` 未知性影响。

---

## 6. 按键映射：OpenMemories 与 PMCADemo 各自做了什么

### 6.1 OpenMemories-Framework 没有按键层

`📄` 对 `external/OpenMemories-Framework/framework/src/main/java/**` 全量 grep `ScalarInput|KeyStatus|KeyEvent|Dial`：**0 命中**（唯一的疑似命中是 `DeviceInfo.java` 里的局部变量名 `key` 和 `BiMap` 的泛型参数 `K`，与按键无关）。README 的 Features 只列了四个 wrapper：`DeviceInfo` / `DateTime` / `DisplayManager` / `MediaManager`。

**结论：OpenMemories 框架层对按键零封装。** 它提供的只是 stub（`ScalarInput.j` / `KeyStatus.j`）—— 一堆常量加一个查询方法，**没有监听器、没有回调、没有事件分发**。所谓"OpenMemories 的按键映射"仅仅指这张常量表；"按键怎么变成动作"必须由 app 自己实现。

`📄` stub 的完整 API 面只有这些：

| 成员 | 说明 |
| --- | --- |
| `getKeyStatus(int) → KeyStatus` | 唯一可用的读取入口，**查询当前电平/状态**，不是事件 |
| `getKeyLogicCode(int,int,int) → int` | 源码注解 `; added in V3`，无语义说明；本仓与 PMCADemo 均未使用 `❔` |
| `getMaxModeForKeyLogicCode() → int` | 同上，未使用 `❔` |
| `KeyStatus{status, valid}` + 5 个常量 | 见 §1 |

`📄` 附带发现：stub 里 `ISV_KEY_FOCUS_HOLD = 603` 与 `ISV_KEY_ISO_2 = 603` **同值**（`ScalarInput.j:133,189`），`ISV_KEY_CUSTOM = 588` 与 `ISV_KEY_SLI_AF_MF_AEL = 589`、`ISV_KEY_SLI_AF_MF = 596` 相邻混淆。这进一步支持 §0 K2 的判断：**这张表是多代机型叠加出的超集，存在别名与重号，不能当权威语义表用。**

### 6.2 PMCADemo 的映射结构：scanCode 双 switch + 模板钩子

`📄` `BaseActivity.java`：`onKeyDown` / `onKeyUp` 各一个大 `switch (event.getScanCode())`，每个 case 调一个 `protected boolean onXxxKeyDown()` / `onXxxKeyUp()`；基类把 22 个钩子**全部实现为 `return false`**（`:143-173`），子类按需覆写。`KeyEventActivity` 覆写全部钩子做打印（`:46-76`）—— **这就是现成的"全键枚举器"**。

完整映射（`📄` `BaseActivity.java:40-137`）：

| scanCode | 常量 | onKeyDown 钩子 | onKeyUp 钩子 | PMCADemo 语义 |
| --- | --- | --- | --- | --- |
| 103 / 105 / 106 / 108 | `ISV_KEY_UP` / `LEFT` / `RIGHT` / `DOWN` | `onUp/Down/Left/RightKeyDown` | 同名 `…KeyUp` | D-pad |
| 232 | `ISV_KEY_ENTER` | `onEnterKeyDown` | `onEnterKeyUp` | 中央 OK |
| 514 / 229 | `ISV_KEY_MENU` / `ISV_KEY_SK1` | **同一个** `onMenuKeyDown` | `onMenuKeyUp` | MENU 与 SK1 合并 |
| 595 / 513 | `ISV_KEY_DELETE` / `ISV_KEY_SK2` | **同一个** `onDeleteKeyDown` | `onDeleteKeyUp` | 唯一默认吞键，见下 |
| 516 | `ISV_KEY_S1_1` | `onFocusKeyDown` | `onFocusKeyUp` | 半按 = 对焦 |
| 517 | `ISV_KEY_S1_2` | **无钩子，直接 `return true`** | 同 | 空吞，什么都不做 |
| 518 | `ISV_KEY_S2` | `onShutterKeyDown` | `onShutterKeyUp` | 全按 = 快门 |
| 207 | `ISV_KEY_PLAY` | `onPlayKeyDown` | `onPlayKeyUp` | 回放 |
| 515 | `ISV_KEY_STASTOP` | `onMovieKeyDown` | `onMovieKeyUp` | 录制开始/停止 |
| 622 | `ISV_KEY_CUSTOM1` | `onC1KeyDown` | `onC1KeyUp` | C1 |
| 532 | `ISV_KEY_AEL` | `onAelKeyDown` | `onAelKeyUp` | AE 锁 |
| 520 | `ISV_KEY_FN` | `onFnKeyDown` | `onFnKeyUp` | Fn |
| 530 | `ISV_KEY_LENS_ATTACH` | `onLensAttached` | `onLensDetached` | **同一个 scanCode 承担"装上/卸下"两义** |
| 525 / 526、528 / 529 | `ISV_DIAL_1/2 CW/CCW` | `onUpperDialChanged` / `onLowerDialChanged` | `return true` | 见 §7 |
| 572 | `ISV_KEY_MODE_DIAL` | `onModeDialChanged` | `return true` | 见 §7 |

三个"坑"级细节：

1. **默认返回 `false`** → 事件继续 `super.onKeyDown` 落到 view 树。所以 PMCADemo 是"按键优先，未认领才交给平台"，**不是全吞**。这与我们 `UNKNOWN → false` 的策略一致。
2. **只有 DELETE/SK2 例外**：`onDeleteKeyDown()` 默认 `return true`（吞掉），`onDeleteKeyUp()` 调 `onBackPressed()` 再 `return true`（`:175-181`）。**"删除键 = 返回"是 App 自己实现的，不是平台行为**。
3. **`ISV_KEY_S1_2`（517）没有钩子**，down/up 都 `return true` —— 即"半按与全按之间的那一级"被静默吞掉（`📄`）。

### 6.3 `keyCode == 0` 的证据补强

§2 已记 `WebView.java:13-24` 对 `keyCode == 0` 特判 `return false`。读到全文后可以补两句（`📄`）：

- 这是 PMCADemo **自己写的 `WebView` 子类**（`extends android.webkit.WebView`），它主动把"`keyCode` 为 0 的键"放行回 Activity —— 说明作者明确知道部分相机键的 `keyCode` 是 0，且不希望被 `WebView` 吃掉。
- 但它**没有记录"哪些键"**，所以"`keyCode` 为 0 的键集"至今仍为 `❔`；这条同时也再确认了 `scanCode` 是唯一可靠字段。

### 6.4 本仓与 PMCADemo 的差异

| 维度 | PMCADemo | 本仓（`pmca/keymap/`） |
| --- | --- | --- |
| 判定字段 | `event.getScanCode()` | 同 `📄` |
| 映射结构 | 两个 switch + 22 个模板钩子 | `KeymapTable.resolve(scanCode)` + `KeymapAction` 枚举 |
| 未知键 | `super.onKeyDown` / `super.onKeyUp` | `UNKNOWN` → `dispatchKeyDown` 返回 `false` → `super.onKeyDown`（等价 `📄`） |
| `onKeyUp` | 逐键实现；**拨盘与模式盘一律 `return true`** | `dispatchKeyUp()` **恒 `false`** |
| 拨盘 | 已实现（读 `status / 22`） | 未实现（`UNKNOWN`） |
| 语义粒度 | 只到"哪个键" | 到"做什么"（`TOGGLE_WIFI_MODE` 等） |

**本次调研新增的风险（`⚠️`，属实现约束，不是 `❔`）**：

> 本仓 `dispatchKeyUp` 恒返回 `false`。按 PMCADemo 的写法，拨盘/模式盘的 keyUp 是**必须消费**的（`BaseActivity.java:126-133` 三个分支全 `return true`）。目前因拨盘未映射、down 阶段就没人认领，keyUp 同样漏给平台，暂时无害；**一旦启用拨盘（§7.5 方案 A），必须同时补 keyUp 消费**，否则同一次转动会以 down+up 两次进入平台，可能被当成方向键处理（平台如何处理未知 scanCode 的 keyUp 为 `❔`）。

### 6.5 小结

- "OpenMemories 提供按键映射"是**误读**：它只给常量。所有映射都是 PMCADemo 的 app 层代码。
- PMCADemo 的映射本质是**"键 → 回调"的路由表，不含语义**；`MENU = 返回`、`DELETE = 返回` 都是它自己的约定，不是 Sony 的。
- 我们沿用它的 `scanCode` 判定与"未知放行"策略，但把路由表升级成"`scanCode` → 语义动作"，因此**不能**直接照搬它的 keyUp 行为（见上面的 `⚠️`）。

---

## 7. 相机拨盘（滚轮）动作的映射

### 7.1 能"转"的输入有 6 族，PMCADemo 只用了 2 族

`📄` `ScalarInput.j:43-66,351-361` 全集：

| 族 | STATUS 常量 | CW scanCode | CCW scanCode | PMCADemo |
| --- | --- | --- | --- | --- |
| `DIAL_1` | `ISV_DIAL_1_STATUS` = 524 | 525 | 526 | ✅ `onUpperDialChanged(status / 22)` |
| `DIAL_2` | `ISV_DIAL_2_STATUS` = 527 | 528 | 529 | ✅ `onLowerDialChanged(status / 22)` |
| `DIAL_3` | `ISV_DIAL_3_STATUS` = 633 | **635** | **634** | ❌ |
| `DIAL_KURU` | `ISV_DIAL_KURU_STATUS` = 521 | 522 | 523 | ❌ |
| `RING` | `ISV_RING_STATUS` = 647 | 648 | 649 | ❌ |
| `RING_LENS_APERTURE` | `ISV_RING_LENS_APERTURE_STATUS` = 650 | 651 | 652 | ❌ |
| `MODE_DIAL` | （无独立 STATUS，读自身 572） | 572 | — | ✅ `onModeDialChanged(status)` |

三条**编码规律**（`📄`，建议直接写进常量注释）：

1. 每族是三个连续整数：`STATUS`、`STATUS+1`、`STATUS+2`，CW/CCW 各占一个。
2. **`DIAL_3` 是唯一反序的**：`COUNTERCW = 634 < CLOCKWISE = 635`，其余五族都是 CW 在前。按"`STATUS+1` = CW"的算术套 `DIAL_3` 会得到**相反方向** —— 所以**方向必须看常量名，不能用算术推**。
3. `MODE_DIAL` 情况特殊：它挂在 `ISV_KEY_*` 下（不是 `ISV_DIAL_*`），单个 `572`，`status` 读自身，**没有 CW/CCW 区分** —— 因为模式盘是**绝对档位选择器**，不是编码器。

### 7.2 事件形态：拨盘是"事件 + 状态"双通道

这是本节最重要的结论（`📄` 由 `BaseActivity` 的写法反推，结构无歧义）：

```
转一格  →  KeyEvent{ scanCode = 525 }                    ← 只表达"DIAL_1 朝 CW 动了一下"
        →  ScalarInput.getKeyStatus(524).status = 44     ← 另调一次才知道"到哪了"（44 / 22 = 2 格）
```

对比普通按键：按键的 `KeyEvent` **本身就是全部信息**（哪个键、按下还是松开）。**拨盘不是** —— 事件只告诉"某一族朝某方向动了一下"，**幅度与绝对位置必须另查 `getKeyStatus(STATUS)`**。这是 Sony 把编码器做成"边沿型事件 + 电平型状态"两套通道的结果，也正是 §1 里"`KeyStatus` 读的是电平不是事件"那条注释的真实用途。

由此可以确定两件事（`📄` 结构支撑，语义部分仍 `❔`）：

1. **方向只由 scanCode 决定**。`BaseActivity.java:76-81` 把 `DIAL_1_CLOCKWISE` 与 `DIAL_1_COUNTERCW` 放在**同一个 case 分支**、传**同一个** `status / 22` —— 说明 `status` 不是有符号增量，否则两个方向不可能共用一份读数。
2. **`/22` 是"计数 → 格"的换算**：`status` 是累计计数，一格 = 22 个计数，整数除法把余数丢掉，所以读数是"已经走过的整格数"。

`❔` 未验证（→ NV-4 扩展为 NV-7）：

- `status` 的**值域与回绕**：若为 0–255，`22 × 11 = 242`，第 12 格就 wrap；跨 wrap 的差值需要手动 ±256。
- `status` 在 app 启动前**是否已累计**（若是绝对计数，首个 delta 会很大）。
- `valid` 字段在按键瞬间的语义（`KeyStatus.valid` 与 `STATUS_ON` 同为 1，无法区分"有效"与"按下"）。

### 7.3 为什么 `MODE_DIAL` 不除 22

`📄` `BaseActivity.java:82-83`：`onModeDialChanged(getDialStatus(ScalarInput.ISV_KEY_MODE_DIAL))` —— **没有 `/22`**。合理：模式盘是**绝对档位选择器**（P/A/S/M/…），`status` 直接就是档位编号；`DIAL_1/2` 是**相对编码器**，才需要换算成格数。

`❔` 档位编号 ↔ P/A/S/M 的对照表 stub 里没有。`ISV_KEY_MODE_*`（535–551，如 `MODE_AUTO` 535、`MODE_PROGRAM` 537）看起来是"模式键"常量，但**它们与 `572` 读出的 `status` 是否同一套编号，stub 无法证明** —— 不要假设 `status == ISV_KEY_MODE_AUTO`。

### 7.4 `DIAL_1` / `DIAL_2` 对应 ILCE-7 上哪个物理件？

`📄` PMCADemo 只把它们叫 **upper dial / lower dial**（上/下拨盘）。这个命名来自 RX100 系列机身，**不是 A7 的叫法**。

`❔` 对 ILCE-7：机身上可转的件有「快门旁前转盘」与「背部后转盘（同时兼作四向键）」。哪一个报 `DIAL_1`、哪一个报 `DIAL_2`，静态阅读无法确定 —— **只能真机在 `KeyEventActivity` 上各转一下，看打印的是 upper 还是 lower**（→ NV-8）。

`❔` 另一个待验假设：A7 背部那个"控制轮"很可能**一个物理件同时产生两套事件** —— 按压 → `ISV_KEY_UP/DOWN/LEFT/RIGHT`（D-pad），旋转 → `ISV_DIAL_*`。若成立，"转轮换菜单行"与"按四向换菜单行"就是两条独立通道，必须分别测试（→ NV-9）。

### 7.5 如果要接拨盘：两条路径

现状（`📄`）：

- `KeyScanCodes.java` 只登记了 4 个拨盘 scanCode，**一个 `ISV_DIAL_*_STATUS` 都没有**（524 / 527 / 521 / 633 / 647 / 650 全缺）。
- `pmca/src/sony-stub/java/` 下**只有 5 个类**（`AndroidSystemStateService`、avio `DisplayManager`、`Gpelibrary`、`DirectConfiguration`、`DirectManager`），**没有 `ScalarInput` 也没有 `KeyStatus`**。
- 即：当前代码连"读拨盘状态"的类都不存在，方案 B 必须先补 stub。

| | 方案 A：只看事件 | 方案 B：事件 + 状态 |
| --- | --- | --- |
| 做法 | `525 → +1`、`526 → -1`，每次 keyDown 计一步，不调 `getKeyStatus` | keyDown 时读 `getKeyStatus(STATUS).status`，与上次值做差、`/22`，并处理 wrap |
| 需新增 | 无（`KeyScanCodes` 已有 4 个码） | `ScalarInput` + `KeyStatus` stub（从 `ScalarInput.j` / `KeyStatus.j` 抄成 `.java`）+ 6 个 STATUS 常量 |
| 风险 | `❔` 假设"一格 = 一个 KeyEvent"。若一格连发多个事件，会一次跳多行 | `❔` `/22` 刻度与回绕规则未验证，算错会跳变或反向 |
| 适用 | 菜单上下移动（步进语义，对精度不敏感） | 需要"转了多少格"或绝对位置的场景 |
| keyUp | **必须同时消费**（见 §6.4 的 `⚠️`） | 同 |

建议：先按方案 A 补一个 `DIAL_SCROLL` 语义动作并标 `❔`，用 NV-6/NV-7 定论后再决定是否上方案 B。注意 §5 里"拨盘故意不映射"的理由是"**会误触发菜单**"，与"**能不能读**"是两件事 —— 本节补的是后者。

### 7.6 `KURU` / `RING` / `DIAL_3` 是什么

- `ISV_DIAL_KURU_*`：`KURU` 疑为日语「くるくる」（转圈状），指某种连续旋转输入。`❔` 对应哪个物理件（镜头转环？拨杆？）stub 无法回答，ILCE-7 固件里是否存在于也未知。
- `ISV_RING_*` / `ISV_RING_LENS_APERTURE_*`：机身转环与镜头光圈环。`❔` ILCE-7 机身无控制环、E 卡口镜头无光圈环（产品事实，本仓无源码可证），因此这 6 个常量在 A7 上很可能永不到达。
- `DIAL_3`：第三个拨盘；A7 上没有第三个，疑似为摄像机/黑卡预留。

这三族都属于 §0 K2"stub 是全家族超集"的范畴：**不能因为常量存在就写映射**。

### 7.7 小结

1. 拨盘不是按键：**事件给方向，状态给位置**，两者必须配合（`📄`）。
2. 方向以**常量名**为准，不要用"`STATUS+1` = CW"的算术（`DIAL_3` 反序，`📄`）。
3. `/22` 的刻度、`status` 的值域 / 回绕 / 初值，只能真机定论（`❔`）。
4. 我们目前既不映射拨盘、也没有读状态的 stub；要接需先补 `ScalarInput` / `KeyStatus`（`📄`）。

---

## 8. 未验证清单与定论方式

| 编号 | 断言 | 定论方式 | 成本 |
|---|---|---|---|
| NV-1 | 方向键/确认键到达 View 时的 `keyCode` 是否为 `KEYCODE_DPAD_*` | 真机跑 PMCADemo `KeyEventActivity`，按一遍 D-pad + ENTER + 快门 + 拨盘，读日志 | 装一个 APK |
| NV-2 | ILCE-7 实际存在哪些键（142 个常量里哪些真会到达） | 同上，逐个按 | 同上 |
| NV-3 | `AbsListView`/焦点引擎在本固件上的实际行为（`DPAD_CENTER` 是否触发点击、`ENTER` 是否等价） | 同上，在列表项上用 ENTER 与 PLAY 分别按一次 | 同上 |
| NV-4 | 拨盘读数 `/ 22` 的步进在本机型上是否成立 | 真机读 `getKeyStatus(...).status` 原始值 | 同上 |
| NV-5 | `KeyStatus` 在按键瞬间的 `valid` 语义（是否只在按下有效） | 同上 | 同上 |
| NV-6 | 拨盘是否"一格 = 一个 KeyEvent"（方案 A 的前提） | 真机转一格，数 `KeyEventActivity` 打印了几行 | 同上 |
| NV-7 | `status` 的值域 / 回绕点 / app 启动前是否已累计（NV-4 的扩展） | 真机连续转 20 格，记录原始 `status` 序列与 `valid` | 同上 |
| NV-8 | `DIAL_1` / `DIAL_2` ↔ ILCE-7 前转盘 / 后转盘的对应 | 真机分别转两个盘，看打印 upper 还是 lower | 同上 |
| NV-9 | 背部控制轮的"按"与"转"是否分别走 `ISV_KEY_UP/DOWN/…` 与 `ISV_DIAL_*` | 真机在同一轮上各做一次 | 同上 |
| NV-10 | `MODE_DIAL` 的 `status` 档位编号 ↔ P/A/S/M 的对照 | 真机逐档切换并记录数值 | 同上 |
| NV-11 | ILCE-7 是否始终不进入 touch mode（即焦点是否始终存在、方向键第一下即生效） | 真机热启动后直接按方向键，看是否第一下就移动 | 同上 |

> 以上全部只能真机定论；静态阅读到不了这一层。**未验证前，任何"按键已就绪"的表述都只能写成 `❔`。**

---

## 9. 复现本文档的检索命令

```bash
# 1) stub 常量计数
grep -c '\.field public static final ISV_KEY_' \
  external/OpenMemories-Framework/stubs/src/main/jasmin/com/sony/scalar/sysutil/ScalarInput.j

# 2) PMCADemo 引用了哪些常量
grep -rho 'ScalarInput\.\(ISV_[A-Z0-9_]*\)' external/PMCADemo | sort -u

# 3) PMCADemo 是否写过任何焦点/导航代码（期望：无输出）
grep -rn 'requestFocus\|setFocusable\|nextFocus\|focusSearch\|descendantFocusability\|setSelection\|performItemClick' \
  external/PMCADemo --include=*.java --include=*.xml

# 4) 本仓是否还有路径以外的布局硬编码
grep -rn '"/' pmca/src/main/java

# 5) OpenMemories 框架是否封过按键（期望：无输出）
grep -rn 'ScalarInput\|KeyStatus\|KeyEvent' \
  external/OpenMemories-Framework/framework/src/main/java

# 6) 本仓是否已有 ScalarInput / KeyStatus stub（期望：无输出）
find pmca/src/sony-stub/java -name 'ScalarInput.java' -o -name 'KeyStatus.java'

# 7) 拨盘族的 STATUS 与 CW/CCW 常量（核对 §7.1 的编码规律，注意 DIAL_3 反序）
grep -n 'ISV_DIAL\|ISV_RING\|ISV_KEY_MODE_DIAL' \
  external/OpenMemories-Framework/stubs/src/main/jasmin/com/sony/scalar/sysutil/ScalarInput.j

# 8) PMCADemo 的 keyUp 是否消费拨盘（期望：三个分支都 return true）
grep -n -A2 'ISV_DIAL_1_CLOCKWISE\|ISV_DIAL_2_CLOCKWISE\|ISV_KEY_MODE_DIAL' \
  external/PMCADemo/app/src/main/java/com/github/ma1co/pmcademo/app/BaseActivity.java
```

---

## Change History

- 2026-12-08: 初版。汇总本轮关于按键与方向键导航的全部发现：stub 178 个常量与分类、PMCADemo 引用的 25 个、ILCE-7 扫描码真值表、`keyCode == 0` 的证据链、PMCADemo 零导航代码的证伪、"`RelativeLayout` 为导航"猜测的复核、本仓 `scanCode` 派发的取舍，以及 5 条待真机定论的 `❔`。全部结论为静态阅读，无 `✅` 实测项。
- 2026-12-08: 增补三节（用户指令）。① §3.1 "平台侧机制：Android 1.0 的方向键导航"——把原 §3 的 `❔` 展开成机制：事件通路与 `focusSearch` 回退、`FocusFinder` 光束法与 `13·major²+minor²` 打分、`nextFocus*`/`descendantFocusability` 控制面、touch mode 的清焦点与按键唤醒、各控件方向键语义，并说明 ILCE-7 跑 Android 2.3.7（`📄` build.gradle）故与本机制同源；**整节标 `❔`（无 AOSP 源码可核，网络拉取失败）。** ② 新增 §6 "按键映射：OpenMemories 与 PMCADemo 各自做了什么"——`📄` 证实 OpenMemories framework 全量 grep `ScalarInput|KeyStatus|KeyEvent` 零命中、只有 4 个非按键 wrapper，按键仅以 stub 常量形式存在；PMCADemo 是"scanCode 双 switch + 22 个默认 `false` 的模板钩子"，只有 DELETE/SK2 默认吞键，`S1_2` 空吞，`LENS_ATTACH` 一码承担 attached/detached。③ 新增 §7 "相机拨盘（滚轮）动作的映射"——给出 6 族拨盘全表与编码规律（`STATUS / +1 / +2`，`DIAL_3` 唯一反序），定论拨盘是"事件给方向、`getKeyStatus(STATUS).status` 给位置"的双通道（K13/K14），说明 `MODE_DIAL` 不除 22 的原因，列出方案 A/B 与本仓缺 `ScalarInput`/`KeyStatus` stub 的现状（K16）。④ §0 结论表扩到 K17；未验证清单增 NV-6…NV-11；检索命令增 5)…8)。原 §6/§7 顺延为 §8/§9，无外部文档引用受影响。