# WiFi 管理模块设计

> 参考: `external/PMCADemo/app/src/main/java/com/github/ma1co/pmcademo/app/WifiDirectActivity.java`,
>       `external/PMCADemo/app/src/main/java/com/github/ma1co/pmcademo/app/WifiActivity.java`

---

## 1. 功能概述

管理 PMCA 设备 (Sony ILCE-7 系列) 的 WiFi 硬件，支持两种模式:

| 模式 | 角色 | IP | 用途 | 客户端 |
|------|------|-----|------|--------|
| **AP (Access Point)** | DHCP Server | 192.168.122.1 | 创建独立 WiFi 网络供外部客户端连接 | 手机/PC 连接相机的 WiFi |
| **STA (Station)** | DHCP Client | 由外部路由器分配 | 相机加入现有 WiFi 网络 | 相机连接家里 WiFi |

两种模式互斥，同一时间只能启用一种。

---

## 2. Sony PMCA 设备的 WiFi API

### 2.1 DirectManager (Sony WiFi Direct / AP)

`com.sony.wifi.direct.DirectManager` — Sony 私有系统服务。

```kotlin
val directManager = getSystemService(DirectManager.WIFI_DIRECT_SERVICE) as DirectManager

// 启用 WiFi Direct
directManager.setDirectEnabled(true)

// 获取 AP 配置列表 (SSID + PSK)
val configs: List<DirectConfiguration> = directManager.configurations

// 创建 Group (启动 AP)
directManager.startGo(configs.last().networkId)

// Group 创建成功 → 广播 DirectManager.GROUP_CREATE_SUCCESS_ACTION
// 携带 DirectConfiguration (含 SSID + PSK)

// 停止
directManager.setDirectEnabled(false)
```

### 2.2 WifiManager (标准 Android STA)

```kotlin
val wifiManager = getSystemService(Context.WIFI_SERVICE) as WifiManager

// 启用 WiFi
wifiManager.isWifiEnabled = true

// 连接指定网络
val config = WifiConfiguration().apply {
    SSID = "\"$ssid\""
    preSharedKey = "\"$password\""
}
val netId = wifiManager.addNetwork(config)
wifiManager.enableNetwork(netId, true)
```

### 2.3 系统自带 SoftAP (反射调用)

标准 Android WifiManager 的 SoftAP API 被隐藏 (需要反射):

```kotlin
// 反射 setWifiApEnabled()
val method = WifiManager::class.java.getDeclaredMethod(
    "setWifiApEnabled", WifiConfiguration::class.java, Boolean::class.java
)
method.invoke(wifiManager, wifiConfig, true)
```

**PMCA 设备上可能不可用** — Sony 裁剪了标准 Android。DirectManager 更可靠。

---

## 3. WifiModeController — 状态机

```kotlin
enum class WifiMode {
    DISABLED,   // WiFi 关闭
    AP,         // Access Point 模式
    STA,        // Station (client) 模式
}

enum class WifiState {
    IDLE,           // DISABLED
    ENABLING,       // 正在启动
    ENABLED,        // 已启动，有 IP
    CONNECTING,     // STA 模式连接中
    CONNECTED,      // STA 模式已连接
    ERROR,          // 错误
}

data class WifiInfo(
    val mode: WifiMode,
    val state: WifiState,
    val ssid: String? = null,
    val psk: String? = null,        // AP 模式显示用
    val ipAddress: String? = null,
    val connectedClients: Int = 0,  // AP 模式下的客户端数
    val errorMessage: String? = null,
)
```

---

## 4. 模块结构

```
wifi/
├── WifiModeController.kt   ← 对外统一入口 + 状态管理 + 模式切换
├── ApManager.kt            ← AP 模式实现 (DirectManager 优先, 反射 fallback)
├── StaManager.kt           ← STA 模式实现 (标准 WifiManager)
├── DhcpMonitor.kt          ← DHCP 状态监听 (AP 模式下检查 dnsmasq)
├── IpAddressProvider.kt    ← 获取当前设备 IP
└── WifiEventReceiver.kt    ← 系统 WiFi 状态广播监听
```

---

## 5. AP 模式启动流程

