# pmca Gradle 独立工程 & 代码目录结构

> **核心约束**: pmca 是与 fotlab 主工程**完全无关**的独立 Gradle 工程。禁止污染主项目。

---

## 1. 为什么必须独立

ilce7m1 flavor 目标设备是 Sony ILCE-7 / ILCE-7 II，运行 **Android 2.3.7 (API Level 10)**。

主 fotlab 工程使用 AGP 8.7.3 + Kotlin 2.0.21 + Java 17。AGP 8.x 强制 minSdk >= 21，Kotlin 2.x 强制 jvmTarget >= 1.8。

**没有任何 workaround 能让这两套工具链在同一个 Gradle 工程里共存**。Gradle plugin classpath 无法隔离两个 AGP 版本。Gradle 2.14.1 (AGP 2.2.3 需要) 和 Gradle 8.14.5 (主工程) 也不能同时运行。

因此 pmca 必须作为独立 Gradle root project 存在于 `pmca/` 目录下。

---

## 2. 禁止污染主项目的规定

### 2.1 Gradle 层（硬隔离）

| 禁止 | 原因 |
|------|------|
| 在主 `settings.gradle.kts` 里写 `include(":pmca")` | AGP 2.2.3 (pmca) 和 AGP 8.7.3 (主) 冲突，同 Gradle classpath 无法共存 |
| 在主工程 `build.gradle.kts` 里对 `pmca/` 做任何 `subproject {}` 操作 | 同上 |
| pmca 依赖主 app 的任何 module (`implementation project(':app')`) | pmca 在 API 10 下连 Kotlin/Compose/AndroidX 都不能用，依赖主 app 的代码没有意义 |
| 在主工程里调用 pmca 的 Gradle task | 必须 `cd pmca` 后独立执行 |

### 2.2 代码层（物理隔离）

| 禁止 | 原因 |
|------|------|
| pmca 代码放在 `app/src/` 下 | API 10 的代码和 API 36 的代码不能在同一个 Gradle source set 编译 |
| pmca import 主 app 的 Kotlin 类 | API 10 环境下 Kotlin 2.x 字节码无法运行 |
| 主 app import pmca 的 Java 类 | pmca 可能依赖 Sony PMCA 私有 API (DirectManager, ScalarInput)，主 app 的 client 端不需要这些 |
| 两者共享 `ptp-protocol` module | PTP/IP protocol 层在主 app 是 Kotlin (client 端)，pmca 是 Java (server 端)。语法差异大，复制一份 (~500 行纯数据类) 比拆 module 简单可靠 |

### 2.3 CI 层（流程隔离）

| 规定 | 说明 |
|------|------|
| pmca_build.yaml **不复用** build_gradle.yaml | build_gradle.yaml 硬绑 JDK 17 + API 36 + Gradle 8.14.5，与 pmca 的 JDK 8 + API 10 + Gradle 2.14.1 完全互斥 |
| pmca workflow 全程 `cd pmca` 执行 Gradle | pmca/ 是独立 Gradle root，在仓库根目录跑 Gradle 找不到它的 settings.gradle |
| pmca_build.yaml 的 path filter 只匹配 `pmca/**` | 主工程 build.yaml 也应该反向排除 `pmca/**` (见 ACTION.md) |

### 2.4 唯一允许的共享

| 允许 | 说明 |
|------|------|
| pmca 放在同一个 git 仓库里 | 只是物理位置共享，不产生 Gradle 依赖 |
| pmca 引用主 app 的设计文档作为参考 | pmca/agents/design/ 可以引用 `app/` 下的 client 实现作为 server 端的协议参考 |
| pmca 放在同一个 CI runner 上 | 同一台机器上可以并行跑两个独立 Gradle daemon |

---

## 3. pmca 代码目录结构

### 3.1 根目录布局

