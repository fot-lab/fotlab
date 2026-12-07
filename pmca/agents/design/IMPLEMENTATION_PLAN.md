# pmca 实现规划 (Plan)

> 中途如遇问题可重新规划或重构 —— 每个 Phase 之间是自然的停止/回顾点。

---

## 总原则

| # | 原则 | 说明 |
|---|------|------|
| P1 | 每个文件 **不超过 300 行** | 超过就拆分 |
| P2 | 每个包 **职责单一** | 按功能域拆分, 不按层级拆分 |
| P3 | **Java 8 语法, 编译 targetCompatibility 1.6** | API 10 运行时兼容 |
| P4 | 不引入任何外部依赖, 除 NanoHTTPD + OpenMemories stubs | 纯 java.io + java.net + android.* Framework |
| P5 | 先实现纯数据/协议层 (无 Android Context), 再实现需要 Context 的层 | 便于单元测试 |
| P6 | 每个 Phase 完成后可以独立编译通过 | build.gradle 里 flavor/variant 配置好了 |

---

## Phase 总览

```
Phase 1  util + PtpStd          ← 零 Android 依赖, 最先写
Phase 2  dcim 抽象层             ← 只依赖 util, 纯文件系统
Phase 3  transfer 层              ← 依赖 util, 纯 byte buffer (最核心协议)
Phase 4  iptp Server 核心         ← 依赖 dcim + transfer (TCP + transaction)
Phase 5  keymap + Activity        ← 依赖 util, 入口 wiring
Phase 6  mdns                     ← 依赖 util (UDP 5353)
Phase 7  wifi + UI                ← 需要 Android Context (最后写)
```

---

## Phase 1 — util + PtpStd (纯 static 类, 零依赖)

**文件清单**:

```
src/main/java/io/github/fotlab/pmca/util/
├── LittleEndianDataOutputStream.java   ← 装饰 DataOutputStream, 强制 LE
├── LittleEndianDataInputStream.java    ← 装饰 DataInputStream, 强制 LE
└── HexDump.java                        ← byte[] → hex string (调试用)

src/main/java/io/github/fotlab/pmca/iptp/command/opcodes/
└── PtpStd.java                         ← static final int opcode 常量
```

**预计工作量**: 4 个文件, ~400 行

---

## Phase 2 — dcim (只依赖 util)

**文件清单**:

```
src/main/java/io/github/fotlab/pmca/dcim/
├── DcimEntry.java                      ← static final class File / Directory
├── DcimProvider.java                   ← interface
├── FileSystemDcimProvider.java         ← java.io.File 实现
├── FileTypeMapper.java                 ← 扩展名 → PTP ObjectFormatCode
└── PtpObjectCatalog.java               ← Handle 分配 + 查询
```

**预计工作量**: 5 个文件, ~600 行

---

## Phase 3 — transfer (依赖 util, 纯 byte buffer)

**文件清单**:

```
src/main/java/io/github/fotlab/pmca/iptp/command/transfer/
├── PacketReader.java                   ← InputStream → IpPacket
├── PacketWriter.java                   ← IpPacket → OutputStream
├── DataPhaseSender.java                ← START_DATA → DATA* → END_DATA (GetObject 核心)
└── ObjectInfoBuilder.java              ← ObjectInfo / StorageInfo / DeviceInfo dataset 构造
```

**预计工作量**: 4 个文件, ~700 行

---

## Phase 4 — iptp Server 核心 (依赖 dcim + transfer)

**文件清单**:

```
src/main/java/io/github/fotlab/pmca/iptp/
├── PtpIpServer.java                    ← ServerSocket accept loop
├── PtpSessionManager.java              ← Session 生命周期
├── PtpTransaction.java                 ← 单次 transaction 状态机
└── command/
    └── PtpCommandHandler.java          ← opcode 分发 + 各 opcode 实现
```

**预计工作量**: 4 个文件, ~800 行

---

## Phase 5 — keymap + Activity wiring (依赖 util)

**文件清单**:

```
src/main/java/io/github/fotlab/pmca/keymap/
├── KeyScanCodes.java                   ← Sony 扫描码常量
├── KeymapAction.java                   ← 枚举
├── KeymapTable.java                    ← interface
├── SonyIlce7KeymapTable.java           ← 默认映射
└── CameraKeyDispatcher.java             ← 分发器

src/main/java/io/github/fotlab/pmca/iptp/
└── MainActivity.java                   ← 更新: 加入 keymap 接入点
```

**预计工作量**: 6 个文件, ~400 行

---

## Phase 6 — mdns (依赖 util)

**文件清单**:

```
src/main/java/io/github/fotlab/pmca/mdns/
├── DnsCodec.java                       ← DNS name 编解码
├── MdnsRecords.java                    ← PTR/SRV/A 记录构造
└── MdnsAnnouncer.java                  ← UDP socket + 监听 loop
```

**预计工作量**: 3 个文件, ~500 行

---

## Phase 7 — wifi + UI

**文件清单**:

```
src/main/java/io/github/fotlab/pmca/wifi/
├── WifiModeController.java
├── ApManager.java
├── StaManager.java
└── WifiEventReceiver.java

src/main/java/io/github/fotlab/pmca/ui/
├── HomeActivity.java
├── WifiSetupActivity.java
└── res/layout/*.xml (预留)
```

**预计工作量**: 4 个文件, ~600 行 (UI 先用占位 TextView)

---

## 风险点

| 风险 | 应对 |
|------|------|
| PMCA 设备上没有 JDK 8 | 等真机验证; Dockerfile 里固化 Temurin 8 |
| AGP 2.2.3 在新版 Android Studio 上报错 | 用 VS Code + command line gradle |
| OpenMemories stubs 依赖可能需要特殊 Maven 仓库 | build.gradle 里已配 jitpack.io, 若不行换 github 直接拉 |
| Sony DirectManager 反射失败 | ApManager 做双路径 fallback (DirectManager 优先, 反射 setWifiApEnabled 兜底) |
| PTP/IP GetObject 大数据流式传输内存爆 | DataPhaseSender 用 64KB chunk + FileInputStream.read() 循环, 不 load whole file |

---

## 重构阈值

每个 Phase 完成后检查:
1. 代码编译通过? (在有 JDK 8 的环境下)
2. 类职责清晰? 没有 God Class > 300 行?
3. 文件命名 / 包结构符合 gradle-independence.md §3.2?

如果任何一项不合格, 本 Phase 内立即重构, 不拖到下 Phase。

---

## 变更记录

| 日期 | 变更 |
|------|------|
| 2026-12-07 | 初版规划 |
