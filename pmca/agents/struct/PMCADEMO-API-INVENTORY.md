# PMCADemo 实际使用过的 API 清单（逐条证据）

> 目的：把 PMCADemo 真正调用过的组件**逐个列出来并标注证据行号**，同时区分它到底是
> **① OpenMemories 的二次封装（wrapper）**、**② 直接调 Sony stub**、还是 **③ 直接调 Android/JDK 公共 API**。
>
> 这不是"PMCA 支持的 API 清单"，而是"**有真机使用先例的 API 清单**"。没出现在这里的 API 不代表不可用，只代表没有先例（见 §六 负证据）。
>
> **扫描范围**（`external/PMCADemo/app/src/main/`）：
> - `java/` 全部 25 个 `.java`（含 `import` 与实现体）
> - `AndroidManifest.xml`（组件声明 + 权限）
> - `res/layout/` 6 个布局 + `res/values/strings.xml`
> - 交叉核对 `external/OpenMemories-Framework/framework/` 的 5 个 wrapper 源码
>
> **证据级别**：本表全部为 `📄 已读源码`。凡涉及"运行时是否成功"，另标 `❔ 未验证`。

---

## 分类图例

| 标记 | 含义 | 编译期来源 | 运行期来源 |
|---|---|---|---|
| **🅐 wrapper** | `com.github.ma1co.openmemories.framework.*`，OpenMemories 在 stub 之上做的封装 | `framework` 模块（普通 Java 库，打进 APK） | 库代码本身 + 内部转调 stub |
| **🅑 stub** | `com.sony.*`，直接调用，无封装 | `stubs`（`provided`，签名only） | **相机固件**（本仓不在 APK 内） |
| **🅒 android** | `android.*` / `java.*` 公共 API | `android.jar` @ `compileSdk` | **相机自带的 Android 框架** |
| **🅓 protocol** | 只是字符串（广播 action / extra key / 组件名），不涉及类 | 字符串常量 | 由固件里的系统服务/App 响应 |

> 关键区分：🅐 虽然是我们可见的普通 Java 源码，但它**内部一定转调 🅑**；🅒 完全不经过 Sony 层。
> 所以"PMCADemo 用了某个控件"只证明 🅒 可用，**不能**证明 Sony 层任何东西；反之亦然。

---

## 一、🅐 OpenMemories wrapper（5 个，全部有 PMCADemo 使用证据）

| wrapper | PMCADemo 证据（文件:行） | 用到的成员 | wrapper 内部落到 |
|---|---|---|---|
| `framework.DeviceInfo` | `BaseActivity.java:7`（import）、`:214-216`（`getDeviceInfo()`）；`PropertyActivity.java:28-39` 连续 12 次调用 | `isCamera / getBrand / getModel / getCategory / getProductCode / getSerialNumber / getFirmwareVersion / getHardwareVersion / getApiVersion / getAndroidVersion / getAndroidSdkVersion / getAndroidIncrementalVersion` | `📄` `DeviceInfo.java:5,23-77` → `com.sony.scalar.sysutil.ScalarProperties` |
| `framework.DateTime` | `BaseActivity.java:6,:218-220`；`TimeActivity.java:47` `getDateTime().getCurrentTime()` | `getCurrentTime()` | `📄` `DateTime.java:3-5,26-33` → `TimeUtil.getCurrentCalendar/getCurrentTimeZone` + `PlainCalendar` + `PlainTimeZone` |
| `framework.DisplayManager` | `BaseActivity.java:8,:11`（`implements DisplayManager.Listener`）、`:21-22`（`create`/`addListener`）、`:35`（`release`）、`:184-186`（回调）、`:196-198`（`setColorDepth`）；`DisplayActivity.java:35-37,49-50`；`ScalingBitmapView.java:45-48` | `create / addListener / release / setColorDepth / ColorDepth / Display / getActiveDisplay / setActiveDisplay / getDisplayInfo / getFrameBufferInfo / getActiveDisplayInfo` | `📄` `DisplayManager.java:8,25-56` → `com.sony.scalar.hardware.avio.DisplayManager` + `Gpelibrary.GS_FRAMEBUFFER_TYPE` |
| `framework.MediaManager` | `PlaybackActivity.java:15,:29-30`（`create`/`queryNewestImages`）、`:35`（`getImageInfo`）、`:58`（`getImageId`）；`ImageActivity.java:7,:20-21` | `create / queryNewestImages / getImageInfo / getImageId` | `📄` `MediaManager.java:7,21` → `com.sony.scalar.provider.AvindexStore.Images.Media`（ContentProvider） |
| `framework.ImageInfo` | `PlaybackActivity.java:14,:35-44`；`ImageActivity.java:6,:21-22` | `getFolder / getFilename / getDate / getWidth / getHeight / getFocalLength / getAperture / getExposureTime / getIso / getOrientation / getThumbnail / getPreviewImage` | `📄` `ImageInfo.java:10-12,31-44` → `com.sony.scalar.media.AvindexContentInfo` + `AvindexGraphics` |

