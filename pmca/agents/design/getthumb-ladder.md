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
| JPEG | MIME 含 `jpeg`，或扩展名 `jpg`/`jpeg` | 进入 §3 的提取阶梯；**TIFF base = Exif APP1 内那段 TIFF 的头** |
| ARW | MIME 含 `sony-arw`/`sony-sr2`，或扩展名 `arw`/`sr2` | 进入 §3 的提取阶梯；**TIFF base = 0**（文件头即 TIFF 头） |
| 其它 | 其余全部 | **`OPERATION_NOT_SUPPORTED (0x2005)`** |

两个判定是**或**关系且 JPEG 优先：只要任一来源指向 JPEG 就按 JPG 路由。方向性理由 —— 把 ARW 误判成 JPEG 只会去跳段链（几字节）然后落回阶梯失败；把 JPEG 误判成 ARW 会直接按 TIFF 读文件头，也必然失败。两者都不产出坏数据，JPEG 优先只是让最常见的容器先进它自己的定位器。

**为什么 JPG 也给缩略图**（2026-12-09 改判，原策略为"JPEG 一律 0x2005"）：相机直出的 JPEG，其 Exif APP1 里通常就带一张 DCF 160×120 记录，取它只要几次 seek；而报 0 会让 initiator 按 PIMA 15740 §5.5.2 的"图像对象应能产出缩略图"期待落空，退化成拉整图。原策略的理由（"再产一份等于解码 + 重编码"）只对**自造**缩略图成立，对**取文件自带的那张**不成立 —— 本链路依然不编码、不解码。

**JPG 的边界**：只认 Exif APP1。没有 Exif APP1（软件导出、截图、strip 过的图）或 APP1 里没有 1st IFD 时，如实返回"无缩略图"（`0x2005`），不生成、不放占位图。

---

## 3. 提取阶梯（ARW / JPG 共用同一套机制）

两种容器的差别只有一处：**TIFF 结构在文件里的起点（base）**。ARW 的 TIFF 头就是文件头（base=0）；JPG 的是 Exif APP1 段内那段 TIFF 的头（base = APP1 payload + 6）。除此之外字节序、IFD 链、tag、MakerNote、校验与排序完全一致 —— 所以阶梯只有一份实现，base 是个参数。

```
第 0 层（格式路由，不做任何 IO）
  尾缀 .jpg/.jpeg ──> SOI → APPn 段链 → 找 Exif APP1（"Exif\0\0"）→ 得 base
  尾缀 .arw/.sr2 ──> base = 0
  其它 ─────────────> 不处理（0x2005）

第 1 层（独立快路，命中即返回；不是阶梯的一段）
  读 16B TIFF 头 → 读 IFD0 的 2B 计数 → 读 IFD0 尾部的 4B next 指针 → 定位 IFD1
  → 只取 IFD1 的 0x0201/0x0202 → 读 ≤16KB 头 → SOF == 160×120 ?
        ├─ 是 ──> 直接返回这一点（IFD0 条目数组、ExifIFD、MakerNote 全部不读）
        └─ 否（无 IFD1 / 无指针 / 无 SOF / 尺寸不是 160×120）──> 落到第 2 层

第 2 层（完整阶梯，未做任何裁剪）
① IFD0 全量条目：0x0201/0x0202 ──┐
                                │
② IFD1 全量条目：0x0201/0x0202 ──┼─> 候选集合 ─> 校验 ─> 排序 ─> 一段 JPEG 原字节
                                │
③ Sony MakerNote（仅 ARW 家族）──┘
   0x927C → 0xB028 → 0x0088/0x0089

①②③ 全部落空（JPG 只有 ①②）──> OPERATION_NOT_SUPPORTED (0x2005)
```

**所有偏移都相对 base**。这是"一份实现服务两种容器"的关键：`readAt()` 只在最后一跳加上 base，IFD 读取、指针校验、候选范围检查全在相对坐标里做。代价是一处诚实声明 —— 若某机型的 MakerNote 把缩略图偏移写成**文件绝对偏移**，在 base≠0 的容器（JPG）里它会偏 base 个字节，于是首三字节不是 `FF D8 FF`，被校验丢弃。宁可漏一张，也不产出错字节。

