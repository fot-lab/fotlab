# 缩略图提取：ARW IFD1 快路（已实践成功案例）与 JPG IFD1（未决问题）

- 状态: Mixed —— Part A 为 Accepted（已落地、CI 验证）；Part B 为 Open Question（无结论、待决策）
- 优先级: P2
- 创建: 2026-12-08
- 基准: `refactor(pmca): make the IFD1 fast path independent of the ladder` 之后（CI run 48049964939，三 job 全 success）
- 关联: [`../design/getthumb-ladder.md`](../design/getthumb-ladder.md)（§3 三层结构、§7 探针表）、[`../design/thumbnail-pipeline.md`](../design/thumbnail-pipeline.md)、[`../design/transfer-layer.md`](../design/transfer-layer.md)（§5.8 / §5.11）
- 范围: 仅 pmca。不涉及主程序侧的缩略图 gating 逻辑（那部分另见 `rules/REVIEW/`）。

## 文档定位

本文件把两件事分开归档：

- **Part A —— 已实践成功的案例**：ARW 内嵌缩略图的"独立快路 + 完整阶梯"双层结构。它在真实代码里跑通了、编译过了、CI 全绿，结构上也闭合，因此可以当作后续同类优化的模板复用。
- **Part B —— 未决问题**：JPG 是否同样带 IFD1 小缩略图、DCF v1.0 与 PIMA 15740 是否对此有强制规定。这一部分**只做了取证，没有做任何决策**，也不改代码。

两者放在同一文件，是因为它们是同一个机制的两面：Part B 的技术可行性判断，直接建立在 Part A 验证过的那套 IFD 读取代码之上。

---

# Part A —— 已实践成功案例：ARW IFD1 独立快路

## A1. 问题形态

早期实现把 ARW 的缩略图探测当成"一条从 IFD0 开始的全量扫描"，导致两个后果：

1. **性能**：每次 `GetObjectInfo` 或 `GetThumb` 都要走完 ARW 整条探测链（IFD0 全量条目 → IFD1 → ExifIFD → MakerNote 三种 base 探测），路径深、读放大明显。ILCE-7 系列 ARW 的 IFD0 有 40–60 个条目，只是扫这一层就是数百字节的随机读。
2. **语义混杂**：早期版本把"提前命中返回"写在阶梯内部——先全量扫 IFD0，再判断 160×120 提前 `return`。结果是"命中也要付 IFD0 条目数组的钱"，而且"提前结束"和"完整扫描"两套语义搅在同一个函数里，后续维护容易改错。

## A2. 现在结构：第 0 层尾缀路由 / 第 1 层独立快路 / 第 2 层完整阶梯

```
第 0 层  尾缀 / MIME 路由（ThumbnailProvider）
         jpg|jpeg 或 looksJpeg  → 不做缩略图，返回"不支持的操作"
         arw|sr2 或 looksArw     → 进入第 1 层
         其他                     → 不做处理

第 1 层  独立快路 fastIfd1()（read() / probe() 在进阶梯前调用）
         16 B TIFF 头
         → IFD0 的 2 B 条目计数
         → IFD0 尾部 4 B next 指针
         → IFD1
         → 只取 0x0201 / 0x0202
         → 读该候选 ≤16 KB 头
         → JpegSofParser 解 SOF
         → SOF 恰为 160×120 ? 命中即返回 Candidate : 落到第 2 层

第 2 层  完整阶梯 walk()（未做任何裁剪）
         IFD0 全量条目（0x0201/0x0202 + 0x8769 + 0x927C）
         → IFD1 全量条目（候选进集合）
         → ExifIFD
         → MakerNote（三种 offset base 探测：MakerNote+12 / MakerNote / TIFF base 0）
         → 候选集合 → 校验（FF D8 FF）→ 排序 → 取字节
```

关键点是：**第 2 层没有被裁剪**。IFD0 与 IFD1 在阶梯里都是全量扫描，快路命中不代表阶梯少了一段。快路是旁路口，不是阶梯的短路。

## A3. 为什么 IFD0 的"帧"省不掉，但"内容"能省