**wrapper 的自动选路**（重要，`📄` `DeviceInfo.java:91-98`）：

```java
isCamera = "sony".equals(Build.BRAND) && "ScalarA".equals(Build.MODEL) && "dslr-diadem".equals(Build.DEVICE);
instance = isCamera ? new CameraDeviceInfo() : new DeviceInfo();
```

- 也就是说：**import 了 wrapper ≠ 一定跑 Sony 实现**，取决于 `Build.BRAND/MODEL/DEVICE`。
- `DateTime`（`DateTime.java:39`）、`MediaManager`（`MediaManager.java:38-43`）走同一个 `isCamera` 门。
- ILCE-7 的 `Build.MODEL` 是否为 `ScalarA`：`📄` PMCADemo 自己的常量即 `ScalarA`；`❔` 本机真机未打印 `Build.MODEL` 核对（可用 `getprop ro.product.model` 一次确认）。

**副作用价值**：`DateTime.java:16-18` 的注释写明 "The system time cannot be used, as it is not set correctly" —— 这是 `📄` 的一手说明：**相机上的 `System.currentTimeMillis()` 不可信，时间必须走 `TimeUtil`**。本仓若用 `java.util.Date` 生成 PTP 时间戳，需要留意这一点。

---

## 二、🅑 直接调用 Sony stub（5 个类，无 wrapper）

| stub 类 | PMCADemo 证据（文件:行） | 用到的成员 |
|---|---|---|
| `com.sony.scalar.sysutil.ScalarInput` | `BaseActivity.java:9`（import）；`:41-86`（`onKeyDown` switch，约 20 个 `ISV_*` 常量）；`:91-136`（`onKeyUp`）；`:139-141`（`getKeyStatus(key).status`） | `ISV_KEY_UP/DOWN/LEFT/RIGHT/ENTER/FN/AEL/MENU/SK1/S2/PLAY/STASTOP/CUSTOM1/DELETE/SK2/LENS_ATTACH/MODE_DIAL`、`ISV_KEY_S1_1/S1_2`、`ISV_DIAL_1/2_CLOCKWISE/COUNTERCW`、`ISV_DIAL_1/2_STATUS`、`getKeyStatus()` |
| `com.sony.scalar.hardware.CameraEx` | `CameraActivity.java:6,:27`（`open(0, null)`）、`:34`（`release()`）、`:42-43`（`getNormalCamera().setPreviewDisplay/startPreview`）、`:55`（`autoFocus`）、`:61`（`cancelAutoFocus`）、`:67`（`takePicture`）、`:73`（`cancelTakePicture`） | `open / release / getNormalCamera / autoFocus / cancelAutoFocus / takePicture / cancelTakePicture` |
| `com.sony.scalar.hardware.indicator.Light` | `LedActivity.java:3,:6-7`（`LID_SELF_TIMER`/`LID_MEDIA_ACCS_MMC0`）、`:9-15`（`PTN_OFF/SLOW/MIDDLE/FAST/ON`）、`:21-22,28,34,40`（`setState` 三处重载） | `LID_*`、`PTN_*`、`setState(String,boolean)`、`setState(String,boolean,String)` |
| `com.sony.wifi.direct.DirectManager` | `WifiDirectActivity.java:11`；`:38`（`getSystemService(DirectManager.WIFI_DIRECT_SERVICE)`）；`:89-93`（5 个 action 注册）；`:50,:57,:71,:78`（`EXTRA_*`）；`:95,:111`（`setDirectEnabled`）；`:141`（`getConfigurations`）；`:146`（`startGo(networkId)`）；`:130,:133`（`DIRECT_STATE_*`） | `WIFI_DIRECT_SERVICE`、`DIRECT_STATE_CHANGED_ACTION`、`GROUP_CREATE_SUCCESS/FAILURE_ACTION`、`STA_CONNECTED/DISCONNECTED_ACTION`、`EXTRA_DIRECT_STATE`、`EXTRA_DIRECT_CONFIG`、`EXTRA_STA_ADDR`、`setDirectEnabled`、`getConfigurations`、`startGo` |
| `com.sony.wifi.direct.DirectConfiguration` | `WifiDirectActivity.java:10`；`:57`（`(DirectConfiguration) getParcelableExtra(...)` 强转）；`:141`（`List<DirectConfiguration>`）；`:146`（`getNetworkId()`）；`:152-153`（`getSsid()` / `getPreSharedKey()`） | `getNetworkId / getSsid / getPreSharedKey`，且**必须实现 `Parcelable`**（因为走 `getParcelableExtra`） |

