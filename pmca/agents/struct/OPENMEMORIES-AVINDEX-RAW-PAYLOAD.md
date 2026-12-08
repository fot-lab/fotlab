# Avindex 的边界问题 — 缩略图格式、目录可见性、RAW 载荷与 `_data` 语义

> 源码基线：`external/OpenMemories-Framework/stubs/src/main/jasmin/com/sony/scalar/`（Jasmin 汇编，**仅签名、方法体为空**）与 `external/OpenMemories-Framework/framework/src/main/java/com/github/ma1co/openmemories/framework/`。
> 关联文档：[`OPENMEMORIES-API-MEDIA-AVINDEX.md`](OPENMEMORIES-API-MEDIA-AVINDEX.md)（AvindexStore 全家签名级清单）、[`OPENMEMORIES-STUBS-OVERVIEW.md`](OPENMEMORIES-STUBS-OVERVIEW.md)（stubs 全景与方法论）。

## 0. 结论摘要

| 问题 | 结论 | 置信度 |
|---|---|---|
| `getThumbnail` 能否返回 ARW 缩略图？ | **能，且与格式无关**。缩略图按 content id 取，不按载荷格式分派。既不是"只支持 JPEG"，也不是"什么都行" —— 受索引建立状态约束 | 高（结构推断，待真机确认） |
| stub 能否看出 avindex 浏览哪些目录？ | **看不出**。全 stubs 无 `DCIM`/`MSDCF`/`/mnt` 常量，目录行为封装在固件 provider 内 | 确定（全量搜索 0 命中） |
| 有 `getRawImage`/`getArwImage` 吗？ | **没有**。载荷访问器只有 JPEG 一条；RAW 只有类型常量与标志列 | 确定（方法集穷举） |
| 索引给出的 `_data` 会给 RAW 吗？ | **只给一条路径，不存在"raw 路径"字段**。RAW-only 时必然是该 `.ARW`；RAW+JPEG 时是"代表文件"，指向哪个不可判定 | 结构确定 / 指向待实测 |

**结论内核**：avindex 是"内容索引 + JPEG 视图"的抽象 —— 不是文件系统浏览器，不是 RAW 容器读取器；但索引给出的文件路径并不限定载体格式，RAW 可经文件通道原样搬运。

---

## 1. 证据边界（必须先说清楚）

stub 方法是空的 Jasmin 声明，**任何运行期行为都无法从 stub 本身证明**。本文的结论只建立在两类可验证事实上：

1. **签名的形状** —— 参数里有没有格式/类型开关，决定了接口是否"按格式分派"；
2. **常量与列的完备性** —— 类型编号体系、列集合，决定了哪些概念在接口层被承认、哪些只被"记账"。

凡属行为推断的，均在下文标注为「待实测」，并在 §5 给出验证清单。

---

## 2. 缩略图与预览：三条通道，两条与格式无关

### 2.1 通道对照

| 通道 | 签名证据 | 与格式的关系 |
|---|---|---|
| `AvindexStore$Images$Thumbnails.getThumbnail(ContentResolver, Uri, long, int, BitmapFactory$Options)` → `Bitmap` | `.../provider/AvindexStore$Images$Thumbnails.j:15`；`kind` 唯一常量 `EXIF_KIND = 1`（同文件 `:6`） | **无格式参数**，缩略图挂在内容记录上 |
| `AvindexContentInfo.getThumbnail()` → `byte[]`、`hasThumbnail()` | `.../media/AvindexContentInfo.j:497` 及同区段；属性键 `TAG_THUMBNAIL="thumbnail"`(`:458`)、`TAG_THUMBNAIL_SIZE_X/Y`(`:462`,`:464`)、`TAG_THUMBNAIL_ROTATE`(`:460`) | 缩略图是 content info 的一个 TAG，与 `TAG_CONTENT_TYPE`(`:248`) 平级 |
| `Images$Media.getScreennail / getScreennailInputStream / outputScreennail`、`AvindexGraphics.getScreenNail(String path)` | `.../provider/AvindexStore$Images$Media.j:93,:96,:102`；`.../graphics/AvindexGraphics.j:4` | 取文件/索引中记录的 screennail（约 1616×1080 级），**ARW 是否可返回待实测** |
| `Images$Media.getJpegImage / getJpegImageInputStream / outputJpegImage` | `.../AvindexStore$Images$Media.j:84,:87,:99` | **唯一载体限定的通道**（JPEG） |