TIFF 里 **IFD1 没有固定偏移**——它的地址只存在于 IFD0 尾部那 4 字节 next 指针里；而要定位那 4 字节，必须先读 IFD0 头部的 2 字节条目数（`ifd0Offset + 2 + 12 × count`）。所以：

| IFD0 的组成部分 | 快路 | 阶梯 |
| --- | --- | --- |
| 16 B TIFF 头（字节序 / magic / IFD0 偏移） | 读 | 共用同一份（`openTiff()` 只解析一次） |
| 2 B 条目计数 | 读（要算尾指针位置） | 读 |
| 条目数组（40–60 条，数百字节） | **不读** | 全量读 + 标签扫描 |
| 尾 4 B next 指针 | 读 | 随 `readIfd` 读 |

省下来的正是条目数组与其中的标签扫描——恰是快路里最占时的部分。这条"帧可留、内容可挪"的结论，是本次重构最关键的一个判断，也是它区别于"伪快路"的地方。

## A4. 命中语义与一致性

- `read()`（GetThumb）与 `probe()`（GetObjectInfo）调用**同一个** `fastIfd1()`，命中时拿到同一 offset / length。
- 因此 ObjectInfo 声明的 `ThumbCompressedSize` 与 GetThumb 实发字节数**恒等**，不会出现"声明有、实际发不出"或"发得比声明多"。
- `read()` 若在快路命中点重读失败（文件被替换 / 截断），落回阶梯重新校验，不会与 ObjectInfo 的声明矛盾。
- 缓存：`ThumbnailProvider.facts()` 有 512 条 LRU（键 path，失效条件 `(mtime, length)`），`GetObjectHandles` 阶段不探测缩略图。

## A5. 成本

| 情形 | 读操作 |
| --- | --- |
| 快路命中 | 16 B + 2 B + 4 B + IFD1 条目 + 1 次 ≤16 KB |
| 快路未命中 | 上述 + 完整阶梯（多一次 16 B 头与 IFD1 条目，可忽略） |

常量：`SOF_PROBE_BYTES = 16 KB`、`MAX_THUMB_BYTES = 2 MB`、`MAX_MAKER_NOTE_BYTES = 64 KB`、`MAX_IFD_ENTRIES = 512`、`DCF_THUMB_WIDTH/HEIGHT = 160/120`。

## A6. 排序语义（阶梯内，必须保持）

有 SOF 优先 → 长边最短 → 同长边保留先出现者（IFD0 > IFD1 > MakerNote）。长边 1920 阈值（`LONG_EDGE_INFO_THRESHOLD`）**只影响日志级别，不影响选谁、也不影响传输**：超过 1920 的照样原字节直传，只是多一条 INFO。

## A7. 这个案例"成功"到什么程度（边界声明）

已成立的部分：

- 结构闭合：快路与阶梯互不依赖，删除了 `Walk.fastCand` / `fastW` / `fastH` / `tryFastIfd1`。
- 代码可编译：CI run 48049964939 三 job 全 success（`pmca APK (ilce7m1)` / `pmca SPK` / `PMCA RC Release`）。
- 语义一致：ObjectInfo 声明与 GetThumb 实际字节同源。

**尚未成立**的部分（不要把它当成已验证收益）：

- 真机命中率未回填。P34（`IFD1 hit, 160x120`）与 P35（`IFD1 thumb not 160x120`）这两个探针的比例，才是快路真实收益的唯一判据。
- 若 P35 长期占多数且尺寸集中在 1616×1080，说明该机型 IFD1 存的是大预览，快路收益趋零。
- 快路命中会完全跳过 MakerNote。若某机型把 160×120 只放在 MakerNote、IFD1 放别的，这类文件会落到阶梯（结果仍正确，只是快路对它们无收益）。

## A8. 为什么值得当作模板复用

这套结构的可迁移性来自一个结构性事实：**TIFF 家族里"缩略图挂在 IFD1 的 0x0201/0x0202"是通用形态**，不限于 ARW。因此"先找 IFD1、只看 160×120、命中即返回、不碰 MakerNote"这个快路判据，理论上可以套到任何 TIFF 结构的容器上——这正是 Part B 要追问的地方。