**容器画像（`ContainerProfile`）**：每个容器只回答两件事 —— `locate()`（TIFF 头在哪）和 `makerNote()`（第 2 层的 ③ 是否适用）。ARW 答「0 / 开」，JPG 答「Exif APP1 内那段 TIFF 的头 / 关」。`walk()` 在进入 ③ 之前查这个开关；关闭时连 `0x8769 → ExifIFD` 的间接跳转都不做 —— JPG 不为一条它永远不会用的路径付任何 IO（不读 ExifIFD、不读 ≤64 KB MakerNote、不做三基址探测、不做字节序翻转重试）。

**为什么 JPG 关掉 ③**：① 结构上，`0xB028` 是 ARW 家族的私有子 IFD，JPEG 的缩略图来源就是 Exif 1st IFD，两条路径重复的概率远高于互补；② 代价上，`GetObjectInfo` 是逐对象调用，白读 64 KB 在列目录场景是纯浪费；③ 正确性上，JPEG 里任何"文件绝对偏移"语义的指针都不可能对（见上一段）。这是**决策而非结构不可能**：若真机样本显示某机型只在 `0xB028` 放缩略图，把 `makerNote()` 改成 `true` 即可，ladder 一行都不用动。

**快路与阶梯是两条独立路径，不是"阶梯的前两段"**：快路自带一次精简探测（只碰 IFD0 的计数与尾指针，不碰它的条目数组），命中就 `return`，根本不会进入阶梯；未命中则由阶梯从头完整扫描，**IFD0 与 IFD1 在阶梯里都是全量扫描，没有被短路或降级**——IFD1 那个候选依旧进候选集合、依旧参与校验与排序。所以快路只影响"什么时候提前结束"，不影响"最终能选出什么"。

**IFD0 在快路里为什么无法完全跳过**：TIFF 没有 IFD1 的固定偏移，它的地址只存在于 IFD0 尾部那 4 字节 next 指针里，而要定位那 4 字节必须先知道 IFD0 的条目数（头部 2 字节）。因此快路至少要碰 IFD0 的**帧**（2B + 4B）；能省掉的是它的**内容**——条目数组（ARW 上通常 40–60 条、数百字节）与标签扫描，这部分完全挪进第 2 层。

**为什么要第 1 层**：`GetObjectInfo` 是逐对象调用，完整阶梯要读 TIFF 头 + 两个 IFD 的全部条目 + ExifIFD + MakerNote（≤64 KB）+ 每个候选的头部。而这一代机型上 IFD1 通常就挂 DCF 那块 160×120，所以先用"最便宜、最常见的那一个"试探，命中即返回。JPG 在快路之前多一小段成本：SOI 之后的首段通常就是 Exif APP1，定位 base 只要 2–3 次 ≤8 B 的读；命中后与 ARW 一样不再往下走。

**成本账**：

| 情形 | 读操作 |
|---|---|
| 快路命中（ARW） | 16 B 头 + 2 B 计数 + 4 B next + IFD1 条目 + 1 次 ≤16 KB |
| 快路命中（JPG） | 上述 + 段链定位（SOI + 每段 2 B 标记 + 2 B 长度 + 6 B 标识） |
| 快路未命中 | 上述 + 完整阶梯（多读一次 16 B 头与 IFD1 条目，可忽略） |

**160×120 是"快路判据"，不是"缩略图规格"**：DCF v1.0 的 "160 x 120 pixel image record with a 4:3 aspect ratio" 是 *preferred*（PIMA 15740 §6.1.1 转述），不是强制。因此尺寸不匹配**绝不等于**没有缩略图——只是说明这条快路不适用，必须回到完整阶梯（§5 的"尺寸只读不假设"仍然成立；1616×1080 的 IFD1 缩略图照样会被阶梯排序选中并原样传输）。

**快路的产出与阶梯必须一致**：`probe()`（GetObjectInfo）与 `read()`（GetThumb）调用的是同一个 `fastIfd1()`，命中时二者拿到同一个 offset/length，因此声明的 size 与实发字节数依旧相等。若 `read()` 阶段该点重读失败，会落回完整阶梯重新校验——不会给出与 ObjectInfo 矛盾的结果。