**两条容易忽略的结论**：

1. `DirectManager` 是**通过 `getSystemService("wifi-direct")` 拿到的**（`WifiDirectActivity.java:38`）—— 说明固件把 DirectManager 注册成了 Android 系统服务，不是 `new` 出来的。
2. `DirectConfiguration` 走 `getParcelableExtra`（`:57`）—— 说明真类 `implements android.os.Parcelable`（📄 upstream `DirectConfiguration.j:3`）。本仓 stub 曾经省略了这一接口，现已按上游修正：`implements Parcelable` + `CREATOR` + `describeContents/writeToParcel`，并补全上游的 8 个 getter、`toString()` 与 4 个内嵌常量类（`OperatingMode/GroupCapability/DeviceCapability/ConfigurationMethod`），见 `pmca/src/sony-stub/java/com/sony/wifi/direct/DirectConfiguration.java`。Parcel 的**字段布局**上游 .j 未给出，`writeToParcel` 为 no-op 并在文件头标注 `❔ 未验证`——真机上加载的是 boot classpath 里的真类（parent-first 委派），stub 方法体不会执行。

---

## 三、🅓 Sony / 私有协议字符串（不是类，但同一协议面）

这些字符串是本项目**直接照抄过来**的部分，必须与固件完全一致，因此单独列出。

| 字符串 | 类型 | PMCADemo 证据 | 说明 |
|---|---|---|---|
| `com.android.server.DAConnectionManagerService.apo` | 广播 action | `BaseActivity.java:191-193` | 载荷 `apo_info` = `APO/NORMAL`（自动关机开）或 `APO/NO`（关） |
| `com.android.server.DAConnectionManagerService.AppInfoReceive` | 广播 action | `BaseActivity.java:201-207` | 载荷 `package_name` + `class_name`；`BaseActivity.onResume` 里发 |
| `com.android.server.DAConnectionManagerService.ExitCompleted` | 广播 action | `AndroidManifest.xml`（`ExitCompletedReceiver` 的 intent-filter） | App 退出流程完成后由系统发出，PMCADemo 收到即 `Process.killProcess(myPid())` |
| `com.android.server.DAConnectionManagerService.BootCompleted` | 广播 action | `AndroidManifest.xml`（`BootCompletedReceiver`） | 只写日志 |
| `com.sony.scalar.dlsys.scalarainstaller.ResultCode` | Intent extra key | `InstallActivity.java:89` | 安装器返回码 |
| `com.sony.scalar.app.wifisettings.WifiSettings` | Activity action（隐式启动） | `WifiSettingActivity.java:22` | 拉起 Sony 自己的 Wi-Fi 设置界面 |
| `ANDROID.INTENT.CATEGORY.DEFAULT` | category | `AndroidManifest.xml`（两个 receiver） | **注意是全大写的怪写法**，照抄自 PMCADemo，不要"修正"成 `android.intent.category.DEFAULT` |
| `data/local/tmp/<pkg>/app.1.spk` | 文件路径 | `InstallActivity.java:47` | 安装中转目录（`/data/local/tmp` 可写） |

> `📄` 这部分有一个对死机问题很有用的推论：`BaseActivity.onResume`（`:17-26`）本身就会给 `DAConnectionManagerService` 发 `AppInfoReceive`。**说明 App↔DAConnectionManagerService 的握手是 App 主动发广播，不需要 Service 组件。** 这与"删掉 Service 后不再崩"不矛盾，反而支持"崩溃来自 Service 组件声明本身，而不是握手缺失"这一假设（仍属 `❔`）。

