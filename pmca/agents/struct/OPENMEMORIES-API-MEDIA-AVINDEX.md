# Scalar API — 媒体播放/录制/音频 与 Avindex 内容数据库

> 源码：`external/OpenMemories-Framework/stubs/src/main/jasmin/com/sony/scalar/media/`、`.../provider/`。用例：`external/PMCADemo/.../PlaybackActivity.java`。framework 的 `MediaManager` wrapper 只封装了 AvindexStore$Images 的查询一角。

## 1. MediaPlayer — 相机视频/音频播放器

`media/MediaPlayer.j`（接口形似 android MediaPlayer，但有相机特化）：
```java
MediaPlayer mp = new MediaPlayer();
mp.setDataSource("/mnt/.../C0001.MP4");
mp.setDisplay(surfaceHolder);           // 或 setSurface(Surface)
mp.prepare();  mp.start();  mp.pause();  mp.stop();  mp.reset();  mp.release();
mp.seekTo(ms); mp.seekAsyncTo(ms); mp.stepForward(); mp.stepRewind();   // 步进帧
mp.getCurrentPosition(); mp.getDuration(); mp.isPlaying();
mp.setPlaybackSpeed(PLAYBACK_SPEED_FAST_FORWARD_1..4 / FAST_REWIND_1..4 / SLOW_FORWARD_1 / SLOW_REWIND_1 / NORMAL);
mp.setDisplayMode(DISPLAY_MODE_FULL_SCREEN / DISPLAY_MODE_HISTOGRAM);   // 播放界面直方图模式
mp.setPlayerConfig(PlayerConfig);  // resume 播放、resume 点更新、暂停首帧缩略等
// 回调：OnCompletionListener / OnErrorListener(MEDIA_ERROR_*) / OnLapTimeEventListener
// 参数后门：setParameter(int|String|Parcel, …)、getIntParameter、newRequest()/invoke(Parcel,Parcel)（底层 binder 透传，量产勿用）
```

## 2. MediaRecorder — 相机视频录制

`media/MediaRecorder.j`：
```java
MediaRecorder mr = new MediaRecorder();
mr.setCamera(cameraEx);                       // 绑定 CameraEx（不是 android Camera）
mr.setVideoSource(VideoSource.CAMERA);        // CAMERA=1 / DEFAULT=0
mr.setAudioSource(AudioSource.CAMCORDER);     // CAMCORDER=1 / DEFAULT=0
mr.setOutputMedia("...");                     // 输出目标（不是 setOutputFile）
mr.setParameters(params);                     // 见下
mr.setPriority(PRIORITY_MAIN/SUB);            // 双卡双录优先级
mr.setLoopRecMode(boolean);                   // 循环录像
mr.setStreamBuffer(streamBuffer);             // 自管理流缓冲（见 §4）
// 回调：OnPreparedListener / OnRecordListener / OnRecTimeListener / OnRecRemainListener / OnStreamWriteListener / OnErrorListener
mr.prepare();  mr.prepareAsync();  mr.start();  mr.stop();  mr.reset();  mr.release();
```
`MediaRecorder$Parameters`（getSupportedParameters → setParameters，字符串协议）：
- `OUTPUT_FORMAT_MPEG4/AVCHD/XAVCS/XAVCS_4K`；`VIDEO_SIZE_4K_2160/FHD_1080/HD_1080/HD_720/VGA/WVGA/HVGAW/SD`；`VIDEO_ASPECT_RATIO_16_9/15_9/4_3`；`VIDEO_FRAME_RATE_60P/50I/24P/120P/240P…`；码率 `VIDEO_ENCODING_BIT_RATE_50M/100M/FX/FH/HQ/HS100/SSLOW…`。
- TimeCode/UserBit：`TimeCodeInfo(h,m,s,frame)`、`TIMECODE_FORMAT DROP_FRAME/NON_DROP_FRAME`、`TC_MAKE_PRESET/REGENERATE`、`TC_RUN_REC_RUN/FREE_RUN`、`UB_TIME_REC_ON/OFF`；`getSupportedTcFrameRateRange()` → `TcFrameRateRangeInfo{frameRate,min,max,step}`。
- `getSupportedCamcoderProfiles()` → `CamcorderProfile{outputFormat, videoSize, videoAspectRatio, videoFrameRate, videoEncodingBitRate}`（全字符串）。
- `flatten()/unflatten(String)` 与 Android Parameters 同款序列化。

