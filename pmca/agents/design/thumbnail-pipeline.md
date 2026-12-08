# 缩略图生成管线设计（JPG / ARW）

> 参考：
> - `external/OpenMemories-Framework/stubs/src/main/jasmin/com/sony/scalar/`（签名级 API，方法体为空）
> - `external/OpenMemories-Framework/framework/src/main/java/com/github/ma1co/openmemories/framework/ImageInfo.java`
> - `external/PMCADemo/app/src/main/java/com/github/ma1co/pmcademo/app/`（上游可执行 demo）
> - 相关调研：[`../struct/OPENMEMORIES-AVINDEX-RAW-PAYLOAD.md`](../struct/OPENMEMORIES-AVINDEX-RAW-PAYLOAD.md)、[`../struct/OPENMEMORIES-API-MEDIA-AVINDEX.md`](../struct/OPENMEMORIES-API-MEDIA-AVINDEX.md)
>
> 目标：为 PTP/IP 服务栈（`GetThumb 0x100A`、`GetObjectInfo 0x1008`）提供**确定性**的缩略图生产能力。

---

## 1. 设计前提

| # | 前提 | 性质 |
|---|---|---|
| P1 | PTP 栈的输入是 `java.io.File`，文件可直接读取 | 成立 |
| P2 | **PTP 栈不调用 avindex**：不使用 `AvindexStore` 任何 `ContentResolver` / `Uri` / content id 接口，也不使用 `AvindexFactory` / `AvindexContentInfo` / `AvindexContentFaceInfo` | **硬约束（本版新增）** |
| P3 | stub 只在"把已有 JPEG 编成目标缩略图/预览"这类**纯算法**环节复用 | 硬约束（当前实现**不使用**任何 stub：JPEG 已被策略排除，ARW 只需取字节） |
| P4 | JPEG 解码由 Android 平台 `BitmapFactory` 保证 | 无条件成立（本链路不使用解码） |
| P5 | ARW 解码无任何保证，`OptimizedImageFactory.decodeImage` 对 ARW 的支持**不可假设** | 关键约束 |
| P6 | ARW 是 TIFF 容器，内含 JPEG 预览，可按规范自行提取 | 格式保证，不依赖固件 |
| P7 | **不重新编码、不缩放、不旋转**；内嵌 JPEG 原字节直传 | 硬约束（2026-12-08 新增） |
| P8 | `GetThumb` 无尺寸协商（唯一参数是 ObjectHandle），尺寸不构成决策依据，只用于日志分级 | PIMA 15740 §10.5.8 |

**P2 + P5 共同决定了本设计只有一个可靠内核：自解析 TIFF/EXIF + 平台 JPEG 解码。**

---

## 2. 边界裁定：stub 的三档分类

按"是否触碰 avindex 体系"把相关类分为三档。这是全文后续取舍的依据。

| 档 | 判定 | 类/方法 | 本项目可用性 |
|---|---|---|---|
| **A 纯算法** | 入参为路径/字节/图像句柄，无 ContentResolver、无 content id、无 avindex 数据源 | `graphics/OptimizedImageFactory.decodeImage(String[, Options])`、`graphics/OptimizedImage`、`graphics/JpegExporter`(+`Options`)、`graphics/imagefilter.*`（`ScaleImageFilter`/`RotateImageFilter`/`CropImageFilter`…） | ✅ 可用（可选增强） |
| **B 灰色** | 入参是路径，但类名/包归属在 avindex 体系 | `graphics/AvindexGraphics.getScreenNail(String path)` | ⚠️ 需裁定 |
| **C 排除** | 必须 `ContentResolver`/content id，或本身是 avindex 数据模型 | `AvindexStore*` 全部、`AvindexStore$Images$Thumbnails.getThumbnail(...)`、`AvindexFactory`、`AvindexContentInfo`、`AvindexContentFaceInfo`、`Images$Media.getScreennail(...)` | ❌ 不可用 |