**日志分级**：快路命中记 DEBUG（P34），因为这是常态，不该刷屏；快路未命中的各种原因也记 DEBUG（P35 等），因为它们是正常分支，只是没走快路。真正的异常（无指针、无 SOF、读失败）才走 INFO。

### 3.1 ① 标准 IFD0

TIFF 头（`II*\0` / `MM\0*`）→ `IFD0` 偏移 → 读目录 → 找 `0x0201`(offset) 与 `0x0202`(length)。

**在第 2 层里 IFD0 是全量扫描**：条目数组整段读入，逐条找 `0x0201/0x0202`，同时记下 `0x8769`（ExifIFD）与 `0x927C`（MakerNote）。只有在第 1 层快路里，IFD0 才被精简成"2 字节计数 + 4 字节尾指针"。

**值内联规则**：类型为 SHORT 且 count 为 1 时，值存放在条目值域的前两个字节，不是偏移。不处理这条会把一个小整数当成文件偏移去读，得到随机字节。

### 3.2 ② IFD1

IFD0 尾部 4 字节是 next-IFD 指针，指向 IFD1。同一套 `0x0201/0x0202` 规则。**只走一级** —— TIFF 规范不禁止更长的链，但相机文件里 IFD1 之后是 SubIFD 预览，不属于"缩略图"范畴，且用户已明确只要求"标准 IFD + MakerNote"两条来源。

**IFD1 在两处都会出现，但职责不同**：第 1 层拿它做"是不是 DCF 160×120"的快速判定（只取指针 + 头部）；第 2 层照旧把它当候选来源，全量扫描条目、把指针放进候选集合参与排序。快路命中不代表阶梯可以少这一段——阶梯是独立跑完的。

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
| P01 | JPG：定位 Exif APP1 | INFO | `<name>: Exif APP1 at N, TIFF base M (P B payload)` | 确认 base 取对了；段链扫描的唯一成功出口 |
| P02 | 格式判定 = 其它 | INFO | `format not covered (mime=…) — 0x2005` | 发现意外格式（如 DNG） |
| P03 | 文件不可读 | INFO | `file missing or unreadable at <path>` | 目录列举后文件被删/权限问题 |
| P04 | 非 TIFF 容器 | INFO | `no TIFF byte-order mark at <base> (xxxx)` | 扩展名是 .arw/.jpg 但内容不是 |
| P04a | JPG：无 Exif APP1 | INFO | `reached SOS/EOI at N before any Exif APP1` / `no SOI — not a JPEG stream` / `marker chain broken at N` | 软件导出、截图、strip 过的 JPG；这是"确实没有"，不是提取失败 |
| P05 | TIFF magic ≠ 42 | INFO | `TIFF magic N != 42` | 文件头损坏 |
| P06 | IFD0 偏移越界 | INFO | `IFD0 offset N outside file` | 截断文件 |
| P07 | IFD0 不可读 | INFO | `IFD0 at N unreadable` | 条目数不合理（>512）或读失败 |
| P08 | IFD0 扫描完成 | DEBUG | `IFD0 N entries, M thumbnail pointer(s)` | 确认目录被正确遍历 |
| P09 | IFD1 链指针不可读 | INFO | `IFD1 chain pointer N unreadable` | 声明了 next-IFD 但指不到 |
| P10 | IFD1 扫描完成 | DEBUG | `IFD1 N entries, M thumbnail pointer(s)` | 同上 |
| P11 | IFD0/IFD1 无 `0x0201` | INFO | `no 0x0201/0x0202 in IFD0/IFD1` | 阶梯①失败，进入③（ARW）或直接结束（JPG） |
| P12 | ExifIFD 不可读 | INFO | `ExifIFD at N unreadable` | MakerNote 找不到的直接原因 |
| P13 | 无 MakerNote 标签（**仅 ARW**） | DEBUG | `no MakerNote (0x927C) to scan` | 文件没有 MakerNote |
| P13a | MakerNote 阶段按画像关闭（JPG） | DEBUG | `MakerNote stage off for this container — IFD candidates only` | 区分"画像关的"与"文件缺 MakerNote"，两者成因完全不同 |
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
| P29 | ObjectInfo 探测命中缓存 | DEBUG | `<name>: thumb facts from cache — <facts>` | 缓存是否生效 |
| P30 | ObjectInfo：ARW / JPG 有缩略图 | DEBUG | `<name>: ObjectInfo thumb NB WxH from <src>/<where> (Tms)` | 客户端应当据此发 GetThumb |
| P31 | ObjectInfo：ARW / JPG 无缩略图 | INFO | `<name>: ObjectInfo claims no thumbnail — <reason> (Tms)` | 与"客户端没问"区分开 |
| P32 | ObjectInfo：非 ARW / 非 JPG | DEBUG | `<name>: format not covered (mime=…) — ObjectInfo claims none` | 未覆盖格式，非异常 |
| P33 | ObjectInfo：文件不可读 | INFO | `<name>: unreadable at <path> — ObjectInfo claims no thumbnail` | 权限/挂载问题 |
| P34 | 快路命中 IFD1 160×120（ARW 与 JPG 共用） | DEBUG | `<name>: IFD1 fast hit 160x120 len=N — IFD0 entries and MakerNote not read` | 常态；出现即说明阶梯没跑 |
| P35 | 快路未命中（各类原因，ARW 与 JPG 共用） | DEBUG | `no IFD1 pointer` / `IFD1 has no 0x0201/0x0202` / `IFD1 thumb WxH is not 160x120` / `no parsable SOF` — 均以 `— full ladder will run` 结尾 | 正常分支，非异常 |