关键旁证：framework 的 `ImageInfo` 只对**全图**加了格式限制 —— `getFullImage()` 注释为 "Returns null for RAW images."（`framework/.../ImageInfo.java:318`，实现见 `:112-114` 走 `getJpegImageInputStream`），而 `getThumbnail()`（`:102-104`）与 `getPreviewImage()`（`:107-109`）**没有**这条限制。这个不对称本身就是设计意图的旁证。

### 2.2 RAW 是正式内容类型的证据

- `AvindexContentInfo.CONTENT_TYPE_STILL_RAW = 15`（`.j:82`），并列 `STILL_DATA_FILE_TYPE_RAW = 2`（`.j:192`）、`TAG_DCF_TBL_EXISTRAW = "DCF_TBLExistRaw"`（`.j:266`）；
- `ImageColumns` 中 `EXIST_JPEG`(`:36`)、`EXIST_MPO`(`:38`)、`EXIST_RAW`(`:40`) 是**同一条记录上的三个标志位** —— 一条记录描述一张照片的全部载荷，RAW-only 即 `exist_jpeg=0, exist_raw=1`；
- `Images$Media.RET_SUCCESS_RAW = 4`（`AvindexStore$Images$Media.j:40`），删除结果位里 RAW 是一等公民。

### 2.3 成立的前提（三条，缺一即失败）

1. 该内容在 avindex 中**已建索引且缩略图已生成**。相机自身拍摄的必定有；外部拷入且未触发 `waitAndUpdateDatabase()` 的大概率没有 → 返回 null。
2. 必须先 `AvindexStore.loadMedia(mediaId, CONTENT_TYPE_LOAD_STILL)`（`AvindexStore.j:75`）并 `waitLoadMediaComplete`（`:78`），否则查询结果为空。
3. 拿到的是**相机缩略图尺寸**（量级 160×120），不是可用大图；大预览需走 screennail 通道。

---

## 3. 目录可见性：接口封装，看不见具体目录

### 3.1 全量搜索结论

对 `stubs/src/main/jasmin` 全目录按关键词检索：

| 搜索词 | 命中 | 说明 |
|---|---|---|
| `DCIM` / `MSDCF` | **0** | avindex 与整个 stubs 均无 DCF 根目录名常量 |
| `/mnt` / `/sdcard` / `storage_path` | **0** | 无挂载路径常量 |
| `directory`（忽略大小写） | 2 处，均在 `hardware/CameraEx$StoreImageInfo.j:20,:22`（`DirectoryName` / `DirectoryNo`） | 属**拍摄存图**接口，不属 avindex 浏览 |
| `mount` | 全部在 `sysutil/didep/Caution.j` 的告警 ID 与 `CameraEx$LensInfo.LENS_TYPE_E_MOUNT` | 与文件系统无关 |

### 3.2 stub 实际暴露的抽象维度

```
mediaId            "external" / "internal" / "virtual"        ← 只到"哪块存储"，不到挂载点
  └ dcf_folder_number   "100"、"101" …                        ← 只有编号，无目录名
      └ dcf_file_number "0001" …                              ← 只有编号
          └ _data         "/…"                                ← 唯一带路径的列，运行时数据
```

决定性旁证：`Images$Folder`（`AvindexStore$Images$Folder.j:6-14`）与 `MediaColumns_Class$Folder`（`...$MediaColumns_Class$Folder.j:7-15`）的 `ALL_COLUMNS` 只含 `_id`、`dcf_folder_number`、`count_of_one_before` —— **连目录名都不提供**。若存在目录行为，此处应出现 name/path 列。