---

# Part B —— 未决问题：JPG 是否也有 IFD1 小缩略图

## B1. 问题拆解

1. **结构问题**：JPG 文件里是否存在 IFD1 这种"小缩略图"结构？
2. **规范问题**：DCF v1.0 或 PIMA 15740 是否有条文规定它**必须存在**？尺寸是否被规定？
3. **工程问题**（由 1、2 派生）：pmca 当前对 JPG 一律返回"不支持的操作"，这是否站得住？

## B2. 取证结果

### B2.1 结构：JPG 的 IFD1 与 ARW 的 IFD1 是同一套机制、同一组 tag

Exif JPEG 的文件体是「SOI + APP1 + 图像数据」，而 **APP1 内部装的是一段完整的 TIFF 结构**（文件头 + 0th IFD + 1st IFD）。缩略图同样挂在 1st IFD，同样用 `0x0201`（JPEGInterchangeFormat，指向 SOI）+ `0x0202`（长度）定位，`Compression` 置 6。

Exif 标准（CIPA DC-X008-2016 / JEITA CP-3451D）原文：

> "The 1st IFD **may** be used to record a thumbnail image."（§4.5.4）
>
> "An Exif-specific recording method is used to record compressed thumbnails. In this case the Compression tag value is set to '6' and tags in the 1st IFD (JPEG Interchange Format, JPEG Interchange Format Length) are used to designate the location and size. The images are recorded at the designated location as a JPEG stream (from SOI to EOI) conforming to the JPEG Baseline DCT format."（§4.5.8）
>
> 「JPEGInterchangeFormat」："The offset to the start byte (SOI) of JPEG compressed thumbnail data. **This shall not be used for primary image JPEG data.**"
> 「JPEGInterchangeFormatLength」："Compressed thumbnails shall be recorded in **no more than 64 KBytes**, including all other data to be recorded in APP1."
>
> —— <https://home.jeita.or.jp/tsc/std-pdf/CP-3451D.pdf>

差别只在**容器层级**：ARW 是 TIFF 顶层就有 IFD0/IFD1；JPG 是 APP1 内部那段 TIFF 才有 IFD0/IFD1。

仓库内 exiftool 的实现把这点写得很直白（`external/exiftool/lib/Image/ExifTool/Exif.pm:1152-1157`）：

> "called JPEGInterchangeFormat in the specification, this is ThumbnailOffset in **IFD1 of JPEG** and some TIFF-based images, ... PreviewImageStart in MakerNotes and IFD0 of ARW and SR2 images"

同文件 `1174-1182` 进一步说明：JPEG 压缩缩略图在 TIFF 容器里"按 Exif 规范不该放"，但 CR2/ARW/SR2/PEF 这些 TIFF-based RAW 恰恰用 IFD1 放它——即"同一个位置，JPEG 与部分 RAW 共用"。

### B2.2 规范：Exif 定为可选，DCF 只管"形态"，PIMA 用 preferred

**Exif 明确把"录不录缩略图"定为可选**：

> "No limit is placed on the size of thumbnail images. **It is optional to record thumbnails but it is recommended that they be recorded if possible**, unless hardware or other restrictions preclude this."（§4.5.8）
>
> "The recording of thumbnail images is an **optional** specification of the Exif/DCF reader. It is therefore **allowable to have Exif files with and without thumbnails**."（§4.8.2）

**DCF 规定的是"如果录，就必须是 160×120 且 4:2:2"，不是"必须录"**：

> "The number of pixels for thumbnail recording **shall be 160 horizontal pixels by 120 vertical pixels**, chosen as a size large enough to enable the image to be recognized. **Any other pixel size shall not be used.**"（DCF v2.0 §4.4.6.3）
>
> Table 7「DCF Basic Thumbnail Data Format」：Compressed (JPEG) / **160 x 120 (fixed)** / 4:3 (fixed) / 4:2:2 (fixed) / sRGB
>
> —— <https://www.kronometric.org/phot/std/DC-009-2010_E.pdf>