## 3. AudioManager / AudioRecord / AudioTrack

### AudioManager（`media/AudioManager.j`）
音量/蜂鸣/麦克风配置：`getParameters()` / `getSupportedParameters()` → `AudioManager$Parameters`：
- `setSoundVolume(int)`（min/max 查询）、`setOutputBeep(OUTPUT_BEEP_ON/OFF/SILENT/SHUTTER)`、
- `setMicrophoneEnable(boolean)`、`setMicrophoneReferenceLevel(MICROPHONE_REFERENCE_LEVEL_NORMAL/LOW)`、`setMicrophoneWindNoiseReduction(ON/OFF)`、`setFlip(FLIP_SOUND_LEFT_RIGHT, boolean)`；
- 各 `getSupportedXxx()` 返回机型支持列表；`SettingChangedListener` / `OnMicrophoneChangedListener`；`enable/disableSettingChangedTypes(int[])`；`release()`。

### AudioRecord（`media/AudioRecord.j`）— ES 级音频采集（比 android 版更底层）
```java
AudioRecord$EncoderParameters enc = …;                    // 编码参数
AudioRecord$AudioBuffer buf = rec.createAudioBuffer(deviceBuffer, offset, size, enc);
rec.setAudioBuffer(buf);
rec.setDspPlugin(slot, dsp);                              // 挂 DSP 处理链
rec.startEE(); rec.startRecording();  rec.stopRecording(); rec.stopEE();
AudioRecord$AudioData d = rec.readEsBuffer(pos, reqLen, byteBuffer|byte[]|DeviceBuffer, off, len);
rec.addNotificationMarkerPosition(long); rec.setPositionNotificationPeriod(long);
rec.setRecordPositionUpdateListener(listener); rec.setErrorNotifyListener(listener);
rec.getRecordingDateTime(): PlainCalendar;  rec.loadZoomNrTable(DeviceBuffer);
rec.release();
```
状态常量：`STATE_UNINITIALIZED/INITIALIZED`、`SAMPLING_STARTING/STOPPED`、`RECORDING_STARTING/STOPPED`、错误 `AUDIO_RECORD_ERROR_NONE/OTHER/OVERFLOW`；缓冲 attach/detach `AUDIO_BUFFER_(AT|DE)TACHED`。

### AudioTrack（`media/AudioTrack.j`）
```java
AudioTrack t = new AudioTrack(streamType?, sampleRate, channel(FORMAT_PCM_16BIT…), mode(MODE_STATIC/MODE_STREAM), bufferSize); // 4 int 参构造
t.write(byte[]|ByteBuffer|DeviceBuffer, off, len, blocking);
t.play(); t.pause(); t.stop(); t.flush(); t.reloadStaticData(); t.release();
t.getPlayState(PLAY_STATE_STOPPED/PAUSED/PLAYING); t.getBufferState(BUFFER_STATE_*);
```

## 4. MediaRecorder$StreamBuffer — 自管理流缓冲（高级录制）

`media/MediaRecorder$StreamBuffer.j`：六个 `StreamMemoryArea(DeviceBuffer, offset, size)` 槽位 —— `videoES / audioES / videoInfo / audioInfo / readStatusArea / writeStatusArea`。配合 `DeviceBuffer`（DSP.createBuffer 分配）实现应用侧管理的 ES 流写入（配合 `OnStreamWriteListener`）。这是做自定义封装/直播转发的基础。

## 5. HighlightMovieMaker — 机内精彩集锦生成