**B 档的裁定建议**：`getScreenNail` 虽只吃路径，但类名带 `Avindex` 前缀，**无法从签名判断它是否为"查 avindex 数据库后返回记录中的预览"**。若它读 DB，则对未入索引的文件必然失败，等于隐性依赖 avindex。建议：默认不用；只有在实测证明"对未索引文件同样返回字节"后才纳入，且始终作为可选来源。

---

## 3. 核心结论

**一条输入，一条输出，一条内核；JPG 不在其中。**

```
ARW 文件 ──> TIFF/IFD（含 MakerNote）──> 内嵌 JPEG 原字节 ──> PTP GetThumb
JPG 文件 ──> 不生产缩略图，直接 0x2005（见 §4）
```

- 本链路**只服务 ARW**。JPEG 的 `GetThumb` 请求由策略拒绝，理由是它本体已是客户端可直接拉取的成品，再产一份等于一次解码 + 一次重编码，且会引入"缩略图与本体不一致"的第二种真相。
- **不重新编码、不缩放、不旋转**：内嵌 JPEG 原字节直传。`GetThumb` 无尺寸协商，尺寸由文件决定，不构成决策依据。
- stub 纯算法（A 档）不进入本链路。ARW 解码不可假设（P5），而"从 ARW 里取出它自带的 JPEG"是可保证的，两者不是同一件事。

**关于尺寸的更正（2026-12-08）**：本版之前的文字把"IFD0 缩略图通常是 160×120"当成了前提。该说法**没有格式层面的依据** —— 仓库内可查证据反而指向"尺寸逐机型/逐文件不同"（`external/exiftool/lib/Image/ExifTool/Sony.pm:2415-2422` 存在按机型列举的 `PreviewImageSize` 标签；`sony.cpp:1539-1546` 只给偏移与长度，不给宽高）。真实尺寸只能运行时从 JPEG 的 SOF 段读取。

> 完整的兜底层级、排序规则、探针表与代码结构见 [`getthumb-ladder.md`](getthumb-ladder.md)。

---

## 4. JPG 路径：不提供缩略图

**决策**：`GetThumb` 对 JPEG 对象返回 `OPERATION_NOT_SUPPORTED (0x2005)`，不生成、不传输。

| 理由 | 说明 |
|---|---|
| 无增益 | JPEG 本体已经可经 `GetObject` 原样取走，客户端自己就能缩 |
| 有代价 | 产缩略图 = 解码 + 重编码，在 2012 年前后的相机 SoC 上是纯开销 |
| 两种真相 | 缩略图与本体可能不同步（旋转、编辑），客户端无从判断以谁为准 |

**此前版本的错误**：曾把平台 `android.media.ExifInterface.getThumbnail()` 列为 JPG 主路。该 API 本身可用（framework 非相机实现即此法，`framework/ImageInfo.java:203-205`），但它与"pmca 是否需要给 JPEG 提供缩略图"是两个问题 —— 前者是能力，后者是策略，本版明确选择不做。`ExifInterface` 仍用于 §7 的**元数据**读取，职责收窄。

### 4.1 为什么不使用 `AvindexContentInfo.getThumbnail()`

该 API **确实可用**且是现成的：上游 `ImageInfo.CameraImageInfo.getThumbnail()` 即 `new ByteArrayInputStream(info.getThumbnail())`（`ImageInfo.java:102-104`），`PMCADemo/PlaybackActivity.java:44` 再交给 `BitmapFactory.decodeStream` 解码 —— 等于实证了它返回的是可直接解码的 JPEG。

但它属 **C 档**（avindex 数据模型），在 P2 约束下排除。记录于此仅有两个用途：

1. **口径参考**：确认相机侧缩略图是标准 JPEG（尺寸以 `ImageInfo.java:307` 注释为参考，不作为文件结构事实）；
2. **交叉验证**：真机调试期可临时用它比对"自解析结果 vs 官方结果"，确认提取器正确，但不进入产品代码。

---

