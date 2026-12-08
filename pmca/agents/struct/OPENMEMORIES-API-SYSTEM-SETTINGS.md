# Scalar API — 系统属性 / 按键 / 系统服务（didep）/ 私有 android.app

> 源码：`external/OpenMemories-Framework/stubs/src/main/jasmin/com/sony/scalar/sysutil/`、`.../sysutil/didep/`、`android/app/`。用例：`external/PMCADemo/.../PropertyActivity.java`、`TimeActivity.java`、`KeyEventActivity.java`。

## 1. ScalarProperties — 设备属性数据库（入口级 API）

`sysutil/ScalarProperties.j`：静态键值存取，**273 个常量键**。framework 的 `DeviceInfo` 只用了 `PROP_VERSION_PLATFORM / PROP_MODEL_NAME / PROP_MODEL_CATEGORY / PROP_MODEL_CODE` 等少数几个。

```java
ScalarProperties.getString(key[, def]);
ScalarProperties.getInt(key[, def]);
ScalarProperties.getByteArray(key);
ScalarProperties.getIntArray(key);
ScalarProperties.setByteArray(key, byte[]);  ScalarProperties.setInt(key, val);   // 部分键可写
ScalarProperties.setTimeTag(key);            // 记录时间戳
ScalarProperties.getFirmwareVersion();
List<ScalarProperties$PictureSize> sizes = ScalarProperties.getSupportedPictureSizes();  // PictureSize{width,height}
```

- 类别常量：`INTVAL_CATEGORY_ILDC_A`（A 卡口）/`_ILDC_E`（E 卡口）/`_DSC`（卡片）/`_DSCHIGH`/`_CAM`（运动相机）/`_NEX`；`INTVAL_ASPECT_16_9/3_2/4_3/1_1`；`INTVAL_DEST_INFO_CHINESE/COMMON`（销售地区）。
- 完整键名清单直接 grep `.j` 文件：`grep '^\.field public static final' com/sony/scalar/sysutil/ScalarProperties.j`。
- 用例：`PMCADemo/PropertyActivity.java`（遍历展示全部属性）。

## 2. ScalarInput / KeyStatus — 物理按键（相机上没有触摸屏也能跑 UI）

`sysutil/ScalarInput.j`：**相机按键码全集（约 420 个常量）**。
```java
KeyStatus ks = ScalarInput.getKeyStatus(keyCode);   // KeyStatus{valid: VALID=1/INVALID=0, status: STATUS_ON=1/OFF=0/INVALID}
int logic = ScalarInput.getKeyLogicCode(mode, type, key);  // 逻辑码（KeyLogicCode 常量表）
int maxMode = ScalarInput.getMaxModeForKeyLogicCode();
```
- 顶层常量：按键码 `ISV_*`（摇杆/拨轮/快门/CEC 遥控 `ISV_CEC_PLAY/ENTER/…` 等）。
- `ScalarInput$KeyLogicCode`（239 个 `FUNC_*`）：自定义按键功能表 —— `FUNC_AEL_HOLD/TOGGLE`、`FUNC_AF/AF_ON/AF_MF_HOLD/TOGGLE`、`FUNC_AF_RANGE`、（+`_TEST_FLASH` 变体）等。与 `didep.Settings$CustomKey/KeyFunction`（§5.3）配合使用。
- 用例：`PMCADemo/KeyEventActivity.java`。

## 3. TimeUtil / PlainCalendar / PlainTimeZone — 相机时钟

`sysutil/TimeUtil.j`：
```java
PlainCalendar now = TimeUtil.getCurrentCalendar();   // {year,month,day,hour,minute,second}（1-based month）
PlainTimeZone tz = TimeUtil.getCurrentTimeZone();    // {gmtDiff, summerTimeDiff}（分钟）
int r = new TimeUtil().setCurrentTime(cal, tz);      // OK=0 / PRM_ERR=1 / UNDER_SETUP=2 —— 可改相机系统时间
```
framework 的 `DateTime` wrapper 只封装了读取。

## 4. didep.* — 设备独立层系统服务

`sysutil/didep/`。这批类是相机「设置菜单/状态机」的底层接口。

### 4.1 Power
```java
Power p = Power.getInstance();                    // 单例
p.setBatteryRemainTimeListener((int minutes) -> {});   // 剩余续航分钟数；INVALID_BATTERY_REMAIN=-1
p.releaseBatteryRemainTimeListener? / p.release();
```

### 4.2 Gps
```java
Gps gps = new Gps();
gps.start();                    // 打开 GPS
gps.setGpsInfoListener((gpsInfo i) -> {});   // {power, state, signalLevel}
// state: GPS_STATE_NG=0/OFF=1/INH=2/OK=3/FIX=4/NOFIX=5/HOLD=6；GPS_POWER_ON/OFF
gps.setGpsInfo(ByteBuffer);     // 回写 GPS 数据（注入场景）
gps.stop(); gps.releaseGpsInfoListener(); gps.release();
```