DCF 自述的强制范围也是"形态"而非"存在"："DCF, in stipulating as mandatory items the rules for directory and file naming and **the form of thumbnail image recording**, establishes as a minimum condition that a DSC ... shall implement level 1 playback compatibility."；Level 1 阅读器的义务是 "shall read and display the corresponding DCF basic thumbnail"。

**PIMA 15740 在"有没有"上比 Exif 更硬，在"多大"上则是 preferred**：

> §4.2.2 "The DSPS **shall provide support for thumbnails** as described in Clause 6.1."
>
> §6 "The DSPD ... **shall provide a thumbnail** (e.g. reduced size) image using one of the two thumbnail image file formats defined in this clause."
>
> §6.1 "The thumbnail images provided by a DSPD shall be either compressed JPEG images or uncompressed TIFF images. Compressed JPEG images are preferred." + "The device **may optionally** be capable of producing a thumbnail for non-still-image object formats, such as video clips, audio formats, etc."
>
> §6.1.1 "it is **preferred** that the thumbnails meet the thumbnail image data format requirements specified in **section 3.3.6 of 'Design rule for Camera File system' (DCF), version 1.0**. These requirements include: JPEG compression using 4:2:2 ... and **160 x 120 pixel image record with a 4:3 aspect ratio**"
>
> §11.3.16 `0x2010 Thumbnail_Not_Present`："a data object exists with the specified ObjectHandle, but the data object **does not contain a producible thumbnail**"
>
> —— <https://people.ece.cornell.edu/land/courses/ece4760/FinalProjects/f2012/jmv87/site/files/pima15740-2000.pdf>

最后这条对本项目特别有价值：PTP 标准本身承认"对象存在但没有可产出的缩略图"是**合法状态**，并给了专门的响应码。

### B2.3 证据强度分级

| 论断 | 证据 | 强度 |
| --- | --- | --- |
| JPG 的 IFD1 机制与 ARW 同构、同 tag | Exif §4.5.4 / §4.5.8 + exiftool 实现 | **强**（标准原文 + 实现互证） |
| 缩略图"存在"是可选 | Exif §4.5.8 / §4.8.2 | **强**（原文） |
| 若存在，尺寸固定 160×120 / 4:3 / 4:2:2 | DCF v2.0 §4.4.6.3 + Table 7 | **强**（原文） |
| DCF v1.0 §3.3.6 即该条要求的出处 | PIMA §6.1.1 的转述 | **中**（二手转述，未见 v1.0 原文） |
| PIMA 只把 160×120 列为 preferred | PIMA §6.1.1 "it is preferred" | **强**（原文） |
| 相机直出 JPG 普遍带 IFD1 | 无规范依据，仅为经验/实现侧观察 | **弱**（本项目内无真实样本可验） |

## B3. 三个子问题的当前答案

| 子问题 | 结论 | 性质 |
| --- | --- | --- |
| JPG 有没有 IFD1 这种小缩略图 | **有**，与 ARW 同构同 tag，只是位于 APP1 内的 TIFF 结构 | 结构事实 |
| 是不是必须有 | **不必须**。Exif 明写 optional；PTP 用 `0x2010` 承认"有对象无缩略图" | 规范事实 |
| 如果有，尺寸多少 | DCF 合规文件**固定 160×120 / 4:3 / 4:2:2**，"Any other pixel size shall not be used"；但 PTP 只列为 preferred | 规范事实 |

## B4. 证据缺口（未闭合，需另行取证）

1. **DCF v1.0 原文未获权威托管副本**。CIPA 免费公开的是 DCF v2.0（DC-009-2010）。v1.0 §3.3.6 的存在与内容目前只有 PIMA §6.1.1 的转述 + 二手资料，**不能当作逐字原文引用**。
2. **无真实样本实测**。"相机直出 JPG 是否普遍带 IFD1 160×120"在本仓库内没有任何可验证样本（`external/exiftool/t/` 下无 Sony 实拍 JPG/ARW）。
3. **未核对 Sony 专有行为**。ILCE-7 系列 JPG 的 IFD1 是否存在、尺寸是否 160×120，没有机型级证据。

## B5. 对 pmca 的影响（三个候选方向，本文件不做决定）

