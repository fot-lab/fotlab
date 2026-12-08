# Scalar API — Wi-Fi Direct / WPS / Wi-Fi 设置服务

> 源码：`external/OpenMemories-Framework/stubs/src/main/jasmin/com/sony/wifi/`、`android/app/WifiSettingManager.j`。用例：`external/PMCADemo/.../WifiActivity.java`、`WifiDirectActivity.java`、`WifiSettingActivity.java`。

## 1. com.sony.wifi.direct.DirectManager — Wi-Fi Direct（P2P）总控

`wifi/direct/DirectManager.j`。构造：`new DirectManager(IWifiManager binder, Handler)`（framework 层可用系统服务绕行；PMCADemo 有现成接法）。**核心交互模型是「广播 + 拉取」**：所有状态变化通过 `*_ACTION` 广播通知（extra 常量同名），应用再调 getter 拉取详情。

### 1.1 状态
- 总状态：`DIRECT_STATE_DISABLING=0 / DISABLED=1 / ENABLING=3 / ENABLED=4 / UNKNOWN=-1`，广播 `DIRECT_STATE_CHANGED_ACTION`（extras：`EXTRA_DIRECT_STATE / EXTRA_PREVIOUS_DIRECT_STATE`）。
- 细状态：`DIRECT_DETAILED_STATE_IDLE=7 / FINDING=8 / LISTENING=9 / CONNECTING=10 / WPS=11 / INVITING=12 / DISABLED=6 / UNKNOWN=13`，广播 `DIRECT_DETAILED_STATE_CHANGED_ACTION`。
- 组建成功/失败：`GROUP_CREATE_SUCCESS_ACTION / GROUP_CREATE_FAILURE_ACTION`；`GROUP_TERMINATE_ACTION`；邀请：`INVITATION_REQUEST_ACTION / INVITE_SUCCESS_ACTION / INVITE_FAILURE_ACTION`；连接请求：`GO_NEG_REQUEST_ACTION / PROVISIONING_REQUEST_ACTION / RECONNECT_ACTION`；STA：`STA_CONNECTED_ACTION / STA_DISCONNECTED_ACTION / STA_REJECTED_ACTION`；发现：`DEVICE_FOUND_ACTION / SERVICE_DISCOVERY_RESPONSE_ACTION / AUTO_CONNECT_START_ACTION`。

### 1.2 发现与连接
```java
dm.setDirectEnabled(true);                  // 开 Wi-Fi Direct
dm.isDirectEnabled();
dm.find(seconds); dm.listen();              // 搜索 / 可被发现
List<DirectDevice> devs = dm.getDeviceList();
dm.connect();                               // 连当前选中设备；或 connect(devAddr) / connect(addr, pin, persistent)
dm.invite(devAddr); dm.cancel();
dm.removeGroup();                           // 拆组
dm.startGo(intent /*0..15, PERSISTENT_GO=-2 / TEMPORARY_GO=-1*/);   // 主动做 Group Owner
dm.startWpsPbc(addr); dm.startWpsPin(addr, pin); dm.createWpsPin(boolean): String; dm.isValidWpsPin(pin);
```

### 1.3 配置/身份（相机品牌伪装的关键）
```java
dm.setDeviceName(name);  dm.setModelName(name);  dm.setSsidPostfix(postfix);  dm.setUuid(uuid);
dm.setInternalSettings(String key, int value);
dm.saveConfiguration();
```

### 1.4 ACL / 服务发现 / 其它
- ACL：`addToAcl(addr, name)` / `removeFromAcl` / `clearAcl` / `getAcl(): Map` / `setAclEnabled(boolean)` / `isAclEnabled()`。
- 自动接受：`setAutoAcceptEnabled(intent, boolean)` / `isAutoAcceptEnabled(intent)`。
- 服务发现：`addServDiscReq/Resp(info)`、`removeServDiscReq/Resp`、`clearServDiscReq`、`getServDiscReq(): List`。
- 其它：`getMyDevice(): DirectDevice`、`getStationList(): List`、`getCurrentConfiguration(): DirectConfiguration`、`getConfigurations(): List`、`getRssiThreshold()/setRssiThreshold(int)`、`removeNetwork(int)`、状态文本 `getDirectStateStr/getDirectDetailedStateStr(int)`、`MINIMUM_RSSI`。