```
WifiModeController.startAp(ssid, psk)
    │
    ├─ ApManager.start(ssid, psk)
    │   ├─ wifiManager.isWifiEnabled = true
    │   │
    │   ├─ [优先] DirectManager
    │   │   ├─ directManager.directEnabled = true
    │   │   ├─ 等待 DIRECT_STATE_ENABLED 广播
    │   │   ├─ directManager.configurations → 取 SSID/PSK
    │   │   └─ directManager.startGo(config.networkId)
    │   │       └─ 等待 GROUP_CREATE_SUCCESS_ACTION
    │   │           └─ 拿到最终 SSID + PSK
    │   │
    │   └─ [fallback] WifiManager 反射
    │       ├─ 创建 WifiConfiguration(SSID, preSharedKey, WPA2)
    │       └─ 反射 setWifiApEnabled(config, true)
    │
    ├─ IpAddressProvider.waitForApIp()
    │   └─ 等待直到 IP = 192.168.122.1
    │
    ├─ DhcpMonitor.verify()
    │   ├─ pmca 设备通常自带 dnsmasq, 自动在 192.168.122.0/24 分配
    │   ├─ 验证方式: ping 192.168.122.2 成功?
    │   └─ 如果 dhcp 不可用 → 启动内置 DhcpServer (见 §9)
    │
    └─ WifiModeController.updateState(ENABLED, ip=192.168.122.1, ssid, psk)
```

---

## 6. STA 模式启动流程

```
WifiModeController.startSta(targetSsid, targetPassword)
    │
    ├─ StaManager.connect(targetSsid, targetPassword)
    │   ├─ wifiManager.isWifiEnabled = true
    │   ├─ 扫描可用网络 (可选, 先尝试直接连)
    │   ├─ 创建 WifiConfiguration
    │   │   ├─ SSID = "\"targetSsid\""
    │   │   ├─ preSharedKey = "\"password\""
    │   │   └─ WPA2 / WPA / Open 根据实际情况
    │   ├─ wifiManager.addNetwork(config) → netId
    │   └─ wifiManager.enableNetwork(netId, true)
    │
    ├─ IpAddressProvider.waitForStaIp()
    │   ├─ 监听 WIFI_STATE_CHANGED + NETWORK_STATE_CHANGED
    │   ├─ 等待 DetailedState.CONNECTED + OBTAINING_IPADDR 完成
    │   └─ 读取 wifiManager.connectionInfo.ipAddress
    │
    └─ WifiModeController.updateState(CONNECTED, ip=xxx.xxx.xxx.xxx, ssid=targetSsid)
```

---

## 7. WiFi 状态监听

PMCADemo 用 3 个 BroadcastReceiver 监听状态:

```kotlin
// 1. WiFi 开关状态
IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION)

// 2. WiFi 连接细节 (SupplicantState)
IntentFilter(WifiManager.SUPPLICANT_STATE_CHANGED_ACTION)

// 3. 网络状态 (NetworkInfo)
IntentFilter(WifiManager.NETWORK_STATE_CHANGED_ACTION)
```

我们统一用一个 `WifiEventReceiver` 处理，所有变化回调到 `WifiModeController`。

另外 DirectManager 的专属广播:

```kotlin
// Direct 开关状态
IntentFilter(DirectManager.DIRECT_STATE_CHANGED_ACTION)
// Group 创建成功
IntentFilter(DirectManager.GROUP_CREATE_SUCCESS_ACTION)
// Group 创建失败
IntentFilter(DirectManager.GROUP_CREATE_FAILURE_ACTION)
// Station 连接上 AP
IntentFilter(DirectManager.STA_CONNECTED_ACTION)
// Station 断开
IntentFilter(DirectManager.STA_DISCONNECTED_ACTION)
```

---

## 8. IP 地址获取

```kotlin
object IpAddressProvider {
    fun getCurrentIp(context: Context): String? {
        val wifiManager = context.getSystemService(WIFI_SERVICE) as WifiManager
        val info = wifiManager.connectionInfo
        if (info.networkId != -1) {
            val ipInt = info.ipAddress
            if (ipInt != 0) {
                return String.format(
                    "%d.%d.%d.%d",
                    ipInt and 0xFF,
                    (ipInt shr 8) and 0xFF,
                    (ipInt shr 16) and 0xFF,
                    (ipInt shr 24) and 0xFF
                )
            }
        }
        return null
    }
    
    suspend fun waitForIp(context: Context, timeoutMs: Long = 30000): String? {
        // 轮询 + 状态监听, 直到 getCurrentIp() 非空
    }
}
```

---

## 9. DHCP Server

### 9.1 默认情况 (不需要自己实现)

Android SoftAP 启动后，系统 dnsmasq 会自动运行作为 DHCP server:

| 项 | 值 |
|----|-----|
| 网关 | 192.168.122.1 |
| 子网 | 255.255.255.0 |
| DHCP 范围 | 192.168.122.2 - 192.168.122.254 |
| DNS | 网关自己 (192.168.122.1) |

如果我们能确认 dnsmasq 在运行，就**不需要**自己写 DHCP server。

### 9.2 Fallback: 内置轻量 DHCP Server

如果 dnsmasq 不可用，需要自己实现 DHCP。这是一个简化版的 DHCP server (DHCPv4 仅):