---

## 四、🅒 Android / JDK 公共 API

### 4.1 `android.*`

| API | PMCADemo 证据（文件:行） | 用途 |
|---|---|---|
| `android.app.Activity` | `BaseActivity.java:3,11`（`extends Activity`）；`MainActivity.java:3` | 所有界面的基类 |
| `android.content.Context` | `WifiActivity.java:34`（`getSystemService` 强转）；`PlaybackActivity.java:32`（`ResourceCursorAdapter` 构造参数）；`WifiDirectActivity.java:37-38` | 上下文 |
| `android.content.Intent` | `BaseActivity.java:4,190,201`；`MainActivity.java:4,73`；`WifiSettingActivity.java:22`；`InstallActivity.java:82` | 页面跳转、隐式启动、发广播 |
| `android.content.BroadcastReceiver` | `WifiActivity.java:36,43,50`；`WifiDirectActivity.java:40,47,54,61,68,75`；`ExitCompletedReceiver.java:7` | 监听 WiFi / Direct 状态与退出事件 |
| `android.content.IntentFilter` | `WifiActivity.java:63-65`；`WifiDirectActivity.java:88-93` | 注册接收器 |
| `android.os.Bundle` | `CameraActivity.java:3,15`；其余每个 Activity 的 `onCreate` | Activity 生命周期入参 |
| `android.os.Environment` | `Logger.java:3,9`；`InstallActivity.java:6,53` | 取外部存储根目录 |
| `android.os.Process` | `ExitCompletedReceiver.java:14` | `killProcess(myPid())` 自杀以释放 WebView |
| `android.view.KeyEvent` | `BaseActivity.java:5,40,90`；`KeyEventActivity.java:4`；`WebView.java:5` | 物理键；`event.getScanCode()` 才是相机键值入口 |
| `android.view.View` | `PlaybackActivity.java:9,34`；`MainActivity.java:6`；`ListAdapter.java:5` | 通用视图 |
| `android.view.ViewGroup` | `ListAdapter.java:6,21` | Adapter 的 parent 参数 |
| `android.view.LayoutInflater` | `ListAdapter.java:4,22` | 行布局 inflate |
| `android.view.SurfaceView` | `CameraActivity.java:4,19` | 取景预览 |
| `android.view.SurfaceHolder` | `CameraActivity.java:4,10,20-21,28,36` | `SURFACE_TYPE_PUSH_BUFFERS` + 预览回调 |
| `android.widget.TextView` | `WifiActivity.java:13,18,31`；`DisplayActivity.java:5,17,24`；`TimeActivity.java:4,12,20`；`KeyEventActivity.java:5,15`；`ListAdapter.java:8,26-27` | 文本输出；两行列表项 |
| `android.widget.ListView` | `MainActivity.java:8,65`；`PropertyActivity.java:4,47`；`PlaybackActivity.java:11,27`；`InstallActivity.java:9,44`；`list.xml`（`<ListView>`） | 主菜单与列表 |
| `android.widget.ArrayAdapter` | `ListAdapter.java:7,10`（`extends ArrayAdapter<T>`） | 菜单列表适配器 |
| `android.widget.ResourceCursorAdapter` | `PlaybackActivity.java:12,32` | 相册列表（配合 `Cursor`） |
| `android.widget.AdapterView` | `MainActivity.java:7,13`（`implements AdapterView.OnItemClickListener`）；`PlaybackActivity.java:10,19`；`InstallActivity.java:8,18` | 点击回调 |
| `android.widget.ImageView` | `ScalingBitmapView.java:7,10`（`extends ImageView`） | 图片显示基类 |
| `android.widget.Toast` | `InstallActivity.java:10,90` | 安装结果提示 |
| `android.webkit.WebView` | `WebView.java:7`（`extends android.webkit.WebView`） | 内嵌浏览器（Wi-Fi 页取景用） |
| `android.database.Cursor` | `PlaybackActivity.java:5,30,57` | ContentProvider 查询结果 |
| `android.net.Uri` | `InstallActivity.java:4,83`（`Uri.fromFile`） | 交给 PackageInstaller |
| `android.graphics.Bitmap` / `BitmapFactory` | `ImageActivity.java:3-4,22`（`decodeStream`）；`PlaybackActivity.java:6-7,44` | 缩略图/预览图解码 |
| `android.graphics.Matrix` | `BitmapUtil.java:4,11-13`（`postRotate` + `createBitmap`） | EXIF 方向纠正 |
| `android.graphics.drawable.BitmapDrawable` | `ScalingBitmapView.java:5,11`（`extends BitmapDrawable`） | 自定义 `getIntrinsicWidth` 做宽高比拉伸 |
| `android.graphics.Point` | `DisplayActivity.java:3,54,72` | 屏幕宽高比 |
| `android.media.ExifInterface` | `BitmapUtil.java:5,20-24` | 读 `ORIENTATION_ROTATE_*` 常量 |
| `android.text.format.Formatter` | `WifiActivity.java:12,132`（`formatIpAddress`） | int IP → 点分十进制 |
| `android.util.AttributeSet` | `ScalingBitmapView.java:6,27`；`WebView.java:4,8` | 自定义 View 的 XML 构造 |
| **`android.R.layout.simple_list_item_2`** / **`android.R.id.text1,text2`** | `ListAdapter.java:24-25`；`PlaybackActivity.java:46-47` | **平台自带资源**，只有设备框架能解析 |
| `Activity.runOnUiThread(Runnable)` | `TimeActivity.java:30` | 定时器回主线程刷新 |

