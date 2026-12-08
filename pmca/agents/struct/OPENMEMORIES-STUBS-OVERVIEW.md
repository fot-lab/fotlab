# OpenMemories — Sony Scalar API 全景总览（stubs 调研）

> 结论先行：`external/OpenMemories-Framework/README.md` 里的 4 个 wrapper（DeviceInfo / DateTime / DisplayManager / MediaManager）**只是冰山一角**。`stubs` 模块以 Jasmin 汇编（`.j` 文件）形式覆盖了完整的 Sony Scalar 私有 API 面 —— 共 **322 个类文件、约 200+ 顶层类**，横跨拍摄控制、影像处理、媒体播放/录制、内容数据库、系统设置、电源/GPS/NFC、Wi-Fi Direct/WPS、LED/副 LCD、CEC 等。framework 只封装了其中一小部分常用功能。

- stubs 源码：`external/OpenMemories-Framework/stubs/src/main/jasmin/`（Jasmin 汇编，`.j`）
- framework 源码：`external/OpenMemories-Framework/framework/src/main/java/com/github/ma1co/openmemories/framework/`
- 实战用例：`external/PMCADemo/app/src/main/java/com/github/ma1co/pmcademo/app/`（CameraActivity / PlaybackActivity / LedActivity / PropertyActivity / TimeActivity / KeyEventActivity / WifiActivity / WifiDirectActivity / WifiSettingActivity）

---

## 1. stubs 是什么、怎么工作

- 每个 `.j` 文件是一段 **Jasmin 汇编**，声明一个 Sony 相机固件中真实存在的类（`com.sony.scalar.*`、`com.sony.wifi.*`、`android.app.*` 私有扩展）的**方法签名**，方法体为空/桩。构建时由 jasmin 编译成 `.class` 打进 stubs.jar，以 `provided` 依赖参与编译（见 `stubs/build.gradle`）。
- 运行期 app 跑在相机上时，Android 类加载器解析到的是**固件里的真实实现**；stub 只是让编译器认得这些类。
- 这意味着：① 文档只能从签名+常量反推用法；② **任何类/方法在具体机型上可能不存在或行为不同**，运行前应探测（try/catch NoClassDefFoundError、用 `ScalarProperties` 查能力）。
- framework 的 wrapper 模式：每个 wrapper 提供 dummy 实现（可在任意 Android 设备/模拟器上跑）+ 相机上的真实实现（桥接到 scalar 类）。4 个 wrapper 见下表，其余领域**必须直接用 stubs**。

## 2. framework 4 个 wrapper 与 stubs 全集的对照

| Wrapper（framework） | 封装的 scalar API | stubs 里对应的完整能力 |
|---|---|---|
| `DeviceInfo` | `ScalarProperties`（型号/序列号/固件/类别） | ScalarProperties 有 273 个常量键，wrapper 只读少数几个 |
| `DateTime` | `TimeUtil` / `PlainCalendar` | TimeUtil 还支持 `setCurrentTime`（改相机时钟） |
| `DisplayManager` | `com.sony.scalar.hardware.avio.DisplayManager` | wrapper 只读 active display 尺寸；stub 还有 HDMI/OSD/竖拍/省电/CEC/QFHD 输出等几十个方法 |
| `MediaManager` | `AvindexStore$Images` + `AvindexContentInfo` | AvindexStore 还有 Files/Video/MediaColumns、缩略图、删除/GPS/旋转、媒体加载等大量能力 |

## 3. 完整包地图（顶层类按领域分类）

分类调研文档（同目录）：

- [`PMCADEMO-API-INVENTORY.md`](PMCADEMO-API-INVENTORY.md) —— **PMCADemo 实际用过的组件逐条清单**：区分 🅐OpenMemories wrapper / 🅑直接调 stub / 🅒直接调 Android / 🅓Sony 协议字符串，每条附文件行号证据