**两级可读性设计**：DEBUG 面向"我在调这个功能"，能看到每个候选与每次探测；INFO 面向"现场用户报了个问题"，只看异常路径和结果，不会刷屏。

---

## 8. 代码结构

| 文件 | 职责 | 对外 |
|---|---|---|
| `thumbnail/ThumbnailFacts.java` | ObjectInfo 用的"事实"值对象：formatCode / byteSize / width / height / present / detail（**不带字节**） | 数据 |
| `thumbnail/ThumbnailResult.java` | 结果值对象：status / jpeg / width / height / dimsFromSof / source / detail | 数据 |
| `thumbnail/JpegSofParser.java` | `looksLikeJpeg(byte[])`、`readSize(byte[])` —— 纯字节算术 | 工具 |
| `thumbnail/TiffThumbnailReader.java` | **机制（容器无关）**：`ContainerProfile`（`locate` + `makerNote`）、`open()`（16 B 头 + base）、`ifd1Pointer()`（2 B 计数 + 4 B next）、`fastIfd1()`（独立快路）、`walk()`（完整阶梯，第 ③ 段按画像开关）、`select()`（校验与排序）、`readIfd()`/`scanMakerNote()`；对外的 `probe()` / `read()` 以「`ContainerProfile` + File」为参数，全部偏移相对 base | 机制 |
| `thumbnail/ArwThumbnailExtractor.java` | ARW/SR2 适配层：`locate` 恒返回 0、`makerNote` 恒返回 true，其余全部转交 `TiffThumbnailReader` | 入口（ARW） |
| `thumbnail/JpegThumbnailExtractor.java` | JPG 适配层：`locate` = SOI → APPn 段链 → Exif APP1 取 TIFF base；`makerNote` = false（第 ③ 段关闭） | 入口（JPG） |
| `thumbnail/ThumbnailProvider.java` | 格式分类（唯一来源）、阈值日志、计时、`facts()` 缓存；**PTP 栈唯一需要知道的类** | 入口 |

分层意图：`ThumbnailProvider` 放**策略**（什么格式给不给、什么尺寸记什么级别），`TiffThumbnailReader` 放**机制**（怎么从 TIFF 里挖出字节），两个 `*Extractor` 只回答"这个容器的 TIFF 从哪开始"。策略变更不需要动解析器，新增容器也不需要动解析器 —— 只加一个 `BaseLocator`。

### 8.1 PTP 对接

