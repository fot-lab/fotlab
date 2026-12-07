# PMCA App 总体架构设计

> 参考: `external/PMCADemo/` (Sony PMCA Android demo), `app/` camera 模块 (PTP/IP client 实现)
> 目标: 在 Sony ILCE-7 / ILCE-7 II (及其他 PMCA 兼容相机) 上运行一个 APK,
>       将相机 DCIM 目录以**标准 PTP/IP (PIMA 15740)** 形式通过 WiFi 暴露给外部客户端。

---

## 1. 需求总览

| # | 需求 | 来源 |
|---|------|------|
| R1 | 读取设备 DCIM 目录内容, 作为 PTP 对象树对外暴露 | 用户 |
| R2 | 响应 mDNS `_ptp._tcp.local.` 发现请求 (PTP/IP 标准发现机制) | 用户 |
| R3 | 在 TCP 15740 端口实现 PTP/IP Server, 响应标准 PIMA 15740 指令 | 用户 |
| R4 | **仅使用 PIMA 15740 标准 opcode, 不实现任何厂商扩展** (Sony 0x92xx / Canon 0x91xx / Nikon 0x90xx 均不实现) | 用户 |
| R5 | WiFi AP 模式: 启动 direct wifi network, 内置 DHCP server, 客户端可连接 | 用户 |
| R6 | WiFi STA 模式: 作为 DHCP client 加入现有 WiFi 网络 | 用户 |
| R7 | 屏幕实时显示: 当前 WiFi 模式、SSID、IP 地址、连接状态 | 用户 |
| R8 | 支持相机物理按键操作导航 UI (方向键、确认、Fn、菜单等) | 用户 / PMCADemo |
| R9 | 按键映射解耦: 扫描码 → 语义动作 的映射独立可替换 | 用户 |

---

## 2. 模块划分

```
pmca/src/main/kotlin/io/github/fotlab/pmca/
├── iptp/                          ← Entry point (现有)
│   └── MainActivity.kt
├── ptp/                           ← PTP/IP Server (新增)
│   ├── PtpIpServer.kt             ← TCP server 监听 + session 管理
│   ├── PtpCommandHandler.kt       ← PIMA 15740 opcode 分发
│   ├── PtpResponses.kt            ← 标准响应码 + response 构造器
│   ├── PtpObjectHandles.kt        ← ObjectHandle 分配 / 回收 / 查找
│   ├── PtpContainer.kt            ← PTP/IP packet framing (复用 app 的)
│   └── opcodes/
│       └── PtpStd.kt              ← 标准 opcode 常量 (复用 app 的)
├── mdns/                          ← mDNS 广播 (新增)
│   ├── MdnsAnnouncer.kt           ← UDP 5353 socket + PTR/SRV/A 记录注册
│   └── MdnsRecords.kt             ← 记录构造 / 序列化
├── wifi/                          ← WiFi 管理 (新增)
│   ├── WifiModeController.kt      ← AP vs STA 模式切换
│   ├── ApManager.kt               ← SoftAP 启动 + SSID/PSK 配置
│   ├── StaManager.kt              ← WiFi client 连接管理
│   ├── DhcpServer.kt              ← 内置 DHCP server (AP 模式用)
│   └── DhcpClient.kt              ← DHCP client 状态监听 (STA 模式用)
├── dcim/                          ← DCIM 抽象层 (新增)
│   ├── DcimProvider.kt            ← 统一接口: 列目录 / 读文件 / 读 thumb
│   ├── MediaStoreDcimProvider.kt ← 基于 Android MediaStore 的实现
│   └── FileSystemDcimProvider.kt  ← 基于 java.io.File 的实现 (PMCA 设备上直接路径)
├── keymap/                        ← 按键映射 (新增)
│   ├── CameraKeyDispatcher.kt     ← 扫描码 → 语义动作 的分发器
│   ├── KeyScanCodes.kt            ← 所有已知扫描码常量定义
│   ├── KeymapTable.kt             ← 默认映射表 (可替换)
│   └── Keymap.kt                  ← 语义动作枚举
└── ui/                            ← UI 层 (新增)
    ├── HomeScreen.kt              ← 主状态显示页 (网络信息 + 操作入口)
    ├── WifiSetupScreen.kt         ← WiFi 模式选择 + SSID/密码配置
    ├── MdnsStatusScreen.kt        ← mDNS 广播状态 + 已连接客户端列表
    └── composables/               ← Camera-optimized Compose 组件
```

---

## 3. 运行时架构