| 文档 | 领域 | 核心类 |
|---|---|---|
| [OPENMEMORIES-API-CAMERA-HARDWARE.md](OPENMEMORIES-API-CAMERA-HARDWARE.md) | 拍摄/传感器/DSP | `CameraEx`、`CameraSequence`、`DSP`、`DeviceBuffer`/`DeviceMemory`、`YUVPlaneExtractor`、`MemoryMapConfig` |
| [OPENMEMORIES-API-GRAPHICS-DISPLAY.md](OPENMEMORIES-API-GRAPHICS-DISPLAY.md) | 影像处理/显示 | `OptimizedImage(Factory)`、`JpegExporter`、`imagefilter.*`（9 种滤镜）、`ImageAnalyzer`、`OptimizedImageView`、`avio.DisplayManager`、`Cec`、`indicator.Light`/`SubLCD`、`AvindexGraphics` |
| [OPENMEMORIES-API-MEDIA-AVINDEX.md](OPENMEMORIES-API-MEDIA-AVINDEX.md) | 媒体/内容库 | `MediaPlayer`、`MediaRecorder`、`AudioRecord`/`AudioTrack`/`AudioManager`、`HighlightMovieMaker`、`AvindexStore`（内容数据库 ContentProvider）、`AvindexContentInfo`、`MediaInfo` |
| [OPENMEMORIES-AVINDEX-RAW-PAYLOAD.md](OPENMEMORIES-AVINDEX-RAW-PAYLOAD.md) | 媒体/内容库（专题） | avindex 三个边界：缩略图是否受载体格式限制、目录可见性、RAW 载荷访问（无 `getRawImage`，只能走 `_data`） |
| [OPENMEMORIES-API-SYSTEM-SETTINGS.md](OPENMEMORIES-API-SYSTEM-SETTINGS.md) | 系统/设置/外设 | `ScalarProperties`、`ScalarInput`/`KeyStatus`、`TimeUtil`、`didep.*`（Power/Gps/Nfc/Bluetooth/Media 格式化/Settings/Status 抑制/Temperature/Caution 提示/Gpelibrary/ScalarSystemManager/Kikilog）、`android.app` 私有管理器、SSDP |
| [OPENMEMORIES-API-WIFI.md](OPENMEMORIES-API-WIFI.md) | 网络 | `wifi.direct.DirectManager`/`DirectDevice`/`DirectConfiguration`/`DirectError`、`wifi.p2p.WifiP2pExtManager`、`wifi.wps.WpsManager`/`Credential`、`android.app.WifiSettingManager` |

## 4. 通用使用纪律（从签名与 demo 反推）

1. **生命周期对称**：几乎所有 native-backed 类都有 `release()`（CameraEx / CameraSequence / DSP / DeviceBuffer / JpegExporter / MediaPlayer / DisplayManager / Gps / Power / Temperature / Status …）。`release()` 后再调用即未定义行为；fragment/Activity 退出时必须释放。
2. **Listener 注册同样有 `releaseXxxListener()` 配对**（DisplayManager、Gps、Bluetooth、Nfc 等），防泄漏到 native 层。
3. **相机外设监听器是 `final setXxx`**（CameraEx 里大量 `public final setXxxListener`）——签名上暗示由固件在固定时机回调，替换语义与普通 setter 不同，覆盖前先置 null。
4. **常量即协议**：scalar API 的大量取值是字符串常量（如 `ParametersModifier.COLOR_MODE_VIVID = "vivid"`、`SCENE_MODE_SUPERIOR_AUTO = "superior_auto"`），务必引用 stubs 里的常量而不是手写字符串（拼写错 = 静默无效）。
5. **兼容性探测**：`CameraEx.hasSupportedParameters()` / `getSupportedParameters()` / `withSupportedParameters(boolean)`、`ImageFilter.isSupported()`、`HighlightMovieMaker.isSupportedAudioMixRate()` 等是官方给出的能力门。
6. **"开机就绪"时机**：系统服务（AvindexStore、WifiSettingManager 等）依赖固件系统就绪，可用 `ScalarSystemManager.registerSystemReadyObserver()` / `isSystemReady()` 排查启动过早导致的调用失败。
7. **拼写怪癖**：stub 里存在官方拼写错误的两套方法（`createGammmaTable`/`createGammaTable`、`getExtendedGammmaTable`、`setendingMovie`/`setEndingMovie`、`FLEXIBLE_SPOT_SIZE_M = "midium"`、`LENS_CORRECTION_DISTOTION`）——两套都注册了，但字符串常量必须与固件约定完全一致。

## 5. 模块依赖

```gradle
dependencies {
    compile 'com.github.ma1co.OpenMemories-Framework:framework:-SNAPSHOT' // wrapper + dummy
    provided 'com.github.ma1co.OpenMemories-Framework:stubs:-SNAPSHOT'    // 直接用 scalar API 时需要
}
```
本仓内联使用方式见 `external/OpenMemories-Framework/stubs/build.gradle` 与 `pmca/` 构建链（[pmca/agents/action/BUILD.md](../action/BUILD.md)）。

---

## Change History

- 2026-12-07: 首次创建。基于对 `stubs` 322 个 `.j` 文件全量签名提取（`tmp/stubs_api_dump.txt`）的调研，梳理 stubs vs framework wrapper 的覆盖差与分类索引。
- 2026-12-08: 新增同目录 [`PMCADEMO-API-INVENTORY.md`](PMCADEMO-API-INVENTORY.md) 并在 §3 置顶引用 —— 该表回答的是另一个问题：PMCADemo 到底调用过哪些组件、各自属于 wrapper / stub / Android 哪一层，每条附文件行号。本文件继续只负责"stubs 覆盖了什么"。
- 2026-12-08: §3 分类表新增 [`OPENMEMORIES-AVINDEX-RAW-PAYLOAD.md`](OPENMEMORIES-AVINDEX-RAW-PAYLOAD.md) —— avindex 专题（缩略图格式约束 / 目录可见性 / RAW 载荷访问）。