### 4.2 `java.*`

| API | PMCADemo 证据（文件:行） | 用途 |
|---|---|---|
| `java.io.File` | `Logger.java:8-9`；`InstallActivity.java:12,20,47,65,75-79` | 文件枚举、属性、路径 |
| `java.io.FileInputStream` / `FileOutputStream` | `InstallActivity.java:13-14,100-101` | 拷贝 spk |
| `java.io.FileWriter` | `Logger.java:15`（匿名于 `BufferedWriter`） | 追加写日志 |
| `java.io.IOException` | `InstallActivity.java:15,80`；`WifiActivity.java:15,69`；`Logger.java:19`；`CameraActivity.java:8,44` | 异常处理 |
| `java.io.PrintWriter` / `StringWriter` | `MainActivity.java:10-11,55-56` | 未捕获异常堆栈转字符串 |
| `java.text.SimpleDateFormat` | `TimeActivity.java:6,48`；`PlaybackActivity.java:17,38` | 时间格式化 |
| `java.util.ArrayList` | `AppNotificationManager.java:3,16`；`InstallActivity.java:16,63` | 集合 |
| `java.util.Arrays` | `DisplayActivity.java:8,35`（`Arrays.asList(...).indexOf`） | 数组转 List |
| `java.util.Calendar` | `TimeActivity.java:7,47-49`（含 `getTimeZone().getRawOffset()`） | 时间 |
| `java.util.List` | `WifiDirectActivity.java:14,141` | `getConfigurations()` 返回类型 |
| `java.util.Timer` / `TimerTask` | `TimeActivity.java:8-9,21,27-37` | 100ms 刷新时钟 |

> `java.util.concurrent.*`（`AtomicBoolean`、`LinkedBlockingQueue`）**PMCADemo 零使用** —— `TimeActivity` 用的是 `java.util.Timer`，不是 `ScheduledExecutorService`。本仓 `PtpIpServer` 依赖这两者，仍属 `❔ 未验证`。

---

## 五、平台侧组件与权限（manifest）

**组件**（`AndroidManifest.xml`）：

- 2 个 `BroadcastReceiver`：`ExitCompletedReceiver`、`BootCompletedReceiver`
- 13 个 `Activity`：`MainActivity`（LAUNCHER，菜单）+ 11 个菜单项（KeyEvent / Property / Wifi / WifiSetting / WifiDirect / Time / Camera / Display / Led / Playback / Install）+ `ImageActivity`（不进菜单，由 Playback 跳转）
- **0 个 `Service`**、0 个 `ContentProvider`、0 个 `Activity` 之外的可执行组件

**权限**（`AndroidManifest.xml`，5 条，全部是安装期授予）：

