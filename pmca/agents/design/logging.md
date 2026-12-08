# 日志等级设计（RFC 5424 severity）

> 参考：RFC 5424 §6.2.1 Table 2 — Syslog Severity / PRIVAL。
> 代码落点：`pmca/src/main/java/io/github/fotlab/pmca/server/{ServerEvent,ServerLog}.java`。

---

## 1. 为什么借 RFC 5424 的等级表

PMCA 上**没有 syslogd、没有网络日志通道、也不发 syslog 报文**——我们只借这套**语义**，不实现协议（不写 PRI、不写结构化数据、不做转发）。

借它的理由只有一个：等级编号有现成的、外部可查的定义，后来的人不必猜"我们的 3 级是什么意思"。

## 2. 八级定义与单字母简写（FACEWNID）

RFC 5424 的 severity 是 **0 最严重 → 7 最不严重**（数值越小越紧急），我们原样沿用编号，只把名称换成首字母书写：

| 编号 | RFC 5424 名称 | 简写 | 名称（本仓） | 含义 |
|:---:|---|:---:|---|---|
| 0 | Emergency | **F** | fatal | 系统不可用。进程级灾难，App 已无法继续 |
| 1 | Alert | **A** | alert | 必须立即处理，否则将不可用 |
| 2 | Critical | **C** | critical | 关键条件失败，核心功能已不可用 |
| 3 | Error | **E** | error | 单个操作失败，App 仍可继续 |
| 4 | Warning | **W** | warn | 异常但已降级/兜底，继续运行 |
| 5 | Notice | **N** | notice | 正常但值得注意的状态变化 |
| 6 | Informational | **I** | info | 阶段里程碑、正常过程记录 |
| 7 | Debug | **D** | debug | 排障细节，**唯一可以随时删除**的级别 |

**简写串 = `FACEWNID`**（编号 0→7 顺序）。两点说明：

- **Emergency 用 `F` 而不是 `E`**：Emergency 与 Error 首字母都是 E，混用就失去了简写的意义。取 fatal 的首字母 `F` 作区分，这也是业界（如 Android `Log.wtf`、多数 logger）对 "最严重一级" 的惯用写法。
- 简写是**单字母、大写、用方括号包裹、不补空格**，屏上排在整行最前（`[I] 14:32:05 …`）；记录形态里则是 `<PRI>` 数字。详见 §5。

## 3. pmca-iptp 只用 4 级：E / W / I / D

**本应用只使用 `E`(3)、`W`(4)、`I`(6)、`D`(7) 四个等级。`F`/`A`/`C`/`N` 保留定义但不在本应用出现。**

理由：

1. **屏幕太小**：ILCE-7 LCD 的日志面板只能同时显示个位数的整行（`ui.md §0`），等级越细，读的人越要在脑内做一次"这级到底算不算要管"的换算。四档已经能覆盖"要不要停下来看"的全部决策——E 要管，W 知道就行，I 是过程，D 是排障。
2. **没有分级过滤 UI**：既然不能按级别过滤/染色，多加两个级别只增加噪声，不增加信息。
3. **失败已由状态机表达**：真正的"系统不可用"在界面上表现为 `BridgeState.WifiPhase.FAILED` / 红色状态行，不需要再造一个 `F` 文案重复表达。真要写，`F` 场景本应用也不该继续跑（会走 `Thread.setDefaultUncaughtExceptionHandler` → `System.exit(0)`，见 `iptp/MainActivity.java`）。

`ServerLog` 因此**只暴露 4 个 emit 方法**：`error / warn / info / debug`。没有 `fatal / alert / critical / notice` 方法——不是漏了，是刻意不提供入口，避免有人先写进去再讨论"要不要显示"。

### 使用约定