| 位置 | 改动 |
|---|---|
| `PtpCommandHandler.handleOp` | 新增 `case PtpStd.GET_THUMB: handleGetThumb(tid, params)` |
| `PtpCommandHandler.handleGetThumb` | 取 `catalog.getEntry(handle)` → `FileEntry` → `ThumbnailProvider.getThumbnail(path, name, mimeType)` → 成功则 `sendInMemoryAndRespond(jpeg)`，失败则 `0x2005` |
| `ObjectInfoBuilder.buildDeviceInfo` | `OperationsSupported` 增加 `GET_THUMB` —— 不在 DeviceInfo 里声明，规范的客户端根本不会来问 |

| `PtpCommandHandler.handleGetObjectInfo` | 非目录对象调用 `ThumbnailProvider.facts(path, name, mimeType)`，把 `ThumbnailFacts` 交给 `ObjectInfoBuilder.buildObjectInfo(...)` |
| `ObjectInfoBuilder.buildObjectInfo` | 签名变为 `(storageId, parentHandle, ThumbnailFacts, DcimEntry)`；offset 12/14/18/22 写 `formatCode` / `byteSize` / `width` / `height` |
| `PtpCommandHandler.handleGetObjectHandles` | **不改**：列目录阶段不做任何探测 |

`GetThumb` 不占用单事务槽（`beginTransaction`）：数据量上限 2 MB，走 `sendInMemoryAndRespond` 与其他小数据集一致；`GetObject`/`GetPartialObject` 的流式槽位语义不受影响。

### 8.2 ObjectInfo 为什么必须声明缩略图（链路接通）

早期版本把 `ThumbFormat` / `ThumbCompressedSize` / `ThumbPixWidth` / `ThumbPixHeight` 全部填 0，理由是"逐对象解析 IFD 代价高"。这条理由站不住，而且写 0 不是"少说一句"，是**说错话**：

- PIMA 15740 §5.5.2 对这两个字段的措辞是"**In order for an object to be referred to as an image, it must be able to produce a thumbnail as the response to a request. Therefore, this value should only be 0x00000000 for the case of non-image objects.**"——图像对象报 0 等于声明自己不是图像。
- §10.4.8 明确 GetObjectInfo 的用途是"obtain information ... **before deciding whether to retrieve that object or its thumbnail with a succeeding GetThumb or GetObject operation**"。也就是说，客户端是否发 `GetThumb` 由这份数据集决定。

实测的客户端行为与此一致：initiator 读 `ThumbCompressedSize`（offset 14），`== 0` 就认为无缩略图，连 `GetThumb` 都不发。于是缩略图代码即使完全正确，也永远收不到请求——这正是"客户端没缩略图、SystemLog 也没有一条 THUMB 日志"的成因。

**接通方案：同一套选择逻辑，两个出口。**

| 出口 | 用途 | 代价 |
|---|---|---|
| `TiffThumbnailReader.probe()`（经 ARW / JPG 适配层） | 回答"有没有、多大、多少像素" | 容器头（JPG 含段链）+ IFD0/IFD1 + ExifIFD + MakerNote(≤64 KB) + 每候选 ≤16 KB 头部读 |
| `TiffThumbnailReader.read()`（经 ARW / JPG 适配层） | 回答"给我字节" | 上面那些 + 选中候选的一次整段读（≤2 MB） |

两者走**完全相同的** `walk()`（阶梯）与 `select()`（校验与排序），因此 `ObjectInfo` 报的 `ThumbCompressedSize` 与 `GetThumb` 实际发出的字节数**必然相等**。这一点不能打折：客户端会按 dataset 里的长度预分配/校验，若声明 30 KB 实际发 8 KB，行为取决于客户端实现，属于自找的兼容性问题。

**16 KB 头部读的含义。** `select()` 只读每个候选的前 `SOF_PROBE_BYTES = 16 KB`：JPEG magic 在前 3 字节，SOF 通常在前几百字节，而长度来自 IFD 而不是来自字节本身流。所以"有多大"不需要读负载——这是 `probe()` 能在列目录场景存活的前提。若某候选大于 16 KB 且 SOF 落在窗口之后，它仍是可交付的合法 JPEG，只是像素尺寸未知：排序时"有 SOF"优先于"无 SOF"，两者都没有 SOF 时按出现顺序。