### 3.3 三条边界

1. **`_data` 是数据，不是约定。** 路径确实可得，但由 provider 运行时填入游标，stub 只能告知"有此列"。
2. **枚举与扫描策略在固件 provider 内部。** stub 只给三个"扳机"：`waitAndUpdateDatabase(resolver, mediaId)`、`ACTION_MEDIA_SCANNER_SCAN_EXTERNAL_VOLUME`（`AvindexStore.j:16`）、`getRecordDirectoryNum(mediaId)`（`AvindexStore$Images.j:23`，只回答"有多少个 record 目录"，不回答"哪些、叫什么"）。
3. **`Files`（V7+）不是自由文件浏览器。** 它把图片/视频/音频合成全文件视图，但 `Files$Folder` 仍只以 `dcf_folder_number` 组织，说明其建立在 DCF 编号体系之上。

---

## 4. RAW 载荷：有槽位，没开门

### 4.1 方法集穷举

`AvindexStore$Images$Media` 共 12 组方法，逐条列尽：

| 类别 | 方法（`AvindexStore$Images$Media.j` 行号） |
|---|---|
| 取图 | `getJpegImage`(`:84`) / `getJpegImageInputStream`(`:87`) / `outputJpegImage`(`:99`) |
| 取预览 | `getScreennail`(`:93`) / `getScreennailInputStream`(`:96`) / `outputScreennail`(`:102`) |
| 元数据 | `getImageInfo`(`:72`) / `getImageInfoFull`(`:78`) |
| 写操作 | `deleteImage`(`:50`) / `deleteMultiImage`(`:53`) / `deleteGps`(`:47`) / `updateGps`(`:118`) / `rotateImage`(`:105`) / `updateMultiAttribute`(`:122`) / `setContentFocusPoint`(`:108,:112`) / `getContentFocusPoint`(`:56,:60`) |
| 工具 | `getContentUri`(`:63`) / `getMediaId`(`:90`) / `getCursorIndex`(`:66,:69`) |

**不存在** `getRawImage`、`getArwImage`、`outputRawImage`、`getRawImageInputStream` —— 对 `provider` 包按 `.method.*raw` 检索 0 命中。`Files$Media` 更少：仅 `getContentUri` / `getUniqId` / `getCursorIndex` / `getContentFocusPoint` / `getMediaId`（`AvindexStore$Files$Media.j:8-24`），无任何取图方法。

### 4.2 类型位：承认 RAW，但不给读取器

```java
STILL_DATA_FILE_TYPE_JPEG    = 0
STILL_DATA_FILE_TYPE_MPO     = 1
STILL_DATA_FILE_TYPE_RAW     = 2
STILL_DATA_FILE_TYPE_NUM     = 3      // 载荷槽位总数
```

（`.../media/AvindexContentInfo.j:186-192`）

即：接口结构承认一条内容最多挂 3 个载荷槽位，**只为 index 0（JPEG）提供了 getter**。RAW 在索引里**可见、可判、可筛选**，但**不可经 provider 取出字节**。

### 4.3 易误认的"RAW API"

`CameraSequence$RawData`、`BaseDevelopFilter.addSource(RawData)`、`DefaultDevelopFilter.isRawFileStoreEnabled()`、`CameraSequence.storeImage(RawData, …)` 均属**拍摄链路**：`RawData` 是快门时刻的内存原始数据，`storeImage` 是将其写盘。**没有任何方法能把磁盘上的 `.ARW` 加载回 `RawData`** —— 相机内"ARW → JPEG 显影"在 stub 层面是断的。

### 4.4 唯一可行路径：走文件路径