| 级别 | 什么时候用 | 例子 |
|---|---|---|
| **E** | 用户期待的动作失败了，且不会自动恢复 | `AP mode FAILED — Group create failed`、`DirectManager service not found` |
| **W** | 失败了但有兜底、或状态可疑仍在继续 | `setDirectEnabled(true) returned false, isDirectEnabled=true`、`WifiManager unavailable — trying DirectManager alone` |
| **I** | 阶段里程碑、状态迁移、连接事件 | `radio state → ENABLED`、`Group created SSID=… IP=…`、`Client joined AP: …` |
| **D** | 排障细节，可整条删除而无副作用 | 报文级细节、逐次轮询结果 |

判据一句话：**删掉这一行，会不会有人无法判断"刚才那步到底成了没有"？** 会 → 至少 `I`；不会 → `D`。

## 4. 代码表示

`ServerEvent` 里等级是 `int`，取值即 RFC 5424 编号：

```java
public static final int LEVEL_FATAL    = 0;   // F — 本应用不使用
public static final int LEVEL_ALERT    = 1;   // A — 本应用不使用
public static final int LEVEL_CRITICAL = 2;   // C — 本应用不使用
public static final int LEVEL_ERROR    = 3;   // E
public static final int LEVEL_WARN     = 4;   // W
public static final int LEVEL_NOTICE   = 5;   // N — 本应用不使用
public static final int LEVEL_INFO     = 6;   // I
public static final int LEVEL_DEBUG    = 7;   // D
```

用 `int` 而非 `enum` 的原因：等级要跟着每一条事件穿过网络/线程边界，`int` 是零成本的；而且它现在**与 RFC 编号一一对应**，任何外部工具看到 `3` 都知道是 error。

⚠️ **注意编号方向**：数值**越小越严重**（与 RFC 一致）。任何"取最小/最大等级"的过滤逻辑都要按这个方向写，不要沿用"1=最轻"的旧习惯。

## 5. 打印格式

## 5.1 顺序来自 RFC 5424 的头部字段

RFC 5424 报文头完整顺序是：

```
<PRI> VERSION TIMESTAMP HOSTNAME APP-NAME PROCID MSGID STRUCTURED-DATA MSG
```

我们**保留顺序、裁掉字段**：只留 `PRI + TIMESTAMP + (APP-NAME) + MSG`。而且同一条事件有**两种呈现**——写记录用完整字段，上屏用简化字段。

### 5.1 两种呈现，一张对照表

| 字段 | RFC 5424 | 记录（`format()`） | 屏上（`formatDisplay()`） |
|---|---|---|---|
| 优先级 | `<PRI>`（facility×8+severity 数字） | `<3>`、`<4>`、`<6>`、`<7>`，**数字** | `[E]`、`[W]`、`[I]`、`[D]`，**方括号单字母**（`FACEWNID` 之一） |
| 版本号 | VERSION | 省略（恒为 1） | — |
| 时间戳 | TIMESTAMP（ISO 8601 带偏移） | `2026-12-08T14:32:05.123+0800`，**完整** | `14:32:05`，**只到秒** |
| 主机名 | HOSTNAME | 省略（只有一个设备） | — |
| 应用名 | APP-NAME | `WiFi` / `PTP` / `mDNS` / `DCIM` / `UI`，模块名 | **不显示**（只留在记录里） |
| 进程号 / 消息号 / 结构化数据 | PROCID / MSGID / STRUCTURED-DATA | 省略（无 syslog 消费者会解析） | — |
| 正文 | MSG | 原文 | 原文 |

### 5.2 记录形态（留存，暂未落盘）

```
<3> 2026-12-08T14:32:05.123+0800 WiFi AP mode FAILED — Group create failed
 ↑    ↑                          ↑    ↑
 │    │                          │    └── MSG
 │    │                          └─────── APP-NAME（记录里保留）
 │    └────────────────────────────────── TIMESTAMP：完整 ISO 8601，带毫秒与时区
 └─────────────────────────────────────── PRI：severity 数字 + facility 0
```