## 2. DirectDevice / DirectConfiguration / DirectError

### DirectDevice（`wifi/direct/DirectDevice.j`）
设备描述：`getP2PDevAddress/getP2PIfAddress/getGoDevAddress`（MAC）、`getSsid/getName`、`getRssi`、`getFrequency`、`getNetworkId`、`getOperatingMode`、`getDeviceCategory/getDeviceSubCategory`、`getOui`、能力位集 `getDeviceCapability(): BitSet`（`DeviceCapability.P2P_CLIENT_DISCOVERABILITY=1/CONCURRENT_OPERATION=2/…`）、`getGroupCapability(): BitSet`（`GroupCapability.P2P_GROUP_OWNER=0/PERSISTENT_P2P_GROUP=1/…`）、`getConfigMethod(): BitSet`（`ConfigurationMethod.PUSH_BUTTON=7/PHYSICAL_DISPLAY_PIN=12/…`）。Parcelable。

### DirectConfiguration（`wifi/direct/DirectConfiguration.j`）
当前组配置：`getSsid / getPreSharedKey / getGoDevAddress / getP2PIfAddress / getIfName / getNetworkId / getFreq / getOperatingMode`（`OperatingMode.GO=3 / P2P_CLIENT=2`）。Parcelable（`CREATOR` + `describeContents` + `writeToParcel` + `toString`），并内嵌 `OperatingMode / GroupCapability / DeviceCapability / ConfigurationMethod` 四个常量类。本仓 stub 已按此全量对齐（parcel 字段布局 `.j` 未给出 → `writeToParcel` 为 no-op，标 `❔ 未验证`；真机加载的是 boot classpath 真类）。

### DirectError（`wifi/direct/DirectError.j`）
错误码 + `getErrorStr(int)`：`SUCCESS=0 / USER_CANCELED=1001 / TARGET_DEVICE_BUSY=1002 / TIMEOUT=1003 / INTERNAL_ERROR=1000 / DHCP_FAILED=1007 / INVALID_STATE=1008 / NEED_PIN=1009 / BOTH_GO_INTENT_15=9 / REJECTED_BY_USER=11 / …`。

## 3. com.sony.wifi.p2p.WifiP2pExtManager — android WifiP2pManager 的 Sony 扩展

`wifi/p2p/WifiP2pExtManager.j`：基于 AOSP `WifiP2pManager`（构造传 `IWifiP2pManager` binder + Channel），只加扩展：
```java
WifiP2pExtManager ext = new WifiP2pExtManager(iWifiP2pManager);
ext.createGroup(channel, listener, intent /* int */);      // AOSP createGroup 的带 intent 版
ext.setDirectEnabled(channel, boolean, listener);  ext.isDirectEnabled(channel, WifiP2pEnabledListener);
ext.getMyDevice(channel, WifiP2pDeviceListener);           // onDeviceInfoAvailable(WifiP2pDevice)
ext.setDeviceName / setModelName / setSsidPostfix(channel, value, listener);   // 品牌伪装
ext.saveConfiguration(channel, listener);
```
广播：`PROVISIONING_REQUEST_ACTION / WPS_REG_FAILURE_ACTION`（extra `EXTRA_WPS_ERROR_CODE`）。服务名 `wifip2p`。

## 4. com.sony.wifi.wps — WPS 配网

- `WpsManager`（构造 `IWifiManager, Handler`）：
  ```java
  wm.startWpsPbc(): boolean; wm.startWpsPin(String pin): boolean;
  wm.createWpsPin(boolean): String; wm.isValidWpsPin(pin): boolean; wm.cancelWps(): boolean;
  ```
  状态广播：`WPS_STATE_CHANGED_ACTION`（`WPS_STATE_INACTIVE=0/SEARCHING=1/CONNECTING=2/REGISTERING=3`）、`WPS_SUCCESS_ACTION`（extra `EXTRA_WPS_CREDENTIALS`）、`WPS_FAILURE_ACTION`（extra `EXTRA_ERROR_CODE`）。服务名 `wifi-wps`。
- `Credential{getSsid, getPsk, getAuth: BitSet(AuthType OPEN/WPA_PSK/WPA2_PSK/…), getEnc: BitSet(EncType NONE/WEP/TKIP/CCMP)}`：WPS 成功后拿到的凭据；`CredentialParser.parse(String)` 解析 OOB（NFC/二维码）凭据字符串。
- `WpsError`：`getErrorStr(int)`，`SUCCESS=0 / USER_CANCELED=1003 / TIMEOUT=1004 / SESSION_OVERLAP=1005 / WEP_PROHIBITED=1007 / TKIP_ONLY_PROHIBITED=1008 / …`；子类 `WpsConfigError`（CONFIG_* 18 种）/`WpsFailedReason`。

## 5. android.app.WifiSettingManager — 相机 Wi-Fi 模式服务（系统级）

`android/app/WifiSettingManager.j`（`new WifiSettingManager(Context)`）。这是相机**「菜单里那个 Wi-Fi 开关」背后的服务**（`wifiSetting` 系统服务），负责单反/多连接/关、WPS、以及 Smart Remote 等 App 的 DD（Device Discovery）服务器。

```java
if (!wm.isActive()) …
wm.setWifiMode(WifiSettingManager.WIFI_MODE_SINGLE);   // SINGLE / MULTI / LIVE / OFF
wm.setSettableWifiMode(List<String> modes);            // 限制可用模式（SETTABLE_WIFI_MODE）
wm.setWifiModeSwitchabled(boolean);
wm.enforceWifiDisabled(boolean);
wm.resetNetwork();
wm.getValue(String key): String;                        // 读状态（键见常量表）
wm.startWps(); wm.acceptWps(); wm.cancelWps();
wm.setWpaSupplicant(String, String); wm.getWpaSupplicant(String): String;
```
- 状态键：`SSID / IP_ADDR / MAC_ADDR / FRIENDLY_NAME / MODEL_NAME / FIRMWARE_VERSION / CONNECTED_STATE / NET_CONNECTED / STA_CONNECTED / CURRENT_WIFI_MODE / IS_WIFI_MODE_SWITCHABLED / SETTABLE_WIFI_MODE / PMCA_PLATFORM_VERSION / …`。
- 广播：`NETWORK_STATE_CONNECTED/DISCONNECTED`、`STA_CONNECTED_ACTION / STA_DISCONNECTED_ACTION`、`DDSERVER_START_NOTIFY / DDSERVER_STOP_NOTIFY / DDSERVER_STOP_CMP`、`DD_SERVER_STATE_ERROR_*`（8 种错误细分，extra 含 FROM_SERVICE/NETWORK/DESCRIPTION 等）、`STATE_UPDATE_NOTIFY`、`WPS_START/SUCCESS/FAILURE/TIME_OUT/CANCEL_CMP`。
- DD 模板常量：`DD_TEMPLATE / DID_TEMPLATE(_SINGLE/_MULTI) / WPA_SUPPLICANT_TYPE_MULTI_PMM/_MULTI_TETHER`。
- 注意与 §1 的 `DirectManager` 分工：`WifiSettingManager` 管相机的 Wi-Fi **模式与 DD 服务器**；`DirectManager` 管 **Wi-Fi Direct 会话本身**。做「App 控制相机联网」通常两者都要碰。用例：`PMCADemo/WifiSettingActivity.java`。

---

## 6. AP / STA 能力边界（结论：DirectManager 只有 AP(GO) 这一条可用路径）

**问题**：Direct Network（`DirectManager`）是否同时支持 AP 和 STA 两种模式，还是只支持一种？

**结论**：`DirectManager` 是 Wi-Fi Direct（P2P）。它**建模了两种角色**（Group Owner / P2P Client），但**没有「加入既有基础设施 AP」的能力**；对 PMCA 而言只有 GO（即 AP）可用。

证据（全部来自 stub，非推测）：

| 证据 | 出处 | 含义 |
|------|------|------|
| `startGo(int networkId) : boolean` | `DirectManager.j` | 让本机成为 **Group Owner**（= 开热点/AP），网络参数取自 `getConfigurations()` |
| `connect() / connect(String) / connect(String,String,boolean) / invite(String)` | `DirectManager.j` | 本机作为 **P2P Client** 加入某个 group（必须已有对端 GO 存在） |
| `listen()` / `find(int)` / `GO_NEG_REQUEST_ACTION` / `INVITATION_REQUEST_ACTION` | `DirectManager.j` | 角色协商流程：谁当 GO 是协商结果，不是「连路由器」 |
| `getStationList()` + `STA_CONNECTED_ACTION` / `STA_DISCONNECTED_ACTION` / `EXTRA_STA_ADDR` | `DirectManager.j` | “STA” 指**加入我这个 GO 的客户端**，属于 P2P group 内部概念 |
| `DirectConfiguration$OperatingMode`：`GO = 3`、`P2P_CLIENT = 2`、`P2P_DEVICE` | `DirectConfiguration$OperatingMode.j` | 配置表里确实同时存在 GO 与 CLIENT 两种 operating mode |
| 全类方法表**没有** scan / SSID 列表 / 密码 / `wpa_supplicant` / DHCP | `DirectManager.j` | 无法连接家用路由器（infrastructure STA） |

也就是说：

- **角色层面**：GO 与 P2P Client 都“支持”，但 Client 侧必须有对端先当 GO；这是设备对设备，不是“相机连 Wi-Fi 路由器”。
- **infra STA**：`DirectManager` 里根本没有这条路径。相机的「多连接（连既有 AP）」由 §5 的 `WifiSettingManager` 承担（`WIFI_MODE_MULTI` / `SET_PARAM_WIFI_MODE_MULTI` + `setWpaSupplicant` + `IP_ADDR` / `STA_CONNECTED`），那是**另一个系统服务**，不是 Direct Network。
- `PMCADemo/WifiDirectActivity.java` 的实测路径也只走 `startGo(networkId)`，从未调用 `connect()/invite()`。

**对 PMCA 的取舍**：PTP/IP 服务器需要一个**固定、可预期的对端 IP**。只有 GO 满足——Sony 固件把 GO 侧地址固定为 `192.168.122.1`（`WifiModeController.GO_IP_ADDRESS`，与 PMCADemo 一致）；走 P2P Client 时 IP 由对端 GO 分配，且需要外部设备先做 GO，不可控。故 PMCA **只实现 AP(GO)**，菜单里不提供 STA 选项（不是“暂未实现”，而是这条路在 stub 上不存在）。

若将来确需 infra STA，唯一途径是 `WifiSettingManager.setWifiMode(WIFI_MODE_MULTI)` + 读 `IP_ADDR`：会改动相机**全局**网络状态、与相机自身 Wi-Fi 菜单抢占、且 PMCADemo 无此用例，风险等级最高，须单独立项验证。

---

## Change History

- 2026-12-07: 首次创建。签名级调研 DirectManager/DirectDevice/DirectConfiguration/DirectError/WifiP2pExtManager/WpsManager/Credential/WifiSettingManager（广播模型、品牌伪装接口、DD 服务器状态机）。
- 2026-12-08: 新增 §6「AP / STA 能力边界」——以 stub 为唯一依据回答 Direct Network 的模式支持问题：GO/P2P-Client 两角色均建模，但 infra STA 不在 DirectManager 内（属 WifiSettingManager），PMCA 只走 AP(GO) 并使用固定 `192.168.122.1`。