```
┌─────────────────────────────────────────────────────────────────┐
│                     PMCA App (Foreground)                       │
│                                                                 │
│  ┌──────────┐   ┌─────────────┐   ┌───────────────────────────┐ │
│  │  UI Layer │──▶│  HomeScreen │──▶│  WifiSetupScreen         │ │
│  │ (Compose) │   │             │   │  MdnsStatusScreen        │ │
│  └────┬─────┘   └─────────────┘   └───────────────────────────┘ │
│       │                                                         │
│       ▼                                                         │
│  ┌───────────────────────────────────────────────────────────┐  │
│  │                    Application Layer                       │  │
│  │                                                           │  │
│  │  ┌─────────────────┐  ┌───────────────┐  ┌─────────────┐ │  │
│  │  │ PtpIpServer     │  │ MdnsAnnouncer │  │ WifiMode    │ │  │
│  │  │ (TCP 15740)     │  │ (UDP 5353)    │  │ Controller  │ │  │
│  │  └────────┬────────┘  └───────┬───────┘  └──────┬──────┘ │  │
│  │           │                   │                 │         │  │
│  │           ▼                   │                 ▼         │  │
│  │  ┌────────────────┐          │          ┌──────────────┐ │  │
│  │  │ PtpCommand     │          │          │ ApManager    │ │  │
│  │  │ Handler        │          │          │ StaManager   │ │  │
│  │  │                │          │          │ DhcpServer   │ │  │
│  │  └───────┬────────┘          │          └──────────────┘ │  │
│  │          │                   │                            │  │
│  │          ▼                   ▼                            │  │
│  │  ┌─────────────────────────────┐  ┌───────────────────┐  │  │
│  │  │     DcimProvider            │  │ CameraKeyDispatcher│  │  │
│  │  │ (MediaStore / java.io.File) │  │ (scancode → action)│  │  │
│  │  └─────────────────────────────┘  └───────────────────┘  │  │
│  └───────────────────────────────────────────────────────────┘  │
│                                                                 │
└─────────────────────────────────────────────────────────────────┘
                              │
          ┌───────────────────┼───────────────────┐
          ▼                   ▼                   ▼
┌─────────────────┐  ┌─────────────────┐  ┌─────────────────┐
│  WiFi Hardware  │  │  Camera Buttons │  │  Android OS     │
│  (AP/STA mode)  │  │  (scancodes)    │  │  MediaStore     │
└─────────────────┘  └─────────────────┘  └─────────────────┘
```

---

## 4. 启动流程

```
App Launch
    │
    ├─[1] Application.onCreate()
    │       └─ 初始化 WifiModeController
    │
    ├─[2] MainActivity.onCreate()
    │       ├─ 设置 content = HomeScreen
    │       ├─ 注册 CameraKeyDispatcher → Activity.onKeyDown/Up
    │       └─ 观察 WifiModeController 状态 → UI 重组
    │
    ├─[3] 用户选择 WiFi 模式 (HomeScreen)
    │       │
    │       ├─ AP 模式: ApManager.start()
    │       │           └─ WifiManager.setWifiEnabled(true) + startSoftAp()
    │       │           └─ DhcpServer.start() on 192.168.122.1
    │       │
    │       └─ STA 模式: StaManager.start()
    │                   └─ WifiManager.enableNetwork() + wait for IP
    │
    ├─[4] WiFi ready (IP available)
    │       ├─ MdnsAnnouncer.start()
    │       │   └─ UDP socket → advertise _ptp._tcp.local. PTR + SRV + A
    │       │
    │       └─ PtpIpServer.start()
    │           └─ ServerSocket bind 0.0.0.0:15740
    │           └─ accept loop → PtpCommandHandler per connection
    │
    └─[5] PTP Client connects
            ├─ TCP 15740 accept → PTP/IP init handshake (CIPA DC-X005 type-12, 46B)
            ├─ openSession → sessionId 分配
            ├─ getDeviceInfo → 返回设备能力 (标准 opcode 列表)
            ├─ getStorageIds → 返回 DCIM 作为单一存储
            ├─ getObjectHandles → 枚举文件树
            ├─ getObjectInfo → 返回 ObjectInfo dataset
            └─ getObject → START_DATA + DATA* + END_DATA 流式传输文件
```

---

## 5. 关键技术决策

### 5.1 PTP/IP server 实现复用方向

主 `app/` 模块有完整的 PTP/IP **client** 实现 (`IpHandshake.kt`, `IpPtpTransport.kt`, `PtpContainer.kt`, `opcode/PtpStd.kt`)。
Server 端需要复用 **opcode 定义** 和 **packet framing** (`PtpContainer`)，但 **transaction 状态机** 需要独立实现：

| 组件 | 复用 | 重写 | 说明 |
|------|------|------|------|
| `opcode/PtpStd.kt` | ✅ | — | opcode 常量完全对称 |
| `PtpContainer.kt` | ✅ | — | packet 序列化 / 反序列化 |
| `PtpIpType` | ✅ | — | type-12 packet 类型常量 |
| `IpHandshake.kt` | — | ✅ | server 端 init handshake (被动应答) |
| `IpPtpTransport.kt` | — | ✅ | server 端 transaction loop |
| `PtpSession.kt` | — | ✅ | server 端 session 管理 (open/close) |