```
pmca/                                          ← 独立 Gradle root project
│
│  ├── settings.gradle                         ← Groovy DSL, 声明 rootProject.name = "pmca"
│  ├── build.gradle                            ← AGP 2.2.3, compileSdk 10, Java 1.6
│  ├── gradle.properties                       ← pmca 专属 JVM args
│  └── gradle/wrapper/
│      └── gradle-wrapper.properties           ← Gradle 2.14.1
│
│  ├── agents/                                 ← 设计文档 (不参与编译)
│  │   └── design/
│  │       ├── architecture.md
│  │       ├── toolchain-ilce7m1.md
│  │       ├── gradle-independence.md          ← 本文件
│  │       ├── ptp-ip-server.md
│  │       ├── transfer-layer.md
│  │       ├── mdns-announcer.md
│  │       ├── wifi-manager.md
│  │       ├── dcim-provider.md
│  │       ├── keymap.md
│  │       └── ui.md
│  │
│  ├── src/                                    ← 源码
│  │   ├── main/
│  │   │   ├── AndroidManifest.xml
│  │   │   ├── java/io/github/fotlab/pmca/    ← 下文 §3.2 详解
│  │   │   ├── res/                            ← (预留) layout/drawable/values
│  │   │   ├── aidl/                           ← (预留)
│  │   │   └── assets/                         ← (预留)
│  │   │
│  │   ├── ilce7m1/                            ← flavor source set (ILCE-7 / ILCE-7 a)
│  │   │   └── java/io/github/fotlab/pmca/    ← 覆盖 main/ 下的类
│  │   │
│  │   └── ilce7m2/                            ← flavor source set (placeholder, variantFilter 排除)
│  │       └── java/io/github/fotlab/pmca/
│  │
│  └── docker-toolchain/                       ← (预留) Docker 构建环境
│
└── [仓库根]                                    ← 主 fotlab 工程, 没有 pmca 的任何 include
```

### 3.2 src/main/java 包结构

所有源代码放在 `io.github.fotlab.pmca` 包下。不使用 Kotlin 2.x (API 10 不兼容)，全部用 Java 8 语法 (编译为 Java 6 字节码)。

按**功能领域**拆分包，而不是按层级拆分。每个包是一个相对独立的功能模块:

```
src/main/java/io/github/fotlab/pmca/
│
├── iptp/                                     ← Entry Point + PTP/IP Server
│   ├── MainActivity.java                     ← Activity, 物理按键入口
│   ├── PtpServerService.java                 ← Android Service (可选)
│   ├── PtpIpServer.java                      ← TCP 15740 监听 + 连接调度
│   ├── PtpSessionManager.java                ← Session 生命周期
│   ├── PtpTransaction.java                   ← 单次 transaction 状态机
│   └── command/
│       ├── PtpCommandHandler.java            ← opcode 分发
│       ├── PtpResponseBuilder.java           ← 标准 response 构造 (静态方法)
│       ├── opcodes/
│       │   └── PtpStd.java                   ← 标准 opcode 常量 (全部是 static final int)
│       └── transfer/
│           ├── PacketReader.java            ← 从 InputStream 读 PTP/IP packet
│           ├── PacketWriter.java            ← 写 PTP/IP packet 到 OutputStream
│           ├── DataPhaseSender.java          ← START_DATA → DATA* → END_DATA → RESPONSE
│           └── ObjectInfoBuilder.java        ← ObjectInfo / StorageInfo / DeviceInfo dataset 构造
│
├── mdns/                                      ← mDNS 服务广播 (UDP 5353)
│   ├── MdnsAnnouncer.java                    ← 主动 announcement + 被动查询响应
│   ├── MdnsRecords.java                      ← PTR / SRV / A 记录构造与序列化
│   └── DnsCodec.java                         ← DNS name 编解码 (长度前缀 + 压缩指针)
│
├── wifi/                                      ← WiFi 管理 (AP + STA)
│   ├── WifiModeController.java               ← 对外统一入口 + 状态机
│   ├── ApManager.java                        ← AP 模式 (DirectManager 优先 + 反射 fallback)
│   ├── StaManager.java                       ← STA 模式 (WifiManager)
│   ├── IpAddressProvider.java                ← 获取当前设备 IP
│   └── WifiEventReceiver.java                ← BroadcastReceiver (WiFi 状态监听)
│
├── dcim/                                      ← DCIM 抽象层
│   ├── DcimProvider.java                     ← 接口
│   ├── FileSystemDcimProvider.java           ← java.io.File 实现
│   ├── DcimEntry.java                        ← File / Directory 数据类 (static final class)
│   ├── PtpObjectCatalog.java                 ← ObjectHandle ↔ DcimEntry 映射
│   └── FileTypeMapper.java                   ← 扩展名 → MIME → PTP ObjectFormatCode
│
├── keymap/                                    ← 按键映射 (scancode → 语义动作)
│   ├── KeyScanCodes.java                     ← 所有 Sony 扫描码常量
│   ├── KeymapAction.java                     ← 语义动作枚举 (NAV_UP, SELECT, BACK ...)
│   ├── KeymapTable.java                      ← 映射表接口
│   ├── SonyIlce7KeymapTable.java             ← ILCE-7 / ILCE-7 a 默认映射
│   └── CameraKeyDispatcher.java             ← 分发器 (onKeyDown/onKeyUp → Action)
│
├── ui/                                        ← UI 层 (传统 View, 无 Compose)
│   ├── HomeActivity.java                     ← 主屏幕: WiFi 状态 + 操作入口
│   ├── WifiSetupActivity.java                ← WiFi 模式选择
│   ├── MdnsStatusActivity.java               ← mDNS 状态 + 客户端列表
│   └── LogActivity.java                      ← PTP 运行日志
│
└── util/                                      ← 通用工具 (不属于任何领域)
    ├── HexDump.java                          ← byte[] → hex 字符串 (日志调试)
    ├── LittleEndianDataOutputStream.java     ← LE 写入辅助 (包装 DataOutputStream)
    └── LittleEndianDataInputStream.java      ← LE 读取辅助
```