**探测范围与缓存。**

| 时机 | 行为 |
|---|---|
| `GetObjectHandles` | 不探测。列 500 个文件不产生任何文件读 |
| `GetObjectInfo`（每个对象一次） | JPG → `probe()`（先定位 Exif APP1）；ARW → `probe()`；其它格式 → `NONE` |
| 重复 `GetObjectInfo` | 命中缓存，键为 `path`，失效条件 `(lastModified, length)`；上限 512 条，access-order，淘汰最久未用 |

**"没有"也要如实说。** ARW 或 JPG 探测失败（无 IFD 指针 / MakerNote 也无 / 全部候选校验不过 / 读失败 / JPG 没有 Exif APP1）时返回 `ThumbnailFacts.absent(reason)`，ObjectInfo 写 0——此时 `GetThumb` 也会返回 `0x2005`，两条路径结论一致。日志上区分得很清楚：`GetObjectInfo claims no thumbnail — <reason>`（INFO）说明"我们查过了，确实没有"；如果连这条日志都没有，说明客户端根本没问——这两种现场完全不同，不能混。

**未动的字段。** `ImagePixWidth` / `ImagePixHeight` / `ImageBitDepth`（offset 26/30/34）仍为 0：那需要解析图像本体（ARW 主 IFD 的 `0x0100/0x0101`，或 JPEG 的 SOF），与本模块"只挖缩略图"的边界无关，属独立改动。

---

## 9. 内存与 IO 预算

| 项 | 量级 | 说明 |
|---|---|---|
| 快路命中（IFD1 160×120） | 16 B 头 + 2 B 计数 + 4 B next + IFD1 条目 + 1 次 ≤16 KB | **IFD0 条目数组不读、ExifIFD 不读、MakerNote 不读**；`probe` 与 `read` 共用此结果 |
| 快路未命中 | 上述 + 完整阶梯 | 只多一次 16 B 头与 IFD1 条目读，可忽略 |
| 元数据读 | 每次 2–4 次 `readFully`，各 16 B–6 KB | TIFF 头、IFD0、IFD1、ExifIFD |
| MakerNote 读 | 1 次，≤ 64 KB | 上限由 `MAX_MAKER_NOTE_BYTES` 截断；**仅 ARW**，JPG 的 `makerNote()` 为关，此读为 0 |
| `probe()` 候选读 | 每候选 ≤ 16 KB（不读负载） | `SOF_PROBE_BYTES`；只取 magic + SOF |
| `read()` 候选读 | 每候选 ≤ 16 KB 头部 + 选中者一次 ≤ 2 MB | 实际缩略图通常 5–50 KB |
| 峰值堆（`read`） | 一份被选中候选的 `byte[]` | 不加载原图、不解码像素、不建 Bitmap |
| 峰值堆（`probe`） | 单个 ≤ 16 KB 的 `byte[]` + `ThumbnailFacts` | 逐对象丢弃，不累积 |
| `probe()` 缓存 | ≤ 512 条 × 几十字节 ≈ 几十 KB | 键为 path，失效 `(mtime, length)` |

**列目录的量级对比**：`GetObjectHandles` 0 次文件读；客户端逐对象问 `GetObjectInfo` 时，每个 ARW 约 5–8 次小 seek + 1–3 次 16 KB 读（缓存失效时）。旧方案（`choose()` 对每个候选整段读 ≤2 MB）在 500 个 ARW 的目录上会读近 1 GB，这正是 `probe()` 必须只读头部的原因。

**没有 Bitmap，没有 BitmapFactory，没有全文件读入。** 这也是 B4（不重编码）带来的额外收益。

---

## 10. 失败面总表