`media/HighlightMovieMaker.j`：
```java
HighlightMovieMaker hm = new HighlightMovieMaker();
hm.prepare(String outPath, List<String> sources);   // 准备（可 cancelPreparing）
hm.setMovieBgm(MOVIE_BGM_MUSIC1..8); hm.setMovieLength(MOVIE_LENGTH_15SEC/30SEC/1MIN/2MIN/SAME_AS_MUSIC);
hm.setOpeningMovie(path); hm.setEndingMovie(path);  hm.setOpeningAndEnding(boolean);
hm.setAudioMixRate(int);                            // isSupportedAudioMixRate() 先查
hm.execute();                                       // 生成（可 cancelExecuting）
// Listener 回调带 RESULT_OK=0 / RESULT_ERR_NO_BATTERY/NO_MEDIUM/MEDIUM_FULL/FILE_FULL/LESS_CONTENT/NOT_SUPPORT_CONTENT…
hm.clear(); hm.release();
```
能力查询：`getSupportedMovieBgms()/getSupportedMovieLengths()`。

## 6. AvindexStore — 相机内容数据库（ContentProvider）

`provider/AvindexStore.j`。authority：`com.sony.scalar.providers.avindex`。**这是相机相册的"MediaStore"**。媒体概念：每块存储有 mediaId（`Media.EXTERNAL_DEFAULT_MEDIA_ID="external"` / `INTERNAL_…="internal"` / `VIRTUAL_…="virtual"`，或 `getExternalMediaIds()` 枚举）。

### 6.1 媒体装载（读相册前必须先装载）
```java
AvindexStore.loadMedia(mediaId, contentType /* CONTENT_TYPE_LOAD_STILL=1, MP4=5, AVCHD=4, XAVC=7, WAV=8, MXF=9… */);
AvindexStore.waitLoadMediaComplete(mediaId);       // 阻塞等待装载完成
AvindexStore.cancelWaitLoadMediaComplete(mediaId);
AvindexStore.getAvailableSize(mediaId);            // 剩余空间
AvindexStore.calculateAvailableSize(mediaId);
AvindexStore.isExistMedia(mediaId, type);          // MEDIA_TYPE_INTERNAL=2/EXTERNAL=1/VIRTUAL=4
AvindexStore.getMediaInfo(mediaId): MediaInfo{getMediaType: SD=1/MS=2, isEyeFi(), isFakeMs()};
```
广播（可监听）：`ACTION_AVINDEX_LOAD_STARTED/FINISHED`、`ACTION_AVINDEX_DATABASE_UPDATED`（extra mediaid）、`ACTION_AVINDEX_MEDIA_AVAILABLE_SIZE_CHANGED`。

### 6.2 AvindexStore$Images — 静态图像（framework MediaManager 基于它）
- URI：`AvindexStore$Images$Media.getContentUri(mediaId)`（另有静态 `EXTERNAL_CONTENT_URI`）；`getMediaId(Uri)` 反解。
- 查询列（`ImageColumns`，直接当 selection/projection 用）：`_data, _id ASC 默认排序, content_type(CONT_TYPE_DCF=1/MPEG4=2/MP4_AVC=4/AVCHD=8), dcf_folder_number, dcf_file_number, rec_order, exist_jpeg/exist_mpo/exist_raw, has_gps_info, latitude, longitude, time_zone, content_created_local_date(-_time)/utc_…`。
- 分组视图：`Images$Folder`（`dcf_folder_number ASC` + `count_of_one_before`）、`Images$LocalDate` / `Images$UtcDate`（按拍摄日分组）、`Images$LastContent`（最新一张 + `getLastContentUniqId(mediaId)`）、`Images$Info`（`getAvindexId/Version`）。
- 缩略图：`Images$Thumbnails.getThumbnail(resolver, uri, id, kind /*EXIF_KIND=1*/, opts): Bitmap`。
- 图像内容：
  ```java
  Images.Media.getImageInfo(resolver, uri, id): AvindexContentInfo;      // / getImageInfoFull
  Images.Media.getJpegImage(resolver, uri, id): byte[];                  // / getJpegImageInputStream
  Images.Media.getScreennail(resolver, uri, id): byte[];                 // / outputScreennail(…OutputStream)
  Images.Media.outputJpegImage(resolver, uri, id, OutputStream): boolean;
  Images.Media.rotateImage(resolver, uri, id, angle): boolean;
  Images.Media.setContentFocusPoint(resolver, uri, id[, String]): boolean;  // / getContentFocusPoint
  ```