### 4.3 Nfc / Bluetooth
```java
Nfc nfc = new Nfc(); nfc.isEnabled(); nfc.start(); nfc.stop(); nfc.setNfcBootConnectStateListener(…); nfc.release();
// NFC 一触连接状态: CONNECT_WAIT=0/COMPLETED=1/NO_PROCESS=2
Bluetooth bt = new Bluetooth();
bt.setBluetoothInfoListener((BluetoothInfo i) -> {});   // {power: POWER_ON/OFF, connect: CONNECT_CONNECTED/DISCONNECTED}
bt.getBluetoothInfo(); bt.releaseBluetoothInfoListener(); bt.release();
```

### 4.4 Settings — 相机设置菜单只读/部分可写（全是 native static）
```java
Settings.getAutoPowerOffTime() / setAutoPowerOffTime(int);           // + getSupportedAutoPowerOffTimes():List
Settings.getAutoRotate() /* Settings$AutoRotate */;  Settings.getDateFormat() /* DateFormat MDY_NUM/MDY_ENG/DMY */;
Settings.getDeleteConfirmationMode() /* DeleteConfirmation CANCEL_FIRST */;  Settings.getDialSetting()/getDialExposureCompensation() /* Dial */;
Settings.getDispMode(int displayType) /* DisplayMode: GRAPHIC/INFO_ON/INFO_BIG/INFO_OFF/DIGITAL_LEVEL/HISTOGRAM/CLASSIC/MUTE/LV_PRIORITY */;
Settings.getGridLine() /* GridLine OFF/RULE_OF_3RDS/SQUARE/DIAGONAL_AND_SQUARE */;
Settings.getHDMIOSDOutput() /* OSD_OUTPUT_ON/OFF */;  Settings.getIndexThumbNum();
Settings.getKeyFunction(int[] slots): int[]  /* KeyFunction 常量(128个) */;  Settings.getKeyLock(): KeyLockInfo{status, scanCodeList};  setKeyLock(int);
Settings.getMovieButtonMode() /* MovieButton ALL_EXPOSURE_MODE/MOVIE_MODE_ONLY/ALWAYS_OFF */;
Settings.getTouchPanelEnabled()/setTouchPanelEnabled /* TouchPanelEnabled DISABLED/ENABLED/TOUCH_PAD_ENABLED/REVERT_SETTING */;
Settings.getCustomLauncherAssign(): int[]  /* CustomLauncherFunction 常量(约50个, 1024起) */;
Settings.getWideImageLayout() /* LayoutWideImage INVALID/LETTER_BOX/FULL */;
Settings.getTargetMediaId(): String;  Settings.getUsingMedia(): int /* MEDIA_INTERNAL_1=0 / MEDIA_EXTERNAL_1=1 */;
Settings.isLiveAndRec(): boolean;
```
- `CustomKey`（40+ 常量）是自定义键可分配功能表：`DISP_MODE/EXPOSURE_COMPENSATION/DRIVE_MODE/FLASH_MODE/AUTO_FOCUS_MODE/ISO_SENSTIVITY/METERING_MODE/WHITE_BALANCE/CREATIVE_STYLE/PICT_EFFECT/IMAGE_SIZE/QUALITY/SMILE_SHUTTER/AF_AREA/FOCUS_MAGNIFIER/APP_LAUNCHER/DOWNLOAD_APP/…`。

### 4.5 Status — 抑制（inhibition）状态机
```java
Status st = Status.create();
byte[] factors = st.getFactors();               // 全局功能抑制位图（快门禁用/菜单禁用等）
st.setInhFactorFilter(byte[]); st.getInhFactorFilter();
st.setInhFactorListener((byte[] f) -> {});      // 或 setInhFactorListenerMulti(int, listener{onChanged(bytes, boolean)})
st.getMediaOffsets(String[]): int[];
st.release();
```
配合 `CameraEx.getInhibitionInfo()` 使用：判断「此刻能不能拍」的权威来源。

### 4.6 Temperature
```java
Temperature t = new Temperature();
Temperature$Status s = t.getStatus();     // get(ID_BATTERY=1|ID_BOX=2): STAT_NORMAL/PREHIGH/NEARHIGH/HIGH；getTempInhFactors(): FLAG_FACTOR_IMAGER/EVF/EVF_SHUTDOWN/CHARGE_MOTOR
t.setStatusCallback(…); t.setCountDownInfoListener(…) /* CountDownInfo{countDownSeconds, enabled} 高温关机倒计时 */; t.release();
```

### 4.7 Media（存储卡格式化/修复）
```java
Media m = new Media();
m.isSupportedFormat(); m.prepareFormat(String volume, FormatListener);   // onPrepared(status) → onFormat(status: FORMAT_OK/ERROR)
m.executeFormat(); m.exitFormat();
m.isMismatchRepair(); m.prepareRecovery(mode /* RECOVERY=0/SALVAGE_RESTORE=1/REPAIR=2/MISMATCH_REPAIR=3 */);
m.execRecovery(mode); m.rejectRecovery(mode); m.cancelRecovery();
m.setRecoveryListener(RecoveryListener);   // onRecoveryRequired → onRecoveryPrepared → onRecoveryFinished（STATUS_* 常量）
m.release();
```

### 4.8 Caution — 相机屏幕提示（弹警告的底层通道）
`Caution`：**6180 个提示 ID 常量**（`CAUTION_GRP_ID_*`，覆盖几乎所有错误/提示场景）。
```java
Caution.EnableCaution(id, enable);
Caution.SetFactor(id, show);
Caution.SetMode(id, String[] args);
Caution.SetTrigger(id, triggerId, boolean);
new Caution().setCallback((int[] idList) -> {});   // CautionCallback
```

### 4.9 ScalarSystemManager — 电源/复位/系统就绪
```java
ScalarSystemManager.isSystemReady();                       // native
new ScalarSystemManager().registerSystemReadyObserver(…);  // onSystemReady()；unregisterSystemReadyObserver()
ScalarSystemManager.requestPowerOff(offType /* SUSPEND=0/COLDOFF=1 */, rebootType /* REBOOT_TYPE_ON/OFF */, offFactor);
// OFF_FACTOR_* 30+ 种关机原因常量（BATT_END/KEY/UPDATE/PCAPP_VIA_WIFI…）
ScalarSystemManager.keepSettingValue(); revertSettingValue();
ScalarSystemManager.resetSettingValue(Context, List); resetAll();
ScalarSystemManager.changeSignalFrequency();
```

### 4.10 其它
- `Gpelibrary`（GPU/GPE 帧缓冲切换）：`changeFrameBufferPixel(GS_FRAMEBUFFER_TYPE)`、`updateEnable(GS_SWITCH_TYPE)`、`onActivityStateChanged(activity, state)`、`onWindowFocusChanged(z, activity)` —— 让自定义 Activity 与相机渲染管线共存。
- `Kikilog`（系统日志打点）：`setUserLog(id, Options{recType: TIMELINE/ACCUMULATE, logStat: HOLD/RELEASE, timerOnOff}[, byte[] data])`、`setUserLogParam(id)`。

## 5. 私有 android.app 扩展

### 5.1 WifiSettingManager（`android/app/WifiSettingManager.j`）→ 见 WIFI 文档
### 5.2 DAConnectionManager（`android/app/DAConnectionManager.j`）
```java
new DAConnectionManager(Context);
boolean ok = mgr.registerCustomKeyInfo(String, String, String);   // 注册自定义键信息（DA = Device App 框架）
mgr.finish(); mgr.finishComp();
```
### 5.3 SyncAndroidManager（`android/app/SyncAndroidManager.j`）
账号同步：`getAccountInfo(String)` / `setAccountInfo(String, String)`；键 `ACCOUNT_ID / SIGNIN_ID`。
### 5.4 AndroidSystemStateService（`com/sony/jp/androidsystemstateservice/…`）
`new AndroidSystemStateService(Context).resume(): boolean / .suspend(): boolean` —— 系统级挂起/恢复控制。
### 5.5 SnscBootTime（`com/sony/jp/snscboottime/…`）
`new SnscBootTime().writeProfile(String)` —— 启动耗时打点。

## 6. SSDP 设备（UPnP 自描述）

`lib/ssdpdevice/v1_1/`：
```java
SsdpDevice d = SsdpDevice.getInstance(); d.initialize(Context);
ServerConf c = new ServerConf();   // {ssdpPort, retry, descriptionPath, descriptionFile, deviceDescription}
d.enqueueStartServer(c, DdStatusListener{notifyStatus(DdStatus, int)});
d.enqueueStopServer(listener);
```
用途：让相机在网络上以 UPnP 设备被搜索到（自建 DLNA 端点的前置）。

---

## Change History

- 2026-12-07: 首次创建。签名级调研 ScalarProperties/ScalarInput/TimeUtil 与 didep 全部服务（Power/Gps/Nfc/Bluetooth/Settings/Status/Temperature/Media/Caution/ScalarSystemManager/Gpelibrary/Kikilog）及私有 android.app 扩展、SSDP。