| 情形 | 返回 | 日志 |
|---|---|---|
| handle 不在 catalog / 是目录 | `INVALID_OBJECT_HANDLE (0x2009)` | WARN (P27) |
| 参数缺失 | `PARAMETER_NOT_SUPPORTED (0x201C)` | —（与其它 opcode 一致） |
| 其它格式（非 ARW / 非 JPG） | `OPERATION_NOT_SUPPORTED` | INFO (P02) |
| JPG 无 Exif APP1 / 无 1st IFD | `OPERATION_NOT_SUPPORTED` | INFO (P04a/P11/P26) |
| ARW/JPG 有指针但全部校验失败 | `OPERATION_NOT_SUPPORTED` | INFO (P20/P26) |
| 读取异常 / 畸形文件 | `OPERATION_NOT_SUPPORTED` | INFO（catch `Throwable`，绝不让命令线程崩） |
| SOF 解析不到但有 JPEG | **OK**，原字节 | INFO (P22/P25) |
| 长边 > 1920 | **OK**，原字节 | INFO (P24) |
| `GetObjectInfo`：其它格式 | dataset 写 0 | DEBUG (P32) |
| `GetObjectInfo`：ARW / JPG 探测成功 | dataset 写 `0x3801` + 真实字节数 + SOF 尺寸 | DEBUG (P30) |
| `GetObjectInfo`：ARW / JPG 探测失败 | dataset 写 0，`GetThumb` 同样 `0x2005` | INFO（带原因，P31） |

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
| G7 | Sony 直出 JPG 是否普遍带 Exif APP1 的 1st IFD 160×120 | P01 出现率 + P34 命中率 |
| G8 | JPG 的 APP1 内 TIFF 是 `II` 还是 `MM` 字节序，是否与 ARW 一致 | P01 的 base 日志 + P34/P35 分布 |

G1–G4、G7–G8 可在 PC 上对样本目录离线跑（提取器只依赖 `java.io`），不依赖真机。

---

## Change History