- **记录里的 PRI 是数字，不是字母。** 任何 syslog 读者看到 `<3>` 就知道是 error；字母 `E` 是屏幕空间受限时的产物，不属于 PRI 语法。
- 时间戳两处简化，都在这里说明：① 时区偏移写成 `+0800` 而不是 RFC 要求的 `+08:00`（带冒号的 `XXX` 是 Java 7 的 pattern，本机 Dalvik 不支持）；② 时区取设备默认，不写死。
- 目前**没有真正的写文件 sink**（PMCA 上写 SD 卡有风险，见 `ServerLog` 类注释），`format()` 保留下来是为了将来接 sink 或抓真机日志时直接可用。

### 5.3 屏上形态

```
[L] HH:MM:SS message
 ↑  ↑
 │  └── 简化时间戳，24 小时制，无日期无毫秒
 └───── 单字母优先级，方括号包裹：F A C E W N I D
```

实例：

```
[I] 14:32:05 OpenSession tid=42
[E] 14:32:06 AP mode FAILED — Group create failed
[I] 14:32:07 radio state → ENABLED
```

规则：

- **优先级在最前，方括号包裹**，与 syslog 的 `<PRI>` 位置一致；尖括号换方括号、数字换单字母。加方括号的实理由是：裸的 `I 14:32:05 …` 开头那个 `I` 极易被读成单词的首字母，方括号把这一列钉住，竖着扫一眼就能挑出哪几行是 `[E]`。
- **不显示 APP-NAME**。原因很实际：3 寸屏整行约 30 字符，模块名（5–6 字符）就是两个词的空间；而"哪一行是谁写的"在 AP 启动这条主线上几乎总是能从消息内容读出来（`radio state → …`、`Group created …`）。需要模块名时看记录形态，那才是给机器/排障用的。
- 优先级、时间戳、消息之间各一个空格，无其它分隔符。
- 时间只到秒：同一条日志里出现亚秒级时间戳，屏上也读不出差别。

> 兼容性说明：早期版本的屏上格式是 `HH:MM:SS [SRC] LEVEL message`（模块在前、时间在先），中间还短暂用过不带括号的 `L HH:MM:SS message`。两者均已作废，屏上现在是 `[L] HH:MM:SS message`。

## 6. 与既有文档的关系

- 面板能显示多少行、怎么贴底对齐：`pmca/agents/design/ui.md §0`。
- AP 启动链路上每一步用哪个等级输出（探针表）：`pmca/agents/design/ui.md §0.1.3`。
- API 可用性证据（哪些类在 PMCA 上被验证过）：`pmca/agents/review/PMCA-API-COMPLIANCE.md`。

---

## Change History

- 2026-12-08: 初版。定义借自 RFC 5424 §6.2.1 的 8 级 severity（0–7）与 `FACEWNID` 单字母简写；声明 pmca-iptp 只用 `E/W/I/D` 四级并说明理由；`ServerEvent.format()` 由 `[ERROR]`/`[INFO]` 全称改为单字母。
- 2026-12-08: **记录与显示分离**。`ServerEvent` 现在有两条渲染路径：`format()` 是记录形态 `<PRI> TIMESTAMP APP-NAME MSG`（PRI 为数字、时间戳为完整 ISO 8601 带毫秒与 `+0800` 偏移、保留模块名，为将来接文件/syslog sink 预留，当前不落盘）；`formatDisplay()` 是屏上形态（优先级在最前、时间只到秒、不显示模块名）。`MainActivity` 的日志面板改用 `formatDisplay()`。§5 重写为 §5.1 字段对照表 + §5.2 记录形态 + §5.3 屏上形态。
- 2026-12-08: 屏上形态的优先级改为**方括号包裹**（`[I] 14:32:05 …`）。裸单字母开头时 `I` 容易被读成单词首字母，方括号把这一列在纵向钉住；记录形态不变（`<PRI>` 仍是数字）。