## 5. ARW 路径：提取内嵌 JPEG

### 5.1 结构

| 位置 | 标签 | 内容 |
|---|---|---|
| IFD0 | `0x0201` JPEGInterchangeFormat（偏移）/ `0x0202` Length | 缩略图，尺寸逐机型不同 |
| IFD1（IFD0 的 next-IFD） | 同上 | 同上或略大 |
| ExifIFD → MakerNote `0xB028` | `0x0088` / `0x0089` | 另一处缩略图指针（见 `getthumb-ladder.md` §3.3） |
| SubIFD（IFD0 的 `0x014A` 指向） | 同上 | 大预览，**本链路不使用** |

**尺寸一栏不再给"典型值"**：三处位置都可能命中，实际尺寸必须从选中那张 JPEG 的 SOF 段读取。

### 5.2 提取算法要点

1. 只读**文件头切片**（建议 256 KB）：TIFF 头 + IFD0 + IFD1 + SubIFD 指针通常都在此范围内；
2. 解析字节序（`II`/`MM`）、magic `42`、IFD0 偏移；
3. 遍历条目取 `0x0201`/`0x0202`；**注意值内联规则**：类型 SHORT/LONG 且 count 为 1 时，值直接存放在条目的值域，而非指向偏移；
4. 校验：`offset + length <= fileLength`、首字节 `FF D8 FF`、末字节 `FF D9`；
5. 按需跳 IFD1 / SubIFD 重复，按目标尺寸选图。

**禁止做法**：全文扫描 `FF D8 FF`。ARW 的 MakerNote 与未压缩原始数据中假阳性极多，且会命中缩略图之外的数据。必须按 IFD 偏移与长度精确截取。

### 5.3 提取后处理

```
命中候选（任意尺寸）──> 原字节直传 GetThumb（不缩放、不重编码）
```

**没有"目标尺寸"这一步**。`GetThumb` 无尺寸参数，客户端会自行缩放；服务端只负责给出文件自己声明的那张图。长边大于 1920 时仅把日志级别从 DEBUG 提到 INFO（`ThumbnailProvider.LONG_EDGE_INFO_THRESHOLD`）。

若将来确实需要服务端缩放（例如非标准预览通道），才用 `BitmapFactory` + `inSampleSize`（**只能 2 的幂，用 ceil**）+ `RGB_565`；该分支不在当前实现中。

---

## 6. 统一管线

### 6.1 代码结构（已实现）

| 文件 | 职责 |
|---|---|
| `thumbnail/ThumbnailFacts.java` | ObjectInfo 用的事实值对象（formatCode / byteSize / 尺寸 / present / detail），不带负载字节 |
| `thumbnail/ThumbnailResult.java` | 结果值对象（status / jpeg / 尺寸 / 来源 / detail） |
| `thumbnail/JpegSofParser.java` | `looksLikeJpeg`、`readSize` —— 从 SOF 段读宽高，不解码 |
| `thumbnail/ArwThumbnailExtractor.java` | IFD0 → IFD1 → MakerNote 的指针收集、候选校验与排序；`probe()` 只读头部，`read()` 取字节 |
| `thumbnail/ThumbnailProvider.java` | 格式分支、阈值日志、计时、`facts()` + 缓存；PTP 栈唯一入口 |

策略与机制分开：`ThumbnailProvider` 决定"给不给、怎么记日志"，`ArwThumbnailExtractor` 决定"怎么从 TIFF 里挖字节"。

### 6.2 决策流程

```
输入 (path, name, mimeType)
  │
  ├─ 判定 JPEG ────────────────────> 0x2005（策略，§4）
  ├─ 判定非 ARW ───────────────────> 0x2005
  │
  └─ ARW
       ├─ ① IFD0 0x0201/0x0202
       ├─ ② IFD1（next-IFD）
       ├─ ③ ExifIFD → MakerNote 0xB028 → 0x0088/0x0089
       │
       ├─ 候选集合 ─> 校验（长度/范围/FFD8FF/SOF）
       │             └─> 排序：有 SOF 优先 → 长边最短 → 阶梯顺序
       │
       ├─ 有结果 ─> 原字节直传（≤1920 DEBUG / >1920 INFO / 无 SOF INFO）
       └─ 无结果 ─> 0x2005
```