### 3.3 领域依赖关系

```
                ┌────────────────────┐
                │    iptp (PTP/IP)   │ ← 核心领域, 依赖 dcim 和 transfer
                └──┬───┬───┬─────────┘
                   │   │   │
         ┌─────────┘   │   └──────────┐
         ▼             ▼              ▼
  ┌──────────┐  ┌────────────┐  ┌───────────┐
  │   dcim   │  │  transfer   │  │    mdns   │
  │ (DCIM    │  │  (packet    │  │  (UDP 5353)│
  │  抽象层) │  │   framing)  │  └───────┬───┘
  └──────────┘  └────────────┘          │
                                        │
              ┌─────────────────────────┘
              ▼
       ┌──────────┐    ┌──────────┐    ┌───────────┐
       │   wifi   │    │  keymap  │    │    ui     │
       │  (WiFi)   │    │  (按键)  │    │  (View)   │
       └─────┬────┘    └────┬─────┘    └───────────┘
             │              │               ▲
             └──────────────┼───────────────┘
                            │
                     ┌──────┴──────┐
                     │    util     │
                     │  (工具类)   │
                     └─────────────┘
```

**依赖规则**:
- `iptp` 可以依赖 `dcim` 和 `util`，**不能**依赖 `ui` 或 `keymap`
- `transfer` 是 `iptp` 的**子包**，不独立，只被 PtpIpServer / PtpTransaction 调用
- `mdns` 可以依赖 `wifi` (取 IP 地址) 和 `util`
- `wifi` 可以依赖 `util`
- `keymap` 只依赖 `util`
- `ui` 可以依赖所有其他包 (它是最顶层的装配层)
- `util` 是叶子，不依赖任何领域包

---

## 4. Flavor source set 覆盖

每个 flavor 在 `src/<flavor>/java/io/github/fotlab/pmca/` 下放与 main 同包名的类。AGP 会自动合并，flavor 版本覆盖 main 版本:

```
src/ilce7m1/java/io/github/fotlab/pmca/
├── keymap/
│   └── Ilce7M1KeymapTable.java          ← 覆盖 main/keymap/SonyIlce7KeymapTable.java
├── wifi/
│   └── Ilce7M1WifiCapabilities.java     ← ILCE-7 专属 WiFi 能力 (DirectManager 版本差异)
└── dcim/
    └── Ilce7M1DcimProvider.java         ← ILCE-7 专属 DCIM 路径 (/mnt/sdcard/DCIM vs others)
```

**Flavor 切换入口**: 在 main 的某个 Application 或工厂类里，用类加载 `Class.forName("io.github.fotlab.pmca.$FLAVOR_SPECIFIC_CLASS")` 来按需加载 flavor 专属实现。

---

## 5. 文件命名约定

| 类型 | 命名规则 | 示例 |
|------|---------|------|
| Activity | `{ScreenName}Activity.java` | `HomeActivity.java` |
| Service | `{Name}Service.java` | `PtpServerService.java` |
| Manager/Controller | `{Name}Manager.java` / `{Name}Controller.java` | `ApManager.java`, `WifiModeController.java` |
| 接口 | `{Name}Provider.java` / `{Name}Table.java` | `DcimProvider.java`, `KeymapTable.java` |
| 枚举 | `{Name}Action.java` / `{Name}State.java` | `KeymapAction.java`, `WifiState.java` |
| 工具 | `{Name}Util.java` / `{Name}Codec.java` | `HexDump.java`, `DnsCodec.java` |
| 数据类 | `{Name}Entry.java` / `{Name}Info.java` | `DcimEntry.java`, `WifiInfo.java` |
| 常量类 | `{Name}Constants.java` | `KeyScanCodes.java`, `PtpStd.java` |

**不用后缀的**: `PtpIpServer.java` (Server 就是 server), `MdnsAnnouncer.java` (Announcer 就是 announcer)。

---

## 6. Java 6 兼容注意事项

| 不可用 | 替代方案 |
|--------|---------|
| Kotlin | 全部用 Java 8 语法, 编译 targetCompatibility = 1.6 |
| try-with-resources | try-finally |
| lambda | 匿名 inner class |
| 方法引用 | 匿名 inner class |
| Optional / Stream | 自己写 null check / for 循环 |
| java.util.concurrent.CompletableFuture | Future + Executor |
| java.time.* | java.util.Date + SimpleDateFormat |
| java.nio.file.* | java.io.File |
| AndroidX (所有) | android.* Framework API |
| Coroutines | HandlerThread + Handler |
| ViewBinding / DataBinding | findViewById |
| Compose | android.view.View + XML layout |
| DataStore | SharedPreferences |
| Room | android.database.sqlite.SQLiteDatabase |

---

## 7. 外部依赖（仅限 Java 6 兼容的）

| 依赖 | 版本 | 说明 |
|------|------|------|
| NanoHTTPD | 2.3.1 | pmcademo 已用, 纯 Java 6 |
| OpenMemories Framework stubs | -SNAPSHOT | Sony PMCA API 编译桩, compileOnly |

**禁止添加的**:
- 任何 AndroidX / Jetpack 库
- 任何 Kotlin 库
- 任何 RxJava / Coroutines
- 任何 jcenter() 仓库 (已关闭)

---

## 8. 构建命令速查

```bash
# 必须在 pmca/ 目录下执行
cd pmca

# 确保 JAVA_HOME 指向 JDK 8
export JAVA_HOME=/path/to/jdk8

# 构建 ilce7m1 debug
gradle assembleIlce7m1Debug

# 构建 ilce7m1 release
gradle assembleIlce7m1Release

# 看已识别的 flavor / variant
gradle tasks --all

# 清理
gradle clean
```

**永远不要**在仓库根目录跑 `gradle :pmca:*` — 主工程 settings.gradle.kts 不 include pmca。

---

## 变更记录

| 日期 | 变更 |
|------|------|
| 2026-12-07 | 初版。定义 pmca 独立 Gradle 工程与主项目隔离规则、完整 Java 源码包结构、依赖方向、flavor 覆盖、Java 6 兼容约束 |