```kotlin
class DhcpServer(
    val gateway: String = "192.168.122.1",
    val subnetMask: String = "255.255.255.0",
    val rangeStart: String = "192.168.122.2",
    val rangeEnd: String = "192.168.122.254",
) {
    private var socket: DatagramSocket? = null
    private val leases = mutableMapOf<String, String>() // mac -> ip
    
    fun start() {
        // UDP port 67
        socket = DatagramSocket(67, InetAddress.getByName("0.0.0.0"))
        // 监听 BOOTREQUEST, 回复 BOOTREPLY
    }
    
    suspend fun listenLoop() {
        while (running) {
            val packet = receiveFromPort67()
            val request = DhcpParser.parse(packet.data)
            val response = DhcpBuilder.buildOffer(request, allocateIp(request.mac))
            socket!!.send(response.toDatagramPacket())
        }
    }
}
```

**简化策略**: 大多数 PMCA 设备的 Android ROM 都会自带 dnsmasq。
我们先验证它存在并工作，不行再 fallback 到内置 DHCP。

**验证命令** (PMCA shell): `ps -A | grep dnsmasq`

---

## 10. WiFi 模式切换时序

```
STA 模式运行中 → 切换到 AP 模式:
    │
    ├─ StaManager.disconnect()
    │   ├─ wifiManager.disconnect()
    │   └─ wifiManager.isWifiEnabled = false
    │
    ├─ wait 2s (确保 WiFi 硬件完全重置)
    │
    └─ ApManager.start() (见 §5)

AP 模式运行中 → 切换到 STA 模式:
    │
    ├─ ApManager.stop()
    │   ├─ directManager.setDirectEnabled(false)  // 如果用的 DirectManager
    │   ├─ 反射 setWifiApEnabled(null, false)      // 如果用的反射
    │   └─ wifiManager.isWifiEnabled = false
    │
    ├─ wait 2s
    │
    └─ StaManager.connect() (见 §6)
```

两种模式都不需要 WiFi 关闭 → 但切换顺序很重要。
WiFi 硬件在同一时间只能做 AP 或 STA 其中一种。

---

## 11. 配置持久化

WiFi SSID / 密码应该保存到 SharedPreferences / DataStore:

```kotlin
data class WifiConfig(
    val defaultMode: WifiMode = WifiMode.AP,
    val apSsid: String = "FotLab-PMCA",
    val apPassword: String = "fotlab1234",  // WPA2, 至少 8 字符
    val staSsid: String? = null,
    val staPassword: String? = null,
)
```

使用 Jetpack DataStore (Preferences) 持久化。

---

## 12. DirectManager vs 标准 WifiManager — 选择策略

```kotlin
class ApManager(private val context: Context) {
    
    fun start(ssid: String, psk: String): ApResult {
        // 策略 1: 先尝试 DirectManager (Sony 原生)
        if (hasDirectManager()) {
            try {
                val result = startWithDirectManager(ssid, psk)
                if (result.success) return result
            } catch (e: Exception) {
                Log.w(TAG, "DirectManager failed, falling back", e)
            }
        }
        
        // 策略 2: 反射 setWifiApEnabled
        if (canReflectAp()) {
            try {
                val result = startWithReflection(ssid, psk)
                if (result.success) return result
            } catch (e: Exception) {
                Log.w(TAG, "Reflection AP failed", e)
            }
        }
        
        return ApResult(success = false, error = "无法启动 AP 模式")
    }
    
    private fun hasDirectManager(): Boolean {
        return try {
            Class.forName("com.sony.wifi.direct.DirectManager")
            true
        } catch (_: ClassNotFoundException) {
            false
        }
    }
    
    private fun canReflectAp(): Boolean {
        return try {
            WifiManager::class.java.getDeclaredMethod(
                "setWifiApEnabled",
                WifiConfiguration::class.java,
                Boolean::class.java
            )
            true
        } catch (_: NoSuchMethodException) {
            false
        }
    }
}
```

---

## 13. 常见问题

| 问题 | 原因 | 解决 |
|------|------|------|
| WiFi AP 启动后 IP 不是 192.168.122.1 | 某些 ROM 改了 SoftAP 默认网段 | 硬编码我们需要的 IP, 用 `ip addr add` 命令设置 |
| DirectManager.startGo() 失败 | 没有 configuration (出厂未配置) | 先调 `directManager.createConfiguration()` 或找默认配置 |
| STA 模式连接不上 | 密码错误 / WPA2 vs WPA3 | 增加重试逻辑, 尝试不同的加密方式 |
| WiFi 硬件 busy | 刚切换模式, 硬件没就绪 | wait 2-5s 后重试 |
| PMCA shell 权限不足 | DirectManager 需要 system app 权限 | PMCA app 在 Sony 设备上默认有 `sharedUserId="android.uid.system"` |

---

## 变更记录

| 日期 | 变更 |
|------|------|
| 2026-12-07 | 初版，覆盖 AP/STA 双模式、DirectManager + 反射双路径、DHCP 状态 |