- 写操作：`deleteImage(resolver, uri, id): boolean`、`deleteMultiImage(resolver, uri, long[], AvindexDeleteObserver): int`（`cancelDeleteMultiImage(cookie)`；observer 回调 `onProgress(cur,total)` + `onComplete(COMPLETE_RESULT_OK/CANCEL/INTERNAL_ERROR)`）、`updateGps(...)`、`deleteGps(...)`、`updateMultiAttribute(resolver, uri, long[], AvindexUpdateObserver)`。
- 数量/目录：`Images.getAvailableCount(mediaId[, type])`、`getRecordDirectoryNum(mediaId)`、`waitAndUpdateDatabase(resolver, mediaId)`。
- `AvindexStore$Video`（VideoColumns/Folder/LocalDate/…）与 `$MediaColumns_Class`（Files/Video 通用的现代版列集，含 `XAVC/WAV` 列）结构对称。

### 6.3 AvindexStore$Files — 全文件视图（图+视频+音频）
- `Files.loadMedia(mediaId, int[] contentTypes)` / `waitLoadMediaComplete(mediaId, int[])` / `waitAndUpdateDatabase(resolver, mediaId)`。
- `Files$FileColumns`（列常量）、`Files$Media`（`getUniqId(resolver, uri, id, …)`、`getContentUri`）、`Files$Folder/LocalDate/UtcDate/Info/Update`。
- uniqId 体系：`Media.getUniqId(...)`/`getMediaId(Uri)` —— DCF 目录号+文件号的稳定标识，跨 URI 变动。

### 6.4 AvindexContentInfo — 内容元数据（EXIF/MakerNote 超集）
`media/AvindexContentInfo.j`：`getAttribute(String) / getAttributeInt/Long/Double`、`getAttributeType(String)`（ATTRIBUTE_TYPE_NULL/INTEGER/…）、`getFaceInfo(): AvindexContentFaceInfo[]`（人脸框/评分/优先级）、`getThumbnail()/hasThumbnail()`、`recycle()`。
- TAG 键（约 140 个 `TAG_*`）：exif 基础（`FNumber, ExposureTime, ISOSpeedRatings, FocalLength, WhiteBalance, Orientation, DateTimeOriginal…`）、DCF 表（`DCF_TBL*`）、GPS（`GPSLatitude/…`）、全景（`PANORAMA*`）、MPF（`EXT_MPF*`）、Sony MakerNote（`MkNote*`：CreativeStyle、WB、PictureEffect、ColorTemp…）。
- 值常量：`CONTENT_TYPE_STILL_NORMAL/CONTINUATION/BRACKET/MULTI/PANORAMA/MPO*/RAW/BIG_IMAGE`、视频 `MP4AVC/AVCHD(_3D)/M2PS/DVDSD`、`PICTURE_QUALITY_FX/FH/FS/…`、`FPS_23_976…`、`ROTATE_DEGREE_*`、`PROTECT_ON/OFF/UNKNOWN`、`COLOR_TYPE_SRGB/SYCC/ADOBERGB`。
- 构造入口：`AvindexFactory.createAvindexFactory()` → `createAvindexContentInfo(byte[]|ByteBuffer)` / `createMediaInfo(byte[])`（从文件头解析）。

---

## Change History

- 2026-12-07: 首次创建。签名级调研 MediaPlayer/MediaRecorder(含 Parameters/TimeCode/StreamBuffer)/AudioManager/AudioRecord/AudioTrack/HighlightMovieMaker/AvindexStore 全家（媒体装载、Images/Files/Video URI 与列、内容元数据 TAG 体系）。