复用方式: 将 `protocol/opcode/` 和 `PtpContainer.kt` 抽取为独立 module (`fotlab-ptp-protocol` 或直接依赖主 app module)，pmca 和 app 都依赖它。
如果不想拆 module，pmca 模块可以直接复制这些文件 — 它们是纯数据类，无 Android 依赖。

### 5.2 mDNS 实现

主 `app/` 有 `MdnsProbe.kt` (client 端查询)。Server 端需要一个 **announcer** — 在 UDP 5353 socket 上主动响应 `_ptp._tcp.local.` 的 PTR 查询。

两种实现路径:
- **A. 纯 Kotlin 自实现** (推荐): 参考 `MdnsProbe.kt` 的 DNS name 编解码逻辑，写一个 Announcer 监听 socket 并发送响应。代码量小 (~300 行)，无外部依赖。
- **B. 使用 JmDNS**: 成熟的 mDNS 库，但增加依赖体积。对于只广播一个服务来说过于重量级。

采用 **A** 方案，与主 app 的 client 端对称。

### 5.3 WiFi AP 模式

PMCA 设备 (Sony ILCE-7 系列) 有两种 WiFi AP API:

| API | 包 | 用途 | PMCADemo 示例 |
|-----|-----|------|--------------|
| `android.net.wifi.WifiManager` | 标准 Android | 普通 WiFi STA + SoftAP (hide) | `WifiActivity.java` |
| `com.sony.wifi.direct.DirectManager` | Sony 私有 | Sony WiFi Direct / AP | `WifiDirectActivity.java` |

**策略**:
1. 优先尝试 `DirectManager` (Sony 设备原生支持)，获取 SSID/PSK 格式配置
2. fallback 到反射调用 `WifiManager.setWifiApEnabled()` (旧 Android API)
3. 两种方式都要设置固定 IP: `192.168.122.1` (这是 Android 标准 SoftAP 网关地址)

### 5.4 DHCP Server

Android WiFi AP 启动后，系统自带的 dnsmasq 会自动作为 DHCP server 运行。
`192.168.122.1` / `255.255.255.0` / 租约 `192.168.122.2 - 192.168.122.254` 是 Android 默认配置。

**我们需要做什么:**
- 通常不需要自己写 DHCP server — Android 自带
- 但需要**确认** IP 地址范围正确，且网关可达
- 某些自定义 ROM / PMCA 设备可能关闭了 dnsmasq — 此时需要内置一个轻量 DHCP server

### 5.5 DCIM 数据来源

PMCA 设备上的 DCIM 路径: `/mnt/sdcard/DCIM/` 或通过 `Environment.getExternalStoragePublicDirectory(DIRECTORY_DCIM)` 获取。

三种数据访问方式:
| 方式 | 优点 | 缺点 | 适用场景 |
|------|------|------|---------|
| `java.io.File` | 直接, 无权限问题 | 不感知 MediaStore 数据库 | PMCA root shell |
| `MediaStore` | 标准 Android API | 需要 READ_MEDIA_IMAGES | 普通 Android app |
| `SAF` | 框架推荐 | URI 转换开销大 | Android 13+ |

PMCA app 在 root shell 环境运行时, `java.io.File` 最可靠。设计时 `DcimProvider` 接口抽象，底层实现可替换。

### 5.6 按键映射

参考 PMCADemo `BaseActivity.java`:
```java
switch (event.getScanCode()) {
    case ScalarInput.ISV_KEY_UP:    return onUpKeyDown();
    case ScalarInput.ISV_KEY_DOWN:  return onDownKeyDown();
    case ScalarInput.ISV_KEY_ENTER: return onEnterKeyDown();
    // ... 共 ~25 个 case
}
```

PMCADemo 用 `com.sony.scalar.sysutil.ScalarInput` 常量。我们需要:
1. 定义独立的 `KeyScanCodes.kt` 包含所有扫描码常量
2. `CameraKeyDispatcher` 做扫描码 → 语义动作 映射
3. `KeymapTable` 接口 + 默认实现，方便替换
4. `Keymap` 枚举定义高层语义 (NAV_UP, NAV_DOWN, SELECT, BACK 等)

解耦: UI 层只监听 `Keymap` 枚举事件，不关心底层扫描码。不同相机型号只需换一个 `KeymapTable` 实现。

---

## 6. PTP/IP Server 能力清单 (仅标准 opcode)

以下是我们的 PTP server 必须实现的 **PIMA 15740 标准** opcode:

| Opcode | 名称 | 方向 | 必须? | 说明 |
|--------|------|------|-------|------|
| 0x1001 | GetDeviceInfo | R → I | ✅ | 返回设备能力描述 |
| 0x1002 | OpenSession | I → R | ✅ | 打开会话 |
| 0x1003 | CloseSession | I → R | ✅ | 关闭会话 |
| 0x1004 | GetStorageIDs | R → I | ✅ | 返回可用存储 ID |
| 0x1005 | GetStorageInfo | R → I | ✅ | 返回存储详细信息 |
| 0x1006 | GetNumObjects | R → I | ✅ | 目录下对象数量 |
| 0x1007 | GetObjectHandles | R → I | ✅ | 对象句柄列表 |
| 0x1008 | GetObjectInfo | R → I | ✅ | 对象元数据 (ObjectInfo dataset) |
| 0x1009 | GetObject | I → R → I | ✅ | 流式传输对象数据 |
| 0x100A | GetThumb | R → I | ⚠️ 可选 | 缩略图 (无则返回 OPERATION_NOT_SUPPORTED) |
| 0x100B | DeleteObject | R → I | ❌ | 只读设备，不支持 |
| 0x100C | SendObjectInfo | R → I | ❌ | 不支持写入 |
| 0x100D | SendObject | I → R → I | ❌ | 不支持写入 |
| 0x101B | GetPartialObject | I → R → I | ⚠️ 可选 | 大文件分块传输 |

Vendor opcodes (0x90xx / 0x91xx / 0x92xx / 0xD2xx / 0xDFxx) → 统一返回 `OPERATION_NOT_SUPPORTED` (0x2005)。

---

## 7. AndroidManifest 权限需求

```xml
<!-- WiFi AP/STA 控制 -->
<uses-permission android:name="android.permission.ACCESS_WIFI_STATE" />
<uses-permission android:name="android.permission.CHANGE_WIFI_STATE" />
<uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />

<!-- 存储访问 -->
<uses-permission android:name="android.permission.READ_EXTERNAL_STORAGE"
                 android:maxSdkVersion="32" />
<uses-permission android:name="android.permission.READ_MEDIA_IMAGES" />
<uses-permission android:name="android.permission.READ_MEDIA_VIDEO" />

<!-- 网络 socket -->
<uses-permission android:name="android.permission.INTERNET" />

<!-- Android 13+ POST_NOTIFICATIONS (前台服务) -->
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
```

---

## 8. 前台服务 (Foreground Service)

PTP/IP server 和 mDNS announcer 需要持续运行，不能在 Activity 销毁后停止。
使用 Android Foreground Service 保持存活:

| 组件 | 服务类型 | 说明 |
|------|---------|------|
| `PtpServerService` | `type="specialUse"` | 长连接 TCP server |
| `MdnsAnnouncerService` | 可合并到 PtpServerService | 广播生命周期跟随 PTP server |
| `WifiMonitorService` | 可合并到 PtpServerService | WiFi 状态变化监听 |

所有服务合并为一个 `PtpServerService`，根据 `WifiModeController` 状态启停内部组件。

---

## 9. 与主 app (fotlab) 的集成点

主 app 已经是 PTP/IP **client**。pmca 模块是 **server**。两者完全独立：

| 维度 | fotlab (主 app) | pmca |
|------|----------------|------|
| 角色 | 连接到外部相机 | 被外部客户端连接 |
| mDNS | 查询 `_ptp._tcp.local.` | 广播 `_ptp._tcp.local.` |
| TCP 15740 | connect() | ServerSocket bind() |
| 数据流 | READ from camera filesystem | WRITE to PTP client |

共享代码可以放在一个独立的 `ptp-protocol` module 里。

---

## 10. 开发阶段规划

| 阶段 | 目标 | 交付物 |
|------|------|--------|
| P0 | **骨架 + 编译通过** | pmca module 可编译，Compose 首页显示网络信息，按键事件可捕获 |
| P1 | **WiFi 子系统** | AP + STA 模式切换正常，DHCP 自动分配，IP 显示 |
| P2 | **mDNS 广播** | PTP client (如 fotlab 主 app) 能发现本设备 |
| P3 | **PTP/IP server (读)** | 实现 GetDeviceInfo → OpenSession → GetStorageIDs → GetObjectHandles → GetObjectInfo → GetObject 全链路 |
| P4 | **可靠性 + 鲁棒性** | 多客户端并发、异常恢复、连接状态 UI 更新、退出清理 |
| P5 | **增强** | GetThumb、GetPartialObject、前台服务持久化 |

---

## 变更记录

| 日期 | 变更 |
|------|------|
| 2026-12-07 | 初版，基于用户需求 + PMCADemo + 主 app 已有实现编写 |