当前实现对 JPG 一律返回 `0x2005 OPERATION_NOT_SUPPORTED`，`ThumbCompressedSize` 报 0。结合 B2 的取证，这条路线的性质是：

- **是策略选择，不是技术不可能**：Sony 相机 JPG 若带 IFD1，理论上可复用与 ARW 完全相同的提取器，增量成本只是"跳 SOI/APPn 段找到 APP1 里的 TIFF 头"这一层段解析（ARW 是直接读文件头）。
- **存在标准层面的张力**：PIMA §5.5.2 把 "In order for an object to be referred to as an image, it must be able to produce a thumbnail" 写进了 ObjectInfo 语义，§10.4.8 又让客户端据此决定是否发 GetThumb。对 JPG 报 0 并拒绝 GetThumb，严格讲偏离了"图像对象应能产出缩略图"的期望，只靠"客户端 fallback 到 GetObject 取整图"兜住。

候选方向（仅陈列，各附影响面）：

| 方向 | 内容 | 影响面 | 风险 |
| --- | --- | --- | --- |
| Q1 维持现状 | JPG 继续 `0x2005` + size 0 | 无改动 | 与 §5.5.2 的"图像对象"语义有张力；若真机 JPG 带 IFD1，等于白丢 |
| Q2 打通 JPG IFD1 | 新增 APP1 段解析，复用 `ArwThumbnailExtractor` 的 IFD 逻辑 | 新代码一层段解析 + 路由器多一个分支；ObjectInfo 改为报真实 size | 需先有实拍 JPG 样本验证；APP1 内为小端/大端 TIFF，需与 ARW 路径共用 `openTiff()` 的字节序判断 |
| Q3 拒绝码对齐标准 | 有对象无缩略图时用 `0x2010 Thumbnail_Not_Present` 取代 `0x2005` | `PtpStd` 加常量 + `handleGetThumb` 分支 | 客户端对 `0x2010` 的兼容性未知，需实测 |

## B6. 若将来落地 Q2，最小增量（仅评估，不承诺）

```
定位：跳过 SOI 后在 APPn 段链上找 APP1（"Exif\0\0" 标识）
      → 得到 TIFF 头基址 base → 后续与 ARW 完全同构
复用：openTiff() / ifd1Pointer() / fastIfd1() / walk() 全部沿用（只需把 base 作为参数）
假设：缩略图流不含 APPn/COM、≤64 KB（Exif 强制），因此原字节直传依然成立
验证：需要至少一份 Sony 实拍 JPG，确认 IFD1 存在与尺寸分布
```

注意：这不是排期，也不是承诺。触发条件是"拿到实拍 JPG 样本"，见 B4。

---

## 待办与触发条件

| 编号 | 事项 | 触发条件 | 归属 |
| --- | --- | --- | --- |
| T1 | 回填 P34/P35 探针比例 | 真机联调 | Part A 收益判定 |
| T2 | 获取 Sony 实拍 JPG（含 EXIF）样本 | 有卡可导出 | B4-2 / Q2 前置 |
| T3 | 用 exiftool 核对 JPG 样本的 IFD1 存在性与尺寸 | T2 完成 | B4-3 |
| T4 | 决定 Q1 / Q2 / Q3 | T1、T3 有结果后 | 需拍板 |
| T5 | 补 DCF v1.0 §3.3.6 原文 | 找到权威副本 | B4-1 |

## Change History

- 2026-12-08: 初版。Part A 归档 ARW IFD1 独立快路（`refactor(pmca): make the IFD1 fast path independent of the ladder`，CI 48049964939 三 job 全绿）为已实践案例，含"IFD0 帧可留/内容可挪"的结构判断与"快路命中不等于阶梯裁剪"的边界声明、"真机收益未验证"的诚实标注。Part B 归档 JPG IFD1 取证：结构上同构同 tag（Exif §4.5.4/§4.5.8 + exiftool 实现互证）、存在性 Exif 定为 optional、尺寸 DCF 固定 160×120 而 PTP 仅作 preferred；列三个候选方向 Q1–Q3 与五项待办，均未做决定、未改代码。