```java
// 1) 索引中筛出带 RAW 的内容
Cursor c = resolver.query(Images.Media.getContentUri("external"),
        new String[]{ Images.Media._ID, Images.Media.DATA, Images.Media.EXIST_JPEG },
        "exist_raw=1", null, null);

// 2) _data 即文件路径 → 按普通文件读取，绕开 provider 载荷 API
String path = c.getString(1);
try (FileInputStream in = new FileInputStream(path)) { /* 拷字节 */ }
```

OpenMemories framework 自身即以此法取路径：`ImageInfo.getData()` 读 `AvindexStore.Images.Media.DATA`（`ImageInfo.java:43-45`）。

> ⚠️ **必须实测的风险点**：RAW+JPEG 拍摄时是**两条文件、一条内容记录**。`_data` 与 `TAG_DCF_TBL_FILE_NAME`（`AvindexContentInfo.j:268`）返回的是"代表文件"，指向 `.JPG` 还是 `.ARW` 无法从签名判定。若指向 JPEG，需用同名基名派生 `<basename>.ARW`。此项直接决定取 RAW 逻辑是否需要路径派生。

### 4.5 `_data` 的语义边界：一条记录只有一条路径

#### 4.5.1 结构上不可能"给出 raw 路径"

`_data` 是 content 记录上的**单个字符串列**，不存在按载荷分开的路径列：

| 证据 | 含义 |
|---|---|
| `DATA = "_data"`（`AvindexStore$Images$ImageColumns.j:28`） | 单列单串，**无 `data_raw` / `data_jpeg` 之类的分载荷列** |
| `EXIST_JPEG` / `EXIST_MPO` / `EXIST_RAW`（`:36,:38,:40`） | 布尔标志，不是路径 |
| `TAG_DCF_TBL_FILE_NAME`（`AvindexContentInfo.j:268`）、`TAG_DCF_TBL_DIR_NAME` | 单数形式，一条记录一个文件名/目录名 |
| `STILL_DATA_FILE_TYPE_NUM = 3`（`:190`） | 内部有 3 个载荷槽位，但**该槽位体系未映射到任何公开列** |

即：相机内部知道一张照片可能挂 JPEG/MPO/RAW 三份数据，对外只暴露"一个代表路径"。

#### 4.5.2 三种载荷组合下的推论

| 情形 | `_data` 指向 | 置信度 |
|---|---|---|
| JPEG-only（`exist_jpeg=1, exist_raw=0`） | 该 `.JPG` | 高（唯一文件） |
| RAW-only（`exist_raw=1, exist_jpeg=0`） | 该 `.ARW` | 高（唯一文件，逻辑必然；仍待 V7 确认） |
| RAW+JPEG（两者皆 1） | "代表文件"，`.JPG` 或 `.ARW` 不可判定 | 低（待 V4） |

#### 4.5.3 记录粒度尚未排除的另一种可能

RAW+JPEG 到底是**一条记录**（三标志共存）还是**两条记录**（各带一个标志），两种都自洽：

- **一条记录** → `_data` 只给代表文件，RAW 可能需基名派生；
- **两条记录** → 天然有两条 `_data`，RAW 那条直接给 `.ARW`，问题自解。

倾向"一条记录"的依据：`TAG_DCF_TBL_EXISTRAW` 与单数 `TAG_DCF_TBL_FILE_NAME` 的配套设计，以及相机网格中 RAW+JPEG 只占一格。但**这是推断，须由 V8 判定**。

#### 4.5.4 明确"不是路径"的三样东西

| 对象 | 真实语义 |
|---|---|
| `Files$Media.getUniqId(resolver, uri, id, …)`（`AvindexStore$Files$Media.j:23`） | DCF 目录号 + 文件号构成的**稳定标识字符串**，不可 `new File()` |
| `Files` 全文件视图 | 只是把图片/视频/音频合并成一张表，**仍无 RAW 载荷访问器，也无独立 raw content URI** |
| `dcf_folder_number` / `dcf_file_number` | 编号，非路径；须自行拼装 DCF 命名规则 |

#### 4.5.5 取 RAW 字节的三条路

