# Scalar API — 影像处理 / 显示 / 硬件指示器

> 源码：`external/OpenMemories-Framework/stubs/src/main/jasmin/com/sony/scalar/graphics/`、`.../widget/`、`.../hardware/avio/`、`.../hardware/indicator/`。用例：`external/PMCADemo/.../DisplayActivity.java`、`ImageActivity.java`、`LedActivity.java`。

## 1. OptimizedImage / OptimizedImageFactory — 相机原生图像对象

`graphics/OptimizedImage.j`：相机图形管线的**统一图像表示**（native 支撑，不是 android.graphics.Bitmap）。
- `getWidth() / getHeight() / getImageFormat(): int`（仅只读）。
- 由 `OptimizedImageFactory.decodeImage(String path[, Options])` 解码生成，或作为 ImageFilter/CameraSequence/JpegExporter/OptimizedImageView 的输入输出。
- `graphics/OptimizedImageFactory$Options.j` 字段：
  - `imageType`：`THUMN=1 / SCN=2 / MAIN=3`（主图/场景缩略/缩略图）；
  - `colorType`：`SRGB=1 / ADOBERGB=2`；
  - `bBasicInfo / bCamInfo / bExtCamInfo / bGpsInfo`：是否附带元数据；
  - `outContentInfo: AvindexContentInfo`：解码时顺带取回内容元数据。
- 用完没有公开 free 方法——依赖各使用方的 release/filter release 释放。

## 2. JpegExporter — OptimizedImage → JPEG

`graphics/JpegExporter.j`：
```java
JpegExporter$Options o = new Options();
o.quality = Options.EXTRAFINE;      // STANDARD=1 / FINE=2 / EXTRAFINE=3
o.rotateDegree = Options.ROTATE_DEGREE_0; // 0/90/180/270

JpegExporter ex = new JpegExporter();
InputStream is = ex.encode(image, o);                       // 内存流
ex.encode(image, "/path/out.jpg", o);                       // 直接写文件
ex.encode(image, path, o, (int errCd) -> {});               // 异步+回调（ErrCd: ER_OK=0/ER_FAILED=-1/ER_INVALID_PARAM=-2）
ex.release();
```

## 3. ImageFilter 滤镜族（`graphics/imagefilter/`，10 类）

基类 `ImageFilter`（管道语义）：
```java
Filter f = new CropImageFilter();
f.setSource(src /*, boolean copy*/);   // 或 addSource()，多源滤镜用 setSource(i, img, copy)
f.execute(): boolean;
OptimizedImage out = f.getOutput();    // 多输出滤镜用 getOutput(i)
boolean ok = f.isSupported();          // 机型能力门，先查
f.release();                           // final
```
| 滤镜 | 参数 |
|---|---|
| `CropImageFilter` | `setSrcRect(x,y,w,h)` / `setSrcRect(Rect)` |
| `ScaleImageFilter` | `setDestSize(w, h)` |
| `RotateImageFilter` | `setRotation(double)` 或 `setRotation(ROTATION_DEGREE.DEGREE_90/180/270)`；trim：`TRIM_MODE_SAME_SIZE/INSCRIBED_RECT/CIRCUMSCRIBED_RECT` |
| `ContrastPlusImageFilter` | 补偿模式 1/2/3 + `setZoomValue` + `setIsInDoor` |
| `FaceNRImageFilter` | 人脸区降噪：`NR_LEVEL_OFF/LOW/MID/HIGH/AUTO`（1..5）、`setISOValue`、`setFaceList(List)` |
| `MiniatureImageFilter` | `MINIATURE_AREA_LEFT/HCENCTER/RIGHT/UPPER/VCENCTER/LOWER`（注意 `HCENCTER` 拼写） |
| `SoftFocusImageFilter` | `EFFECT_LEVEL_1..3` |
| `RedEyeImageFilter` | 无参数 |
| `SuperResolutionImageFilter` | 无参数（超分） |
| `ImageFilter`（基类） | `getNumberOfSources/Outputs`、`clearSources` |

## 4. ImageAnalyzer — 静态图人脸分析

`graphics/ImageAnalyzer.j`：
```java
ImageAnalyzer$AnalyzedFace[] slots = new AnalyzedFace[n];
int n = analyzer.findFaces(image, slots);   // 就地填充；face 字段 → meta.FaceInfo
analyzer.release();
```

## 5. OptimizedImageView — 相机优化的显示控件

`widget/OptimizedImageView.j`（约 13 个内部类）。这是 scalar 上显示 OptimizedImage 的**专用 View**（绕过普通 GPU 合成，直通显示硬件）。用例：`PMCADemo/ImageActivity`、`ScalingBitmapView` 对照。

```java
OptimizedImageView v = new OptimizedImageView(context);
v.setOptimizedImage(img);
v.setScale(float[, BoundType]);  v.setTranslate(Point[, TranslationType]);  v.translate(dx[,dy]);
v.setRotationAngle(int); v.rotateAngle(int);  v.setPivot(Point);  v.setDisplayPosition(Point[, PositionType]);
v.setDisplayType(DisplayType.XXX);  v.setRedrawMode(RedrawMode.XXX);  v.redraw();
LayoutInfo li = v.getLayoutInfo();   // {imageSize, drawSize, viewSize, clipSize, scale, translate, translateScale}
v.setOnDisplayEventListener(cb);     // onDisplay(int)
v.setOnHistogramEventListener(cb);   // onHistogram(int, Histogram{R,G,B,Y short[]})
v.setOnLayoutChangeListener(cb);
v.release();
```
- 常量：`RotationAngle.ANGLE_(PLUS|MINUS)_90/180/270`；`PixelFormatHW.HAL_PIXEL_FORMAT_YUV_OVERLAY=344`。
- 枚举（`valueOf/values`，名字需查 .j）：`BoundType / DisplayType / PositionType / RedrawMode / TranslationType`。
- `Translatability{top,bottom,left,right}` 表示当前缩放下四向还能否平移（实现平移边界）。
- 错误码 `ErrCd: ER_FAILED=-1 / ER_INVALID_PARAM=-2`。

## 6. avio.DisplayManager — 显示输出管理（framework wrapper 只碰了皮毛）

`hardware/avio/DisplayManager.j`。设备 id 常量：`DEVICE_ID_PANEL`（背屏）、`DEVICE_ID_FINDER`（EVF）、`DEVICE_ID_HDMI`、`DEVICE_ID_NONE`、`DEVICE_ID_SETTING_RELEASE`。

```java
DisplayManager dm = new DisplayManager();
String active = dm.getActiveDevice();               // 当前显示目标
dm.switchDisplayOutputTo(DEVICE_ID_FINDER);         // 切换输出目标
DisplayManager$DeviceStatus[] st = dm.getAllDevicesStatus();
// DeviceStatus{id, active(bool), format, viewPattern, ntpal, qfhdFormatSupported}
DisplayManager$DeviceInfo di = dm.getDeviceInfo(id); // {res_w, res_h, aspect: ASPECT_RATIO_3_2/4_3/16_9/5_3/11_9}
dm.getDisplayedVideoRect(): VideoRect{pxLeft, pxTop, pxRight, pxBottom};
```
其它能力：
- 事件：`setDisplayStatusListener`（`EVENT_SWITCH_DEVICE=4096 / EVENT_DETACH_DEVICE=8448 / EVENT_ATTACH_DEVICE=8192 / EVENT_CHANGE_VIEW_PATTERN=16384 / EVENT_HDMI_FORMAT=12288 / EVENT_START|STOP_QFHD_FORMAT_OUTPUT`）+ `releaseDisplayStatusListener()`；另有 layout / OSD / orientation-roll listener。
- 竖拍：`VIEW_PATTERN_*` 共 6 个值（0=NORMAL、2=180、3=自拍翻转、1/4/5 为对应的 OSD 变体，另有 `VIEW_PATTERN_INVALID=-1`；常量全名见 stub `DisplayManager.j`）；省电：`setSavingBatteryMode(SAVING_BATTERY_ON/OFF)`；OLED 防烧屏：`BURN_IN_OLED_*`；亮度控制：`SCREEN_GAIN_CONTROL_*`。
- OSD 输出：`setOSDOutput(String device, OSD_OUTPUT_ON/OFF)`；TC/UB 图形层：`setTcUbOutput(int bitmask TCUB_GRAPHIC_OUTPUT_EVF/PANEL/LINEOUT)`、`visibleTcUb(Point[, int])/invisibleTcUb()`。
- HDMI：`HDMI_FMT_D1..D5 / HDMI_FMT_QFHD`、`startQfhdFormatOutput()/stopQfhdFormatOutput()`、`SIGNAL_NTSC/PAL`。
- `finish()` 结束（wrapper 调的是这个，非 release）。

## 7. Cec — HDMI-CEC

`hardware/avio/Cec.j`：仅 `Cec.issueMessage(Cec.ONETOUCH_PLAY /* =1 */)` —— 一键播放（HDMI one-touch play）。

## 8. indicator — LED 与副 LCD

### Light（`hardware/indicator/Light.j`）
```java
Light.initialize();               // native，静态初始化
Light.setState(Light.LID_WIFI, true);            // 点亮
Light.setState(Light.LID_CHARGE, false, Light.PTN_SLOW);  // 带闪烁模式
Light.release();
```
- LED id（`LID_*`）：`POWER / CHARGE / BATT_REMAIN(+_FBS/_REAR) / CAUTION / LIVE / REC / STILL(_REC) / MOVIE_REC(+变体) / SELF_TIMER / STROBE / WIFI / LENS_UPDATE / USER_UPDATE / MEDIA_REMAIN(+变体) / MEDIA_ACCS_MMC0..2/_MS/_SATA / MEDIA_WILL_ACCS_*`。
- 闪烁模式（`PTN_*`）：`PTN_ON / PTN_OFF / PTN_FAST / PTN_MIDDLE / PTN_SLOW / PTN_FRONT_08/10/20/32 / PTN_ON_MID_DSLR / PTN_FAST_MID_DSLR`。
- 用例：`PMCADemo/LedActivity.java`。

### SubLCD（`hardware/indicator/SubLCD.j`）
低功耗副屏（段码+文字），静态 API 同款 `initialize()/release()`：
```java
SubLCD.setState(SubLCD$Sub.X, Parameter, boolean[, pattern]);
SubLCD.setState(List<Parameter>);      // 批量
SubLCD.setAllSegmentState(boolean);
SubLCD.setString(String, boolean, String, String);
SubLCD.getStringLength(String): int;   // 段码可显示长度
```
参数类 `Parameter(String, Z)` / `Parameter(String, String, Z, String, String)`；`SubLCD$TopSurface / IconParameter / TextParameter` 提供分区与图标/文本参数。PTN 常量与 Light 相同。

## 9. AvindexGraphics — 快速缩略图

`graphics/AvindexGraphics.j`：仅 `static byte[] getScreenNail(String filePath)` —— 直接从文件提取相机内部记录的 screennail JPEG（比 ContentProvider 路径更直接）。

---

## Change History

- 2026-12-07: 首次创建。签名级调研 OptimizedImage/JpegExporter/10 种 ImageFilter/ImageAnalyzer/OptimizedImageView/avio.DisplayManager/Cec/indicator(Light,SubLCD)/AvindexGraphics。