同一条阶梯还服务 `GetObjectInfo`：`probe()` 走到"选中候选"为止就返回（每候选只读 ≤16 KB 头部），不取字节；`read()` 再补一次整段读。两个出口共用 `walk()` + `select()`，因此 ObjectInfo 声明的字节数与 `GetThumb` 实发字节数必然相等。

ARW 走阶梯前先过一道**独立**快路：读 16 B TIFF 头，再读 IFD0 的 2 B 计数与尾部 4 B next 指针来定位 IFD1（TIFF 没有 IFD1 固定偏移，这两处省不掉），只取 IFD1 的 `0x0201/0x0202`；SOF 恰为 160×120 即命中并返回，IFD0 条目数组、ExifIFD、MakerNote 全不读。未命中则由**未裁剪的完整阶梯**从头跑：IFD0 与 IFD1 都全量扫描，IFD1 候选照常进排序。尾缀 `.jpg`/`.jpeg` 与其它格式在第 0 层就返回，不打开文件。详见 [`getthumb-ladder.md`](getthumb-ladder.md) §3。

### 6.3 与 PTP 对接

| opcode | 行为 |
|---|---|
| `GetThumb (0x100A)` | 上图的直传结果，写入数据阶段；失败 `0x2005` |
| `GetObjectInfo (0x1008)` | 非目录对象调 `facts()`：JPG/非 ARW 写 0；ARW 探测到内嵌 JPEG 则写 `0x3801` + 真实字节数 + SOF 尺寸，探测不到写 0。与 `GetThumb` 共用同一套候选选择逻辑，size 与实发字节数必然一致。见 `getthumb-ladder.md` §8.2 |
| `GetObject (0x1009)` | 全尺寸原图，JPEG/ARW 都走原文件流 |

`GetThumb` 的数据阶段是一次性的 `sendInMemoryAndRespond`（≤2 MB 上限），不占 `GetObject` 的单事务槽。

---

## 7. 元数据（无 avindex 后的替代）

P2 排除了 `AvindexContentInfo`，元数据必须自持。分两条：

| 格式 | 方案 | 覆盖 |
|---|---|---|
| JPG | `android.media.ExifInterface` | 标准 EXIF 全部字段，足够填 PTP `ObjectInfo` |
| ARW | 自解析 TIFF：IFD0 + ExifIFD（`0x8769`）+ GPS IFD（`0x8825`） | 标准 EXIF 全部字段 |
| ARW（可选） | 复用仓库既有 TIFF 解析（`app/src/binding/rust/rawler_fotlab/src/intermediate.rs` 已用 `TiffCommonTag::SubIFDs`） | 减少重复实现 |

**代价需明示**：放弃 `AvindexContentInfo` 意味着拿不到 `TAG_MK_NOTE_*` 那批 Sony 私有字段（CreativeStyle、PictureEffect、WB 微调等）。对 PTP `ObjectInfo` 无影响（标准字段够用）；若将来需要私有字段做厂商扩展，需单独立项，且仍可走"自解析 MakerNote"而非 avindex。

---

## 8. 旋转

**本链路不旋转**：内嵌 JPEG 原字节直传，`Orientation` 保持文件里的原值。客户端拿到的是"相机自己写进文件的那张图"，转正是客户端的事。

这与上一版的取舍不同，理由是本版确立的 B4（不重新编码）优先级更高：一旦旋转就必须解码 + 重编码，代价与收益不成比例。

副作用（可接受）：竖拍文件的 `GetThumb` 宽高比与其 `ImagePixWidth/Height` 不一致。PTP 无字段表达旋转，客户端若需要正立显示，自行读 EXIF `0x0112`。