```
索引查询 ──> _data 列（Linux 文件路径）──> ① FileInputStream / File 直接读
                                          ↑ 不受格式限定，ARW 原样可得
provider ──> getJpegImage / getScreennail   ← 仅 JPEG，被限定的一条
文件字节 ──> ② resolver.openInputStream(contentUri)      ← 是否实现 openFile 未知
文件字节 ──> ③ AvindexFactory.createAvindexContentInfo(byte[])  ← 完全绕开索引解析元数据
```

1. **`new FileInputStream(_data)`** —— 最直接，framework 自身即如此取路径（`ImageInfo.java:43-45`）。
2. **`resolver.openInputStream(contentUri)`** —— 未知项：avindex provider 是否实现 `openFile()`，stub 无法判定，须实测（V9）。
3. **`AvindexFactory.createAvindexContentInfo(byte[])`**（`media/AvindexFactory.j`）—— 直接对文件字节解析元数据，**不依赖索引是否建立**，对外部拷入的 ARW 尤其有用。

---

## 5. 待实测清单（真机验证）

| # | 验证项 | 判据 |
|---|---|---|
| V1 | `exist_raw=1 AND exist_jpeg=0` 的行，`Thumbnails.getThumbnail()` 是否非空 | 非空 → §2.1「缩略图与格式无关」成立 |
| V2 | 同一行 `AvindexContentInfo.hasThumbnail()` / `getThumbnail()` | 与 V1 交叉验证；两者不一致说明两条通道来源不同 |
| V3 | 同一行 `getScreennail()` | 失败而 V1 成功 → 缩略图由相机渲染、screennail 依赖 JPEG 载荷（两种实现路径） |
| V4 | RAW+JPEG 内容的 `_data` 实际指向哪个扩展名 | 决定是否需要基名派生 `.ARW` |
| V5 | 外部拷入且未 `waitAndUpdateDatabase()` 的 ARW 是否入索引 | 验证 §2.3 前提 1 |
| V6 | `TAG_CONTENT_TYPE` 在 RAW-only 与 RAW+JPEG 两种拍摄模式下分别取值 | 预期 15 / 5，验证内容类型判定 |
| V7 | RAW-only 内容的 `_data` 扩展名是否 `.ARW`，且该路径能否 `open()` 成功 | §4.5.2 的"逻辑必然"最终确认；同时验证读权限 |
| V8 | RAW+JPEG 在 `Images.Media` 中是 1 行还是 2 行 | 1 行 → 需派生；2 行 → 问题自解（§4.5.3） |
| V9 | `resolver.openInputStream(contentUri)` 能否取到数据 | 决定是否有第二条非文件系统通道（§4.5.5 路径②） |
| V10 | 应用进程对 `_data` 路径的用户/组读权限 | 文件通道方案的部署前提；`ls -l` 或实际 `open()` 判定 |

### 5.1 推荐的一次性拍摄验证矩阵

拍同场景三组，每组用一条 query 打出五个值即可覆盖 V4/V6/V7/V8：

```java
String[] cols = { _ID, DATA, EXIST_JPEG, EXIST_MPO, EXIST_RAW, IMAGE_CONTENT_TYPE };
// 再加 AvindexContentInfo.TAG_DCF_TBL_FILE_NAME / TAG_CONTENT_TYPE 交叉核对
```

| 组 | 预期 `exist_jpeg` / `exist_raw` | 关注点 |
|---|---|---|
| JPEG-only | 1 / 0 | 基线，`_data` 应为 `.JPG` |
| RAW-only | 0 / 1 | `_data` 是否 `.ARW`（V7）、行数是否 1（V8） |
| RAW+JPEG | 1 / 1 | 行数（V8）、`_data` 扩展名（V4） |

行数一列尤其关键 —— 它同时回答了"要不要做基名派生"和"`_data` 是否可能天然给出两个路径"这两个问题。

## 6. 对 pmca 的影响