| 权限 | 对应 PMCADemo 用法 |
|---|---|
| `android.permission.ACCESS_WIFI_STATE` | `WifiActivity` / `WifiDirectActivity` 读 WiFi 状态 |
| `android.permission.CHANGE_WIFI_STATE` | `setWifiEnabled(true/false)`（`WifiActivity.java:66,79` 等） |
| `android.permission.INTERNET` | `HttpServer`（NanoHTTPD）监听 8080 |
| `android.permission.CAMERA` | `CameraEx.open` |
| `android.permission.WRITE_EXTERNAL_STORAGE` | `Logger` 写 `/sdcard/PMCADEMO/LOG.TXT`、`InstallActivity` 读 spk |

---

## 六、负证据：PMCADemo 明确没用过的（≠ 不可用）

| 组件 | PMCADemo 使用 | 说明 |
|---|---|---|
| `android.app.Service` / `Binder` / `IBinder` / `ServiceConnection` | ❌ 零使用 | 全局 `import` 扫描无命中，manifest 无 `<service>`。**这是本仓唯一有真机反证的禁区**（`✅` 声明即崩） |
| `Notification` / `NotificationManager` / `startForeground` | ❌ 零使用 | PMCADemo 的"保持显示"走 `framework.DisplayManager` wrapper + APO 广播（`BaseActivity.java:24,188-198`） |
| `com.sony.jp.androidsystemstateservice.AndroidSystemStateService` | ❌ **零使用** | `📄` 全量搜索 PMCADemo 无任何命中 —— BaseActivity 用的是 framework `DisplayManager` wrapper（`BaseActivity.java:8,21,35,196-198`）。**本仓自己在用**：`MainActivity.java:194-243` 构造 + `resume()`/`suspend()`，`✅` ILCE-7 上不崩（但返回值的语义 `❔` 未验证）。注意：这不是"PMCADemo 先例"，只是"本仓真机跑通" |
| `ScrollView` / `Button` / `EditText` / `ProgressBar` | ❌ 零使用 | 布局只出现 `RelativeLayout`、`ListView`、`LinearLayout`（`image_list_item.xml`）、`TextView`、`SurfaceView`、自定义 View |
| `java.util.concurrent.*` | ❌ 零使用 | 见 §4.2 |
| `android.provider.MediaStore` | ❌ PMCADemo 未直接用 | 它走 `MediaManager` wrapper；`MediaStore` 只出现在 wrapper 的非相机分支（`MediaManager.java:6,31`） |

**结论提醒**：这张"没用过"表**只能当参考**。"没用过"与"不存在"是两件事——本仓曾把两者混为一谈，代价是砍掉了 `ListView`/`WifiManager` 等一批实际可用的能力（见 `pmca/agents/review/PMCA-API-COMPLIANCE.md` §九）。

---

## 七、怎么用这张表

1. **要新增一个 Android API** → 先在本表 §4 查有没有先例。有 → 可直接用（仍建议真机跑一次）；没有 → 标 `❔ 未验证`，先做最小验证再铺开。
2. **要调 Sony 能力** → 先看 §1 有没有 wrapper。有 wrapper 优先用 wrapper（它已经在非相机设备上做了降级，便于本地调试）；wrapper 没覆盖的再看 §2 直接调 stub。
3. **要写广播/隐式 Intent** → §3 的字符串必须逐字照抄，包括 `ANDROID.INTENT.CATEGORY.DEFAULT` 的大写怪癖。
4. **判断"设备上有没有"** → 永远不要用本表反推。本表只回答"有没有人跑通过"。

---

## Change History

- 2026-12-08: 首次创建。全量扫描 `external/PMCADemo`（25 个 Java 文件 + manifest + 6 个布局）与 `external/OpenMemories-Framework/framework`（5 个 wrapper 源码），逐条标注文件行号。按 🅐wrapper / 🅑stub / 🅒android / 🅓protocol 四类归档，另附 manifest 组件权限、负证据表、使用规则。此前散落在 `PMCA-API-COMPLIANCE.md` 各处的"PMCADemo 零使用"断言，以本表为准。
- 2026-12-08: §二 结论 2 改写。`DirectConfiguration` 的 Parcelable 不再是"我们省略了"的口径：本仓 stub 已按上游 `DirectConfiguration.j` 补齐 `implements Parcelable`、`CREATOR`、全部 8 个 getter、`toString()` 与 4 个内嵌常量类；parcel 字段布局上游未给出，标 `❔ 未验证`。