---

## 9. 失败面与 PTP 语义

| 情形 | 行为 |
|---|---|
| JPEG 对象 | `GetThumb` 返回 `OPERATION_NOT_SUPPORTED (0x2005)`（策略，§4） |
| 非 ARW 的其它格式 | `OPERATION_NOT_SUPPORTED (0x2005)` |
| ARW 无任何缩略图指针（IFD 与 MakerNote 都空） | `OPERATION_NOT_SUPPORTED (0x2005)` |
| ARW 有指针但全部校验失败 | `OPERATION_NOT_SUPPORTED (0x2005)` |
| 有 JPEG 但 SOF 解不出尺寸 | **正常返回**原字节，INFO 记录 |
| 长边 > 1920 | **正常返回**原字节，INFO 记录 |
| 文件读取异常 / 畸形文件 | `OPERATION_NOT_SUPPORTED (0x2005)`，`catch Throwable` |
| handle 不在 catalog / 是目录 | `INVALID_OBJECT_HANDLE (0x2009)` |

**不要返回占位图**：客户端会把它当真实缩略图缓存。

完整探针表见 [`getthumb-ladder.md`](getthumb-ladder.md) §7（P01–P28）。

---

## 10. 资源预算

| 指标 | 量级 | 依据 |
|---|---|---|
| 元数据读 | 2–4 次小读，16 B–6 KB | TIFF 头 / IFD0 / IFD1 / ExifIFD |
| MakerNote 读 | 1 次，≤ 64 KB | `MAX_MAKER_NOTE_BYTES` |
| 单候选读 | ≤ 2 MB（实际通常 5–50 KB） | `MAX_THUMB_BYTES` |
| 峰值堆 | 一份被选中候选的 `byte[]` | 无 Bitmap、不读原图 |
| 首次响应延迟 | 目标 P50 < 20 ms（需实测） | 3–5 次 `readFully` + 纯算术 |

相机内存紧张：**禁止**把整个 ARW 读入 `byte[]`；本实现全部为定位读。

---

## 11. A 档纯算法：不进入本链路

`OptimizedImageFactory.decodeImage` + `JpegExporter` 仍是唯一能把 `OptimizedImage` 变成字节的通道（`graphics/OptimizedImage` 继承 `DeviceMemory`，只有 `isValid()`/`release()`，无像素访问器），但本链路**不使用它**：

| 原因 | 说明 |
|---|---|
| 对 ARW 不可假设 | 用户明确否掉该假设（P5） |
| 对 JPEG 无必要 | JPEG 已由 §4 策略拒绝，不产缩略图 |
| 违反 B4 | 它的唯一出口就是重编码 |

保留记录仅为将来若出现"非标准预览通道"需求时的候选方案，届时需重新过 §2 的边界裁定表。

---

## 12. 待实测清单

缩略图相关的验证项已随实现迁移到 [`getthumb-ladder.md`](getthumb-ladder.md) §11（G1–G6：指针所在 IFD、MakerNote 基址、尺寸分布、两来源是否同段、端到端耗时、客户端接受度）。

仍在本文档范围内的两项：

| # | 验证项 | 判据 |
|---|---|---|
| T1 | 自解析结果与相机侧 `AvindexContentInfo.getThumbnail()` 是否一致 | 同一文件两法对比字节/尺寸（仅调试期，产品代码不用） |
| T2 | 相机固件的 `ExifInterface` 是否被裁剪（影响 §7 元数据方案） | 构造常用 TAG 能否读出 |

T1 是唯一能验证提取器正确性的手段，值得在调试分支保留；其余项可在 PC 上离线跑，不依赖真机。

---

## 13. 与既有调研的关系