1. **ARW 只能原样搬运，或自行解析内嵌预览。** 机内不存在从 ARW 文件到可显示图的转换 API（§4.3），不能指望"让相机帮我出 JPEG"。
2. **取 RAW 必须依赖 `_data` 路径**，而 `_data` 是**一条记录一条路径**（§4.5.1），因此对记录粒度（V8）与扩展名指向（V4）的依赖度都很高，建议实现前先跑 V4/V7/V8。
3. **索引可用性不等于文件可用性。** 卡片被拔、媒体未 load 时索引查询会静默为空，需要显式 `loadMedia` + `waitLoadMediaComplete` 并处理超时。
4. **缩略图可直接作为 Library 网格的低成本来源**（V1 成立时），无需自建 ARW 预览提取管线；若 V1 不成立，则退回"读 ARW 内嵌 JPEG preview"方案（参见 `rules/STRUCT/detail/FOTLAB-STUDIO-000001.md` §Constraints）。

---

## 附录：证据索引

| 结论 | 证据位置 |
|---|---|
| 缩略图无格式参数 | `stubs/.../provider/AvindexStore$Images$Thumbnails.j:6,15` |
| 缩略图为 content info 属性 | `stubs/.../media/AvindexContentInfo.j:458,460,462,464,497` |
| 全图限定 JPEG | `framework/.../ImageInfo.java:112-114,318` |
| RAW 为内容类型 | `stubs/.../media/AvindexContentInfo.j:82,190,192,266` |
| 三标志位列 | `stubs/.../provider/AvindexStore$Images$ImageColumns.j:36,38,40` |
| 载荷访问器穷举 | `stubs/.../provider/AvindexStore$Images$Media.j:47-122` |
| 无 RAW 取图方法 | `provider` 包 `.method.*raw` 检索 0 命中 |
| 目录名常量缺失 | 全 stubs `DCIM`/`MSDCF`/`/mnt` 检索 0 命中 |
| Folder 视图无 name/path 列 | `stubs/.../provider/AvindexStore$Images$Folder.j:6-14` |
| `_data` 为单列、无分载荷路径列 | `stubs/.../provider/AvindexStore$Images$ImageColumns.j:28,36,38,40` |
| 单数文件名/目录名 TAG | `stubs/.../media/AvindexContentInfo.j:268`（`TAG_DCF_TBL_FILE_NAME`） |
| `getUniqId` 非路径 | `stubs/.../provider/AvindexStore$Files$Media.j:23` |
| 无独立 raw content URI | `Images$Media` / `Files$Media` 方法集穷举（§4.1） |

---

## Change History

- 2026-12-08: 首次创建。回答三个边界问题 —— ①avindex 缩略图是否受载体格式限制（结论：按 content id，格式无关，受索引状态约束）；②stub 能否反映 avindex 扫哪些目录（结论：不能，纯接口封装，全量搜索 0 命中路径常量）；③是否存在 `getRawImage`/`getArwImage`（结论：不存在，`Images$Media` 12 组方法穷举 + `provider` 包 raw 检索 0 命中；RAW 仅有 `STILL_DATA_FILE_TYPE_RAW=2` 等类型位与 `exist_raw` 列，载荷只能经 `_data` 路径按文件读取）。附待实测清单 V1–V6。
- 2026-12-08: 补入 `_data` 语义调研（新增 §4.5）—— ①`_data` 为单列、无分载荷路径列，故"给不给 raw"取决于记录本身有无 JPEG 载荷（三种组合的推论表）；②RAW+JPEG 的记录粒度（1 行 vs 2 行）未排除，两种走向的处理方式不同；③澄清 `getUniqId`/`Files` 视图/`dcf_*_number` 均非路径；④列出取 RAW 字节的三条路（`FileInputStream(_data)`、`openInputStream(uri)`、`AvindexFactory.createAvindexContentInfo(byte[])`）。待实测清单扩至 V1–V10，并新增 §5.1 一次性拍摄验证矩阵。