- 2026-12-08: 首次创建。确立格式分支（JPEG/其它一律 `0x2005`，仅 ARW 走阶梯）、三段提取阶梯（IFD0 → IFD1 → MakerNote `0xB028/0x0088`）、候选校验四项、全局排序三条（有 SOF 优先 / 长边最短优先 / 同长边按阶梯顺序）、长边 1920 的"仅影响日志级别"定位、P01–P28 探针表，以及"尺寸只读不假设"的证据链（`Sony.pm:0xb02c`、`sony.cpp:1539-1546`、合成样本不可用于统计）。
- 2026-12-08: 新增 §8.2，接通 ObjectInfo 链路。原 §8 断言"`ThumbFormat`/`ThumbPixWidth`/`ThumbPixHeight` 仍填 0，客户端按句柄直接问即可"——该断言与 PIMA 15740 §5.5.2/§10.4.8 冲突，且与实测客户端行为冲突（客户端读 offset 14 的 `ThumbCompressedSize`，为 0 就不发 `GetThumb`）。改为：`GetObjectHandles` 不探测，`GetObjectInfo` 对非目录对象调 `ThumbnailProvider.facts()`，按 jpg / arw-ifd / 其它分支；`ArwThumbnailExtractor` 拆成 `probe()`（≤16 KB 头部读）与 `read()`（取字节）共用同一套 `walk()`+`select()`，保证声明的 size 与实发字节数相等；新增按 `path + (mtime, length)` 失效的 512 条 facts 缓存；新增 P29–P33 探针。
- 2026-12-08: **新增第 0 层格式路由与第 1 层 IFD1 快路（性能）**。原实现每次 ARW 都走完整阶梯：TIFF 头 + IFD0 + IFD1 + ExifIFD + MakerNote(≤64 KB) + 每候选头部读，对逐对象的 `GetObjectInfo` 偏重。改为：① 尾缀优先（`.jpg`/`.jpeg` 与其它格式直接返回，不开文件；`.arw`/`.sr2` 才进入）；② ARW 先只看 IFD1 的 `0x0201/0x0202`，读 ≤16 KB 头，SOF 恰为 160×120（DCF *preferred*，非强制）即命中并**立刻返回**——MakerNote 不读、其它候选不探测；③ 只有 IFD1 缺失、无 SOF、或尺寸不是 160×120 时才落回完整阶梯，且该候选仍在排序集合里。`probe()` 与 `read()` 共用同一个 `walk.fastCand`，size 一致性不变。新增 P34/P35 探针（均 DEBUG，避免刷屏）。
- 2026-12-08: **快路改为独立路径，不再是阶梯的一段；阶梯恢复为未裁剪的完整扫描**。上一版把快路嵌在 `walk()` 的 IFD1 之后（先 `scanIfd(ifd0)` 全量扫、再判 160×120 提前 `return`），导致"命中"与"完整扫描"语义纠缠、且延迟返回仍需读 IFD0 条目数组。改为：① 新增 `openTiff()` 只解析 16 B 头（字节序 / magic / IFD0 偏移），由快路与阶梯共用，头只读一次；② 新增 `ifd1Pointer()`，只读 IFD0 的 2 B 条目计数与尾部 4 B next 指针——TIFF 没有 IFD1 的固定偏移，这两处是定位 IFD1 的最小代价，IFD0 的条目数组与标签扫描因此完全移出快路；③ 新增独立入口 `fastIfd1()`，命中直接返回 `Candidate`，`read()`/`probe()` 在进入阶梯前调用它，二者共用同一结果以保证 size 一致；④ `walk()` 签名改为接收 `TiffHeader`，内部仍是"IFD0 全量扫描 → IFD1 全量扫描 → ExifIFD → MakerNote"，`Walk.fastCand`/`tryFastIfd1` 删除。口径明确为：快路只决定"何时提前结束"，不改变"最终能选出什么"。
- 2026-12-09: **JPG 接入真实动作，与 ARW 共用同一套「快路 + ladder」；机制抽成独立文件**。① 容器无关化：新增 `thumbnail/TiffThumbnailReader.java`，把 `openTiff`/`ifd1Pointer`/`fastIfd1`/`walk`/`select`/`readIfd`/`scanMakerNote` 全部迁入，所有偏移改为**相对 TIFF base**；`read()`/`probe()` 以 `BaseLocator` 为参数，文件打开/关闭/异常兜底也收敛到一处。② 新增 `thumbnail/JpegThumbnailExtractor.java`：SOI → APPn 段链（遇 SOS/EOI 即止，跳过 XMP 等非 Exif APP1）找到 `Exif\0\0` 之后的 TIFF 头得 base，再交给共享读取器 —— JPG 的提取逻辑不是第二份实现。③ `ArwThumbnailExtractor` 收成薄适配层（base 恒 0）。④ 策略改判：`ThumbnailProvider` 不再对 JPEG 直接 `0x2005` / `NONE`，`getThumbnail()` 与 `facts()` 共用同一个 `classify()`，JPG 与 ARW 一样先快路后 ladder，`ThumbCompressedSize` 报真实值。⑤ `ThumbnailResult.UNSUPPORTED_JPEG` 删除（语义已不存在）。⑥ 探针：P01 改为「Exif APP1 定位成功」，新增 P04a（无 Exif APP1 的三种成因），P30/P31/P32/P34/P35 口径改为覆盖两种容器；新增待实测 G7/G8。**未验证项**：仓内仍无 Sony 实拍 JPG 样本，P01/P34 的真实出现率与 APP1 内字节序未经实测；JPG 的 MakerNote 若写文件绝对偏移会被 base 错开、由 `FF D8 FF` 校验丢弃（漏一张，不出错字节）。
- 2026-12-09: **JPG 关掉 MakerNote 阶段（第 ③ 段）**。把「容器只知道自己在哪」升级为「容器画像」：`BaseLocator` → `ContainerProfile`，每个容器答两件事 —— `locate()`（TIFF 头在哪）与 `makerNote()`（第 ③ 段是否适用）。ARW 答「0 / 开」，JPG 答「APP1 内 TIFF 头 / 关」；`walk()` 在 ③ 之前查开关，关闭时连 `0x8769 → ExifIFD` 的跳转都不做。理由三条：`0xB028` 是 ARW 家族结构、逐对象白读 64 KB 不划算、文件绝对偏移语义在 APP1 里本就不可能对。口径与"决策而非结构不可能"的说明见 §3；新增探针 P13a（`MakerNote stage off for this container`）以区分"画像关的"与"文件缺 MakerNote"；§9 预算表标注 MakerNote 读仅 ARW。此前 B7.4 风险 1（绝对偏移错位）在 JPG 上因此不再发生 —— 那一段代码根本不执行。