- 本文上一版把 `AvindexContentInfo` / `getScreenNail` 列为 JPG 主路，**在 P2 约束下已被推翻**：两者分别属 C 档与 B 档。
- 上一版还以 `ExifInterface.getThumbnail()` 作为 JPG 兜底，**本版按"JPEG 不提供缩略图"的策略再次推翻**（§4）；`ExifInterface` 的职责收窄到元数据（§7）。
- 本文确立了新的边界裁定表（§2），后续任何涉及 stub 的设计都应先过这张表。
- 保留了 [`../struct/OPENMEMORIES-AVINDEX-RAW-PAYLOAD.md`](../struct/OPENMEMORIES-AVINDEX-RAW-PAYLOAD.md) 的事实性结论（无 `getRawImage`、RAW 只能经 `_data` 路径、`_data` 单列单路径），其"以 decodeImage 为主力"的方案性建议已废弃。

---

## Change History

- 2026-12-08: 首次创建。确立"JPG 走 stub 直取、ARW 提取内嵌 JPEG 后复用同一路径"的双输入单输出管线；以 ARW 解码不可假设为支点；穷举 stub 缩略图方法并附 3 条实证证据。
- 2026-12-08: **按"PTP 栈只走 java.io.File、不调用 avindex"重写**。新增 P2/P3 硬约束与 §2 三档边界裁定表（A 纯算法 / B 灰色 / C 排除）；据此推翻上一版的 JPG 主路——`AvindexContentInfo` 属 C 档、`getScreenNail` 属 B 档，JPG 与 ARW 因此合流到同一个自解析提取器，另以平台 `ExifInterface.getThumbnail()` 兜底（有 framework 非相机实现作先例）；新增 §7 元数据替代方案（含放弃 MakerNote 私有字段的代价）、§11 A 档纯算法的受控用法；实测清单调整为 T1–T7，新增"自解析 vs 官方结果"的交叉验证项。
- 2026-12-08: **按实现的 GetThumb 策略再修正三处**。① JPG 不再兜底出缩略图：`GetThumb` 对 JPEG 一律返回 `0x2005`（§4），`ExifInterface` 职责收窄到元数据；② 删除"IFD0 缩略图 ≈160×120"这一无格式依据的前提（§3、§5.1、§5.3），尺寸改为运行时从 SOF 读取，长边 1920 只作日志分级；③ 旋转（§8）改为"不旋转"，以维持"不重新编码"（B4）的优先级。新增 §6.1 的实现文件清单与 §12 的验证项迁移说明，兜底层级细节全部移入 [`getthumb-ladder.md`](getthumb-ladder.md)。
- 2026-12-08: **§6.3 的 ObjectInfo 行修正**。原文写"`ThumbFormat`/`ThumbPixWidth`/`ThumbPixHeight` 仍为 0（逐对象解析代价过高）"——代价可以用"只读候选头部 + facts 缓存"压下去，而报 0 的后果是客户端不发 `GetThumb`（PIMA 15740 §5.5.2/§10.4.8 与实测 gating 一致）。改为：非目录对象调 `facts()` 探测，ARW 有内嵌 JPEG 则如实声明 `0x3801` + 字节数 + SOF 尺寸，与 `GetThumb` 共用选择逻辑。
- 2026-12-08: **加入第 0 层格式路由与 IFD1 快路（性能）**。① 尾缀优先判定，`.jpg`/`.jpeg` 与其它格式直接返回，不打开文件；② ARW 先只看 IFD1，SOF 恰为 160×120（DCF *preferred*，非强制）即命中并立即返回，不读 MakerNote、不探测其它候选；③ 缺失/无 SOF/尺寸不符才落回完整阶梯。§6.2 补一段说明，细节见 `getthumb-ladder.md` §3。
- 2026-12-08: **快路改为独立路径**。上一版把快路嵌在阶梯内部（先全量扫 IFD0 再判 160×120 提前返回），语义纠缠且仍需读 IFD0 条目数组。改为独立 `fastIfd1()`：只读 16 B 头 + IFD0 的 2 B 计数 + 4 B next 指针 + IFD1 + ≤16 KB 头部；阶梯保持未裁剪，IFD0/IFD1 都全量扫描。§6.2 说明同步更新。