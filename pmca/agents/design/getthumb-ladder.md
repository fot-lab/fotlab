# GetThumb 的兜底层级与实现

> 适用模块：`pmca`（PTP/IP 服务栈）
> 代码：`pmca/src/main/java/io/github/fotlab/pmca/thumbnail/`
> 调用点：`pmca/src/main/java/io/github/fotlab/pmca/iptp/command/PtpCommandHandler.java`（`handleGetThumb`）
> 相关：[`thumbnail-pipeline.md`](thumbnail-pipeline.md)（总体管线与 stub 边界裁定）、[`../struct/OPENMEMORIES-AVINDEX-RAW-PAYLOAD.md`](../struct/OPENMEMORIES-AVINDEX-RAW-PAYLOAD.md)（avindex 调研）

---

## 1. 边界（不可协商的部分）

| # | 约束 | 来源 |
|---|---|---|
| B1 | 输入只有 `java.io.File`（由 `DcimEntry.path` 给出），不经过 `ContentResolver`/`Uri`/content id | 用户硬约束 |
| B2 | 不调用 avindex（`AvindexStore*`、`AvindexFactory`、`AvindexContentInfo` 全部排除） | 用户硬约束 |
| B3 | 不假设 `OptimizedImageFactory.decodeImage` 支持 ARW —— 它连"可选增强"都不在本链路里 | 用户硬约束 |
| B4 | **不重新编码**：内嵌 JPEG 原字节直传，尺寸不做归一化 | 用户硬约束 |
| B5 | `GetThumb (0x100A)` 没有尺寸协商（唯一参数是 ObjectHandle），因此"缩略图是不是 160×120"不影响任何决策 | PIMA 15740 §10.5.8 |

**B4 + B5 的共同后果**：本模块只有两种结局 —— 找到一段可用的 JPEG 原字节，或返回"不支持的操作"。没有缩放、没有旋转、没有重压缩、没有占位图。

---

## 2. 格式分支

格式判断**先看 MIME，再用扩展名兜底**（MIME 来自 `FileTypeMapper.mimeTypeOf(name)`，即 DCIM 列举时已算好的值，不额外付 IO）。

| 判定 | 判据 | 结果 |
|---|---|---|
| JPEG | MIME 含 `jpeg`，或扩展名 `jpg`/`jpeg` | **`OPERATION_NOT_SUPPORTED (0x2005)`**，不生成、不传输 |
| ARW | MIME 含 `sony-arw`/`sony-sr2`，或扩展名 `arw`/`sr2` | 进入 §3 的提取阶梯 |
| 其它 | 其余全部 | **`OPERATION_NOT_SUPPORTED (0x2005)`** |

两个判定是**或**关系且 JPEG 优先：只要任一来源指向 JPEG 就拒绝。方向性理由 —— 把 ARW 误判成 JPEG 只是少给一张缩略图；把 JPEG 误判成 ARW 会去解 TIFF 头，浪费 IO 且必然失败。误判代价不对称，所以往"拒绝"一侧偏。

**JPEG 为什么不给缩略图**：JPEG 本体已经是客户端能直接拉取的成品（`GetObject`），再产一份缩略图意味着一次解码 + 一次重编码，在 2012 年的相机 SoC 上是纯浪费，而且会引入"缩略图与本体不一致"的第二种真相。

---

## 3. 提取阶梯（ARW）

```
① 标准 IFD：IFD0 的 0x0201/0x0202 ──┐
                                    ├─> 候选集合 ─> 校验 ─> 排序 ─> 一段 JPEG 原字节
② IFD1（IFD0 尾部的 next-IFD 指针）──┤
                                    │
③ Sony MakerNote：0x927C → 0xB028 → 0x0088/0x0089 ──┘

① ② ③ 全部落空 ──> OPERATION_NOT_SUPPORTED (0x2005)
```

### 3.1 ① 标准 IFD0

TIFF 头（`II*\0` / `MM\0*`）→ `IFD0` 偏移 → 读目录 → 找 `0x0201`(offset) 与 `0x0202`(length)。

**值内联规则**：类型为 SHORT 且 count 为 1 时，值存放在条目值域的前两个字节，不是偏移。不处理这条会把一个小整数当成文件偏移去读，得到随机字节。

### 3.2 ② IFD1

IFD0 尾部 4 字节是 next-IFD 指针，指向 IFD1。同一套 `0x0201/0x0202` 规则。**只走一级** —— TIFF 规范不禁止更长的链，但相机文件里 IFD1 之后是 SubIFD 预览，不属于"缩略图"范畴，且用户已明确只要求"标准 IFD + MakerNote"两条来源。

### 3.3 ③ Sony MakerNote

| 步 | 动作 |
|---|---|
| 1 | IFD0 的 `0x8769` → ExifIFD |
| 2 | ExifIFD 的 `0x927C` → MakerNote blob（offset + length） |
| 3 | 检查 12 字节文本头：`SONY DSC ` / `SONY CAM ` / `SONY MOBILE` / `SONY ARW `，命中则 IFD 从 +12 开始；否则按裸 IFD 从 0 开始 |
| 4 | 在该 IFD 中找 `0xB028`，其值是子 IFD 的偏移 |
| 5 | 子 IFD 中找 `0x0088`(offset) / `0x0089`(length) |

**证据**：`external/RawTherapee/rtengine/libraw/src/metadata/sony.cpp:1539-1546` —— `thumb_offset = get4() + base`、`thumb_length = get4()`。

这段上游代码同时证明了两件事，都直接影响本设计：

1. **标签对确实存在**，且是 `0xB028` 子 IFD 下的 `0x0088/0x0089`（libraw 把子标签扁平化成 `0xb0280088` 参与 switch）。
2. **它只给偏移和长度，从不给宽高** —— 所以任何"缩略图通常是 N×M"的说法在格式层面都没有依据，尺寸只能从 JPEG 自己身上读（§5）。

**base 歧义用探测解决，不靠猜测**：`base` 在不同机型上可能是 MakerNote 起始、MakerNote IFD 起始、TIFF 基址，甚至偏移本身就是绝对值。实现同时试 `{MakerNote+12, MakerNote, 0}` 三个基址，**判据是"该位置开始的字节是不是 `FF D8 FF`"** —— 猜错基址只会读到非 JPEG，被校验丢弃，不会产出坏数据。

### 3.4 为什么不用全文扫 `FF D8 FF`

| 原因 | 说明 |
|---|---|
| 假阳性 | MakerNote 与未压缩传感器数据里 `FFD8` 出现频率极高 |
| 成本 | 要读整个文件（ARW 通常 25–60 MB），而 IFD 路径只读几百字节到几 KB |
| 语义 | `0x0201/0x0202` 是**声明过的**缩略图；扫出来的是**碰巧像** JPEG 的字节 |

---

## 4. 候选校验与排序

### 4.1 校验（逐个候选）

| 检查 | 失败处理 |
|---|---|
| `1 ≤ length ≤ 2 MB` | 跳过，INFO —— 超过 2 MB 的"缩略图"不是缩略图 |
| `offset + length ≤ 文件长度` | 跳过，INFO |
| 首三字节 `FF D8 FF` | 跳过，INFO（打印实际前三字节，便于定位基址猜错） |
| SOF 段可解析 | **不跳过**，仅记为"无尺寸"，INFO |

第三项用三字节而不是两字节：`FFD8` 只有两个字节，在二进制里撞车概率太高。

### 4.2 排序（用户给定规则）

1. **有 SOF 的候选优先于无 SOF 的候选**；
2. 都有 SOF 时，**长边（`max(w,h)`）最短者胜** —— 单张图内部取 SOF 的宽高最大值，跨候选比较这个值；
3. 长边相同则保留先出现的候选 —— 于是**标准 IFD 天然优先于 MakerNote**（阶梯顺序即插入顺序）。

排序是**全局的**：IFD0、IFD1、MakerNote 三处命中会一起比较，不是"先中的先赢"。这样即使 IFD0 里挂的是一张 1616×1080 的大图、MakerNote 里是 160×120，也会选后者。

### 4.3 一条候选都没有

`OPERATION_NOT_SUPPORTED (0x2005)`。**不返回占位图**：客户端会把占位图当真实缩略图缓存下来，比"没有缩略图"糟糕得多。

---

## 5. 尺寸：只读，不假设

尺寸**只**来自被选中那张 JPEG 的 SOF 段（`FFC0/FFC1/FFC2/…`），布局 `len(2) · precision(1) · height(2) · width(2)`。

不用 `BitmapFactory` + `inJustDecodeBounds`：那会为每个候选构造 `Options` 并进入平台解码器；`GetObjectInfo` 场景下 100 个对象就是 100 次解码器调用。SOF 解析是几十字节的纯算术。

**不存在"典型尺寸"这个前提。** 仓库内可查的证据全部指向"尺寸逐机型/逐文件不同"：

| 证据 | 内容 |
|---|---|
| `external/exiftool/lib/Image/ExifTool/Sony.pm:2415-2422` | 存在 `PreviewImageSize` 标签（`0xb02c`），注释按机型列举 A550/A200/A230/A300/A350/A380/A700/A900 —— 尺寸是**被记录下来的数据**，不是常量 |
| `external/RawTherapee/.../sony.cpp:1539-1546` | 只给 offset/length，无宽高 |
| `external/exiftool/t/Sony_3.out:65-67` | `Thumbnail Offset: 2486 / Length: 28`，而样本全图 `ImageWidth: 8` —— 合成文件，不能用于尺寸统计 |

因此代码里没有任何 `160`/`120` 常量，只有 §6 的**上限**阈值。

---

## 6. 长边阈值：只影响日志级别

| 条件 | 传输 | 日志级别 |
|---|---|---|
| 长边 ≤ 1920 | 是，原字节 | **DEBUG** |
| 长边 > 1920 | 是，原字节 | **INFO**（附"未重新编码"） |
| SOF 解析不到 | 是，原字节 | **INFO**（尺寸未知） |

阈值的存在理由是**可观测性**，不是策略：>1920 说明这张"缩略图"偏大（可能是预览图被当缩略图挂错位置），值得在日志里留痕；但它依然是文件自己声明的缩略图，客户端会自行缩放，服务端不应替它做决定（B4/B5）。

`1920` 对应 `ThumbnailProvider.LONG_EDGE_INFO_THRESHOLD`。

---

## 7. SystemLog 探针表

全部走 `ServerLog`，source 固定为 `THUMB`（避免与 `PTP`/`DCIM` 混在一起）。**每一个分支都有探针**，包括"正常但值得知道"的路径。

| # | 位置 | 级别 | 消息要点 | 排查用途 |
|---|---|---|---|---|
| P01 | 格式判定 = JPEG | INFO | `JPEG — thumbnail request answered with 0x2005 by policy` | 确认拒绝是自己主动的，不是提取失败 |
| P02 | 格式判定 = 其它 | INFO | `format not covered (mime=…) — 0x2005` | 发现意外格式（如 DNG） |
| P03 | 文件不可读 | INFO | `file missing or unreadable at <path>` | 目录列举后文件被删/权限问题 |
| P04 | 非 TIFF 容器 | INFO | `no TIFF byte-order mark (xxxx)` | 扩展名是 .arw 但内容不是 |
| P05 | TIFF magic ≠ 42 | INFO | `TIFF magic N != 42` | 文件头损坏 |
| P06 | IFD0 偏移越界 | INFO | `IFD0 offset N outside file` | 截断文件 |
| P07 | IFD0 不可读 | INFO | `IFD0 at N unreadable` | 条目数不合理（>512）或读失败 |
| P08 | IFD0 扫描完成 | DEBUG | `IFD0 N entries, M thumbnail pointer(s)` | 确认目录被正确遍历 |
| P09 | IFD1 链指针不可读 | INFO | `IFD1 chain pointer N unreadable` | 声明了 next-IFD 但指不到 |
| P10 | IFD1 扫描完成 | DEBUG | `IFD1 N entries, M thumbnail pointer(s)` | 同上 |
| P11 | IFD0/IFD1 无 `0x0201` | INFO | `no 0x0201/0x0202 in IFD0/IFD1` | 阶梯①失败，进入③ |
| P12 | ExifIFD 不可读 | INFO | `ExifIFD at N unreadable` | MakerNote 找不到的直接原因 |
| P13 | 无 MakerNote 标签 | DEBUG | `no MakerNote (0x927C) to scan` | 文件没有 MakerNote |
| P14 | MakerNote 越界 / 不可读 | INFO | `MakerNote offset N outside file, skipped` / `MakerNote unreadable at N` | 同上 |
| P15 | MakerNote 头识别 | DEBUG | `MakerNote header=SONY DSC len=N` | 确认头格式（`bare` 表示无文本头） |
| P16 | 无 `0xB028` | INFO | `MakerNote has no 0xB028 sub-IFD pointer` | 阶梯③失败 |
| P17 | 探测基址 | DEBUG | `0xB028 pointer=N (offset base unknown, probing; endian=file/swapped)` | 定位基址/字节序问题 |
| P18 | MakerNote 候选命中 | DEBUG | `candidate base=B offset=X len=L` | 确认用了哪个基址 |
| P19 | `0xB028` 下无 `0x0088` 对 | INFO | `0xB028 sub-IFD had no 0x0088/0x0089 pair` | 机型差异 |
| P20 | 单个候选校验失败 | INFO | `length/range/magic` 三类，各带具体值 | **字段定位的主要抓手**（打印实际前三字节） |
| P21 | 单个候选通过校验 | DEBUG | `candidate <src>/<where> len=N sof=WxH longEdge=E` | 排名依据 |
| P22 | 选中项无 SOF | INFO | `selected <src>/<where> but SOF could not be parsed` | 尺寸未知但已传输 |
| P23 | 传输成功 · 小图 | DEBUG | `thumbnail WxH (NB, src/where) long edge E <= 1920 — passthrough (Tms)` | 常态 |
| P24 | 传输成功 · 大图 | INFO | `… long edge E > 1920 — passthrough as-is, not re-encoded` | 异常大缩略图 |
| P25 | 传输成功 · 无尺寸 | INFO | `… SOF unparsed so long edge unknown — passthrough as-is` | 同 P22（含耗时） |
| P26 | 完全失败 | INFO | `no thumbnail (status=…, detail) in Tms — PTP answers 0x2005` | 总账 |
| P27 | PTP 层：handle 无效 | WARN | `GetThumb handle=N not in catalog / is a directory` | 客户端传错 handle |
| P28 | PTP 层：成功发送 | DEBUG | `GetThumb '<name>' NB <detail> WxH` | 与 P23–P25 对齐 |

**两级可读性设计**：DEBUG 面向"我在调这个功能"，能看到每个候选与每次探测；INFO 面向"现场用户报了个问题"，只看异常路径和结果，不会刷屏。

---

## 8. 代码结构

| 文件 | 职责 | 对外 |
|---|---|---|
| `thumbnail/ThumbnailResult.java` | 结果值对象：status / jpeg / width / height / dimsFromSof / source / detail | 数据 |
| `thumbnail/JpegSofParser.java` | `looksLikeJpeg(byte[])`、`readSize(byte[])` —— 纯字节算术 | 工具 |
| `thumbnail/ArwThumbnailExtractor.java` | TIFF/IFD 遍历、MakerNote 探测、候选校验与排序 | 机制 |
| `thumbnail/ThumbnailProvider.java` | 格式分支、阈值日志、计时；**PTP 栈唯一需要知道的类** | 入口 |

分层意图：`ThumbnailProvider` 放**策略**（什么格式给不给、什么尺寸记什么级别），`ArwThumbnailExtractor` 放**机制**（怎么从 TIFF 里挖出字节）。策略变更不需要动解析器，反之亦然。

### 8.1 PTP 对接

| 位置 | 改动 |
|---|---|
| `PtpCommandHandler.handleOp` | 新增 `case PtpStd.GET_THUMB: handleGetThumb(tid, params)` |
| `PtpCommandHandler.handleGetThumb` | 取 `catalog.getEntry(handle)` → `FileEntry` → `ThumbnailProvider.getThumbnail(path, name, mimeType)` → 成功则 `sendInMemoryAndRespond(jpeg)`，失败则 `0x2005` |
| `ObjectInfoBuilder.buildDeviceInfo` | `OperationsSupported` 增加 `GET_THUMB` —— 不在 DeviceInfo 里声明，规范的客户端根本不会来问 |

`GetThumb` 不占用单事务槽（`beginTransaction`）：数据量上限 2 MB，走 `sendInMemoryAndRespond` 与其他小数据集一致；`GetObject`/`GetPartialObject` 的流式槽位语义不受影响。

`GetObjectInfo` 的 `ThumbFormat`/`ThumbPixWidth`/`ThumbPixHeight` **仍然填 0**：填它们需要为每个对象做一次 IFD + SOF 解析，`GetObjectInfo` 是逐对象调用，100 个对象就是 100 次文件读，代价与收益不成比例。客户端按 ObjectHandle 直接 `GetThumb` 即可。

---

## 9. 内存与 IO 预算

| 项 | 量级 | 说明 |
|---|---|---|
| 元数据读 | 每次 2–4 次 `readFully`，各 16 B–6 KB | TIFF 头、IFD0、IFD1、ExifIFD |
| MakerNote 读 | 1 次，≤ 64 KB | 上限由 `MAX_MAKER_NOTE_BYTES` 截断 |
| 候选读 | 每候选 ≤ 2 MB | 实际缩略图通常 5–50 KB |
| 峰值堆 | 一份被选中候选的 `byte[]` | 不加载原图、不解码像素、不建 Bitmap |

**没有 Bitmap，没有 BitmapFactory，没有全文件读入。** 这也是 B4（不重编码）带来的额外收益。

---

## 10. 失败面总表

| 情形 | 返回 | 日志 |
|---|---|---|
| handle 不在 catalog / 是目录 | `INVALID_OBJECT_HANDLE (0x2009)` | WARN (P27) |
| 参数缺失 | `PARAMETER_NOT_SUPPORTED (0x201C)` | —（与其它 opcode 一致） |
| JPEG | `OPERATION_NOT_SUPPORTED` | INFO (P01) |
| 其它格式 | `OPERATION_NOT_SUPPORTED` | INFO (P02) |
| ARW 无 IFD 指针且无 MakerNote | `OPERATION_NOT_SUPPORTED` | INFO (P11/P16/P19/P26) |
| ARW 有指针但全部校验失败 | `OPERATION_NOT_SUPPORTED` | INFO (P20/P26) |
| 读取异常 / 畸形文件 | `OPERATION_NOT_SUPPORTED` | INFO（catch `Throwable`，绝不让命令线程崩） |
| SOF 解析不到但有 JPEG | **OK**，原字节 | INFO (P22/P25) |
| 长边 > 1920 | **OK**，原字节 | INFO (P24) |

数据阶段先行、`COMMAND_RESPONSE` 后行，顺序与既有 `sendInMemoryAndRespond` 一致（CIPA DC-X005 Figure 14）。

---

## 11. 待实测

| # | 项 | 判据 |
|---|---|---|
| G1 | ILCE-7 / 7R 的 ARW 在 IFD0 还是 IFD1 挂 `0x0201` | P08/P10 的 pointer 计数 |
| G2 | 是否存在 MakerNote `0xB028` 路径，走的哪个 base | P17/P18 打印的 base 值 |
| G3 | 内嵌缩略图的实际尺寸分布 | P21 的 `sof=WxH` 汇总 |
| G4 | 同一文件 IFD 与 MakerNote 是否指向同一段字节 | 两候选 offset 是否相等 |
| G5 | `GetThumb` 端到端耗时 | P23–P26 的 `Tms` |
| G6 | 真实客户端（Imaging Edge / 系统相册导入）是否接受非 160×120 的缩略图 | 客户端实测 |

G1–G4 可在 PC 上对样本目录离线跑（提取器只依赖 `java.io`），不依赖真机。

---

## Change History

- 2026-12-08: 首次创建。确立格式分支（JPEG/其它一律 `0x2005`，仅 ARW 走阶梯）、三段提取阶梯（IFD0 → IFD1 → MakerNote `0xB028/0x0088`）、候选校验四项、全局排序三条（有 SOF 优先 / 长边最短优先 / 同长边按阶梯顺序）、长边 1920 的"仅影响日志级别"定位、P01–P28 探针表，以及"尺寸只读不假设"的证据链（`Sony.pm:0xb02c`、`sony.cpp:1539-1546`、合成样本不可用于统计）。