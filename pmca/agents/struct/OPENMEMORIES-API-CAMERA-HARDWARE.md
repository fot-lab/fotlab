# Scalar API — 拍摄硬件层（CameraEx / CameraSequence / DSP）

> 源码：`external/OpenMemories-Framework/stubs/src/main/jasmin/com/sony/scalar/hardware/`。本文档覆盖拍摄控制、快门序列/RAW 数据管线、DSP 程序化处理、设备内存。

## 1. CameraEx — 相机总控（~50 内部类，最核心 API）

文件：`com/sony/scalar/hardware/CameraEx.j` + `CameraEx$*.j`（约 70 个内部类）。参考用例：`external/PMCADemo/.../CameraActivity.java`。

### 1.1 打开与参数对象

```java
CameraEx.OpenOptions opts = new CameraEx.OpenOptions();
opts.setRecordingMode(CameraEx.RECORDING_MODE_STILL); // 或 RECORDING_MODE_MOVIE / MULTI_MOVIE(_2)
opts.setMovieMode(CameraEx.MOVIE_MODE_SINGLE);        // 或 MULTI_STREAMING
opts.setPreview(true);
opts.setInheritSetting(true);
opts.setTargetMedia("...");                            // 目标存储介质
CameraEx camera = CameraEx.open(0, opts);              // 静态工厂，阻塞打开
camera.reopen(opts, openCallback);                     // 异步重开（OpenCallback.onReopened）
camera.release();                                      // 必须配对释放
```

- `getNormalCamera()` → 返回底层 `android.hardware.Camera`（兼容桥）。
- 参数体系基于 `android.hardware.Camera$Parameters`：
  - `getInitialParameters()`（当前值）/ `getSupportedParameters()`（能力）/ `createEmptyParameters()` / `hasSupportedParameters()` / `withSupportedParameters(boolean)`。
  - `createParametersModifier(Parameters)` → `CameraEx$ParametersModifier`：**读全部用 get/getMax/getMin，改完后把 modifier 应用回固件**。

### 1.2 ParametersModifier — 全部拍摄参数（字符串协议）

`CameraEx$ParametersModifier` 是最大的常量库（约 300 个 `get/set` + 常量），覆盖：

| 参数域 | 代表常量（String） | 备注 |
|---|---|---|
| 曝光/驱动 | `DRIVE_MODE_SINGLE/BURST/SPEED_PRIOR_BURST/BOL_BURST/BRACKET`、`SCENE_MODE_*`（约 30 种，`superior_auto`、`manual-exposure`、`aperture-priority`…）、`PROGRAM_LINE_RESET` | `getSceneMode()/setSceneMode` 等经 Parameters 走 |
| 白平衡 | `WHITE_BALANCE_COLOR_TEMP/CUSTOM/FLASH/FLUORESCENT_*/UNDERWATER_*`；CC/LB 微调 `get(Max|Min)WhiteBalanceShift(CC|LB)` | 自定义 WB 走 `captureCustomWhiteBalance(callback)` 三步流 |
| 色彩 | `COLOR_MODE_*`（vivid/neutral/…/pro-neutral/pro-vivid）、`COLOR_SPACE_STANDARD/EXPANDED`、`COLOR_SELECT_MODE_EXTRACT/REVISION`（通道取色 `SelectedColor{Y,Cb,Cr,Phase,Range,Saturation}`） | 饱和度/对比度/锐度有 `get/getMax/getMin(Saturation|Contrast|Sharpness|SharpnessGain)` |
| RAW/画质 | `PICTURE_STORAGE_FMT_JPEG/RAW/RAWJPEG`、`RAW_REC_MODE_COMPRESS/UNCOMPRESS`、`IMAGE_SIZE_L/M/S/VGA`、`IMAGE_ASPECT_RATIO_3_2/16_9/4_3/1_1` | |
| 对焦 | `FOCUS_MODE_MANUAL/DMF/NEIGHBOR`、`AUTO_FOCUS_MODE_AF_S/AF_C/AF_A/MOVIE`、`FOCUS_AREA_MODE_*`（multi/spot/flex-spot/local/center/touch/tracking…）、`FLEXIBLE_SPOT_SIZE_L/M/S`（值 `"midium"`，官方拼写） | |
| 防抖/滤镜 | `ANTI_HAND_BLUR_MODE_OFF/CONTINUOUS/SHOOT`、`MOVIE_ANTI_HAND_BLUR_*`、`HDR_MODE_*`、`DRO_MODE_*`、`ND_FILTER_AUTO/ON/OFF`、`PICTURE_EFFECT_*`（约 20 种，含 `hdr-art`、`toy-camera`…） | |
| 包围/连拍 | `BRACKET_MODE_EXPOSURE/DRO/COLOR/WHITE_BALANCE`、`EXPOSURE_BRACKET_MODE_SINGLE/CONTINUE`、`BURST_DRIVE_SPEED_*` | |

### 1.3 直接曝光操作（不走 Parameters）

```java
camera.incrementAperture(); camera.decrementAperture();
camera.adjustAperture(n);    camera.adjustShutterSpeed(n); camera.adjustProgramLine(n);
camera.setForceExposureLevel(n);
camera.getProperExposureLevel();   // 配合 ProperExposureLevelCallback
```
配套 listener：`ApertureChangeListener`（`ApertureInfo{currentAperture, currentAvailableMin/Max}`）、`ShutterSpeedChangeListener`（`ShutterSpeedInfo`）、`ProgramLineListener`、`AutoISOSensitivityListener`、`AutoCameraGainListener`、`AutoSceneModeListener`、`AutoApscModeListener`。

### 1.4 对焦/变焦动作

- AF：`executeAutoFocusStartTrigger(boolean, String)`、`setQuickAutoFocus(String)` / `resetQuickAutoFocus(String)`（常量 `QUICK_AF_WI_AEL/WO_AEL/C_WO_AEL`）、`setToggleFocusMode(boolean)`；listener `AutoFocusStartListener`/`AutoFocusDoneListener`（status 常量 `STATUS_CLEAR/LOCK/WORKING/CONTINUOUS`）。
- MF：`shiftFocusPosition(int):boolean`、`startOneShotFocusDrive(direction, steps)`（`FOCUS_DRIVE_DIRECTION_NEAR=0/FAR=1`）、`startFocusHold()`/`stopFocusHold()`；listener `FocusDriveListener`（`FocusPosition{currentPosition,maxPosition}`）。
- 追踪/人脸：`startTrackingFocus(x,y)`/`stopTrackingFocus()`（`TrackingFocusInfo/TrackingFocusListener`）、`startFaceDetection(int maxFaces)`/`stopFaceDetection()`（`FaceDetectionListener.onFaceDetected(FaceInfo[]…)`，meta 见 `com/sony/scalar/meta/FaceInfo`）。
- 变焦：`startZoom(direction, speed)`/`stopZoom()`/`startAutoZoom()`（`ZOOM_DIRECTION_WIDE/TELE`）、`setDigitalZoom(int)`/`resetDigitalZoom()`；listener `ZoomChangeListener`（`ZoomInfo{opticalMagnification/Position, digitalZoomType, digitalMagnification/Position, stopped}`）、`PowerZoomListener`、`ZoomInfo`；`getLensInfo()` → `LensInfo{LensId, LensName, LensType("E-mount"/"A-mount"/"other"), LensVersion, FocalLength/MaxFValue/MinFValue(WideTele{wide,tele}), FixedAperture, PhaseShiftSensor}`。
- ND/STF：`NDFilterStatusListener`、`ApertureStfFNumberListener`、`APERTURE_STF_MODE/LEVEL` 常量。

### 1.5 快门与存储流

```java
// 方式一：JPEG 直出
camera.setJpegListener((byte[] data, CameraEx c) -> { /* JPEG bytes */ });
camera.takePicture?          // 基础 takePicture 在父类 Camera 语义中；另见:
camera.burstableTakePicture();
camera.cancelTakePicture();

// 方式二：完整曝光流程（推荐用于 RAW/自定义管线，见 CameraSequence）
camera.setExposureCompleteListener((int status, ExposureInfo info, CameraEx c) -> {});
camera.setStoreImageCompleteListener((StoreImageInfo i, CameraEx c) -> {});
//   ExposureInfo{FNo, IsoSpeedRate, ShutterSpeedNumber, ShutterSpeedDeanom}
//   StoreImageInfo{DirectoryName, DirectoryNo, FileName, FileNo, MediaId, CaptureDate*}
camera.cancelExposure();

// 自拍/定时/回看
camera.startSelfTimerShutter(); camera.cancelSelfTimerShutter():boolean;
camera.setAutoPictureReviewControl(AutoPictureReviewControl); // 回看时长/直方图/TakenPhotoInfo
```
其它回调：`ShutterListener`、`OnCaptureStatusListener`（`onStart/onEnd(reason REASON_NORMAL/CANCEL)`）、`ErrorCallback`、`EquipmentCallback`（`DEVICE_TYPE_LENS/INTERNAL_FLASH/EXTERNAL_FLASH` × `AVAILABLE/UNAVAILABLE/STATUS_CHANGED`）、`RecordingMediaChangeCallback`（`setRecordingMedia(String, cb)`）、`AdditionalDataSizeSetCallback`、`DirectShutterStoppedCallback`（`startDirectShutter()`/`stopDirectShutter(cb)`）、`IntervalRecListener`（延时摄影：`setIntervalRecMode(boolean)` + `startIntervalRec()/stopIntervalRec()`）。

### 1.6 其它

- 直方图/预览分析：`setPreviewAnalizeListener`（`AnalizedData{hist: Histogram{R,G,B,Y: short[]}}`）、`getProperExposureLevel()`。
- 预览放大：`setPreviewMagnification(int, Pair)`、`setAutoPreviewMagnification()`、`stopPreviewMagnification()`、`getPreviewMagnificationRatio(int)`（`PrvwMagInfo{magInfoFocusPos, magInfoFocusRing}`）。
- EXIF 注入：`setExifInfo(ExifInfo{fNumberNumer/Denom, focalLengthNumer/Denom, lensName, writeMode})`。
- 通道取色：`getChannelColorSelect(int)` / `setColorSelectToChannel(int, SelectedColor)`、`getPreviewDisplayColor(x, y)`。
- 设定变更总线：`setSettingChangedListener` + `enableSettingChangedTypes(int[])`/`disableSettingChangedTypes(int[])`。
- 光圈环：`enableIrisRing()/disableIrisRing()`。
- 抑制状态：`getInhibitionInfo():int`（配合 `didep.Status`，见 SYSTEM-SETTINGS 文档）。
- 常量：`PREVIEW_ASPECT_TYPE_3_2/16_9`、`MOVIE_MODE_SINGLE/MULTI_STREAMING`。

## 2. CameraSequence — 快门序列 / RAW 管线 / 预览插件

文件：`com/sony/scalar/hardware/CameraSequence.j` + `CameraSequence$*.j`。这是做 **RAW 数据插拔、自定义出片（develop filter）、预览帧劫持** 的入口。

```java
CameraSequence seq = CameraSequence.open(cameraEx);   // 绑定已打开的 CameraEx
```

- **预览序列**：`startPreviewSequence(Options)` / `updatePreviewSequence(Options)` / `stopPreviewSequence()`；`getPreviewSequenceFrames(int): DeviceMemory[]` + `getPreviewSequenceFrameInfo(): PreviewSequenceFrameInfo{detailData}`。`Options` 键（String）：`PREVIEW_FRAME_WIDTH/HEIGHT/RATE/MAX_NUM/FORMAT`、`PREVIEW_PLUGIN_OUTPUT_ENABLED`、`JPEG_COMPRESS_*`、`MEMORY_MAP_FILE`、`PARSE_RAW_INFO`、`SPLIT_EXPOSURE_*`、`RECORD_COUNT`、`AUTO_RELEASE_LOCK_ENABLED`、`INTERIM_PRE_REVIEW_ENABLED` 等，`setOption(String, int|String|boolean)`。
- **快门序列（RAW 拿数）**：`setShutterSequenceCallback(ShutterSequenceCallback)`（可带 `Options`）→ `onShutterSequence(RawData, seq)`；`RawData.getRawDataInfo()` → `RawDataInfo`（WB 增益 `wbR/wbB`、有效区 `validSizeX/Y`、位深 `expBit/rndBit`、压缩/抖动模式等约 40 个字段）。
- **分时曝光**：`isSplitExposureSupported()`、`setSplitShutterSequenceCallback(SplitShutterSequenceCallback)` → `onSplitShutterSequence(RawData, SplitExposureProgressInfo{eventId, exposureTime, status, type}, seq)`；type/status 常量 `CONTINUE/DARK/END/ERROR/INTERRUPT/SCENE`。
- **存储回写**：`storeImage(OptimizedImage|RawData, boolean)`（第三个 boolean 变体重载）——把处理后的图像写回存储；`displayImage(OptimizedImage, boolean)` ——直接显示。
- **Develop filter 链**（RAW→成片的固件处理）：`DefaultDevelopFilter`（`setRawFileStoreEnabled(boolean)` — 保留原始 RAW 文件）、`HDRDevelopFilter`、`ArtEffectDevelopFilter`（`EFFECT_LEVEL_1..3` + protectMode）、`RichtoneMonochromeDevelopFilter`、`SimpleDevelopFilter`、`RawImgAdditionNRDevelopFilter`/`RawRawAdditionNRDevelopFilter`（`setLastFlag` 多帧 NR 收尾标记）；基类 `BaseDevelopFilter`（`setSource/addSource(RawData)`）。
- **预览插件（DSP 接入）**：`setPreviewPlugin(DSP)`、`setOneShotPreviewPluginCallback(cb)`、`getPreviewPluginResult(): PreviewPluginResult{analyzedData}`。
- 其它：`getYcDataInfo(OptimizedImage): YcDataInfo{wbR, wbB}`、`setReleaseLock(boolean)`、`setDebugCallback(DebugCallback)`、`testCommand(int,int,int,Object)`（调试后门，量产勿用）。

## 3. DSP — 固件信号处理器（可编程管线）

文件：`com/sony/scalar/hardware/DSP.j`、`DSP$DeviceType.j`、`DSP$PropertyKey.j`。

```java
DSP dsp = DSP.createProcessor("<program name>");  // 按名称创建处理器
dsp.setProgram("...");  dsp.clearProgram();  dsp.replaceInstalledProgram("old","new");
dsp.createBuffer(size): DeviceBuffer;  dsp.directCreateBuffer(size);
dsp.createImage(w, h): DeviceMemory;
dsp.setArg(index, int);  dsp.setArg(index, DeviceBuffer|DeviceMemory);  // 绑定输入输出
dsp.getProperty(String): String / getPropertyAsInt(...);
dsp.execute(): boolean;  dsp.cancel();  dsp.release();
```
用途：把 `DeviceBuffer`（CameraSequence 预览帧 / AudioRecord 缓冲）喂进固件 DSP 程序做实时处理（NR、变形、分析等）。`AudioRecord.setDspPlugin(int, DSP)` 是已知的挂接点。

## 4. 设备内存与缓冲

### DeviceBuffer（`hardware/DeviceBuffer.j`）
```java
int getSize();
int read(ByteBuffer|byte[][, off, len]): int;
int write(ByteBuffer|byte[]|InputStream[, off, len]): int;
int copy(offset, dstOffset, length) / copy(DeviceBuffer, …): int;
void release();
```
来源：`DSP.createBuffer`、`AudioRecord/AudioTrack.createAudioBuffer`。**注意 read/write 返回的是实际字节数**（I/O 语义，不是 void）。

### DeviceMemory（`hardware/DeviceMemory.j`）
仅 `isValid()` / `release()` —— DSP 图像面与 `CameraSequence.getPreviewSequenceFrames()` 的句柄类型，像素布局由对应 PropertyKey/Info 决定。

### MemoryMapConfig（`hardware/MemoryMapConfig.j`）
```java
MemoryMapConfig.loadExtraMap(String name);   // 加载额外内存映射（大处理需求前调用）
MemoryMapConfig.unloadExtraMap();
MemoryMapConfig.setAllocationPolicy(int policy);
```
对应 `CameraSequence$Options.MEMORY_MAP_FILE` —— 大尺寸预览序列/RAW 处理需要先映射额外内存。

### YUVPlaneExtractor（`hardware/YUVPlaneExtractor.j` + `$Options`）
从视频/预览流抽出 YUV 平面并可选 JPEG 编码：
```java
YUVPlaneExtractor$Options o = new Options();
o.setOption("ENCODING_FORMAT", …); o.setOption("ENCODING_WIDTH/HEIGHT", n);
o.setOption("ENCODING_FRAME_RATE", n); o.setOption("GET_ENCODED_DATA_MAX_NUM", n);
o.setOption("JPEG_COMPRESS_MAX_SIZE / _RATE_DENOM / _QUALITY_PARAM_1..8", n);
ext.startExtracting(o); ext.restart(o); ext.stopExtracting();
DeviceMemory[] frames = ext.getEncodedData(index);   // 编码帧批量取回
ext.setParameter(i, v); // native；ext.setLogDetail(boolean)
ext.release();
```

---

## Change History

- 2026-12-07: 首次创建。签名级调研 CameraEx（约 130 方法 + ParametersModifier 约 300 常量）、CameraSequence（RAW/develop filter/DSP 预览插件）、DSP/DeviceBuffer/DeviceMemory/MemoryMapConfig/YUVPlaneExtractor。
