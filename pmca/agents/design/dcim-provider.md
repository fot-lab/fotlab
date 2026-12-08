# DCIM 文件访问抽象层设计

---

## 1. 目标

为 PTP/IP Server 提供统一的文件访问接口，屏蔽底层实现差异 (java.io.File vs MediaStore vs ...)。

```
PTP/IP Server
      │
      ▼
DcimProvider 接口
      │
      ├── FileSystemDcimProvider     ← java.io.File 实现 (PMCA root shell)
      └── MediaStoreDcimProvider      ← Android MediaStore 实现 (普通 app)
```

---

## 2. DcimEntry 数据类

```kotlin
sealed interface DcimEntry {
    val path: String          // 完整文件系统路径
    val name: String          // 文件名 (不含路径)
    val parentPath: String    // 父目录路径
    
    data class File(
        override val path: String,
        override val name: String,
        override val parentPath: String,
        val size: Long,              // 字节数
        val lastModified: Long,       // ms since epoch
        val mimeType: String,        // "image/jpeg", "image/arw", ...
        val imageWidth: Int?,        // 图片尺寸 (可从 EXIF 读)
        val imageHeight: Int?,
    ) : DcimEntry
    
    data class Directory(
        override val path: String,
        override val name: String,
        override val parentPath: String,
    ) : DcimEntry
}
```

---

## 3. DcimProvider 接口

```kotlin
interface DcimProvider {
    
    /** DCIM 根目录路径 (启动时调用一次) */
    suspend fun getRootPath(): String
    
    /** 列出目录内容 */
    suspend fun listDirectory(path: String): List<DcimEntry>
    
    /** 获取单个 entry 详情 */
    suspend fun getEntry(path: String): DcimEntry?
    
    /** 判断路径是否存在 */
    suspend fun exists(path: String): Boolean
    
    /** 读取文件内容 (流式, 用于 PTP GetObject) */
    suspend fun openInputStream(path: String): InputStream
    
    /** 只读? — 是的, PTP server 是只读桥接 */
    val isReadOnly: Boolean get() = true
}
```

---

## 4. FileSystemDcimProvider 实现

使用 `java.io.File` — PMCA 设备上最直接的方式:

```kotlin
class FileSystemDcimProvider(
    private val rootPath: String = "/mnt/sdcard/DCIM",
) : DcimProvider {
    
    override suspend fun getRootPath(): String = rootPath
    
    override suspend fun listDirectory(path: String): List<DcimEntry> {
        val dir = File(path)
        if (!dir.isDirectory) return emptyList()
        
        return dir.listFiles()?.mapNotNull { file ->
            if (file.isDirectory) {
                DcimEntry.Directory(
                    path = file.absolutePath,
                    name = file.name,
                    parentPath = path,
                )
            } else {
                val mimeType = guessMimeType(file.name)
                DcimEntry.File(
                    path = file.absolutePath,
                    name = file.name,
                    parentPath = path,
                    size = file.length(),
                    lastModified = file.lastModified(),
                    mimeType = mimeType,
                    imageWidth = null, // 可选: 从 EXIF 读
                    imageHeight = null,
                )
            }
        }?.sortedWith(compareBy<DcimEntry> { it is DcimEntry.File }.thenBy { it.name })
            ?: emptyList()
    }
    
    override suspend fun openInputStream(path: String): InputStream {
        return File(path).inputStream()
    }
    
    // ...
}
```

---

## 5. MIME Type 推断

从文件扩展名推断 PTP ObjectFormat。实现：`pmca/src/main/java/io/github/fotlab/pmca/dcim/FileTypeMapper.java`

```java
public final class FileTypeMapper {

    /**
     * 扩展名 → PTP ObjectFormatCode 的直接映射。
     *
     * PIMA 15740 Appendix D 没有定义任何 RAW 格式的标准 code —
     * 各相机厂商自行在 vendor range (0xB000–0xBFFF, bit 15 = 1) 分配。
     *
     * 我们只填有**已知实测值**的 RAW 格式（Sony ARW = 0xB100）。
     * 不确定的 RAW → 回退到 0x3000 Undefined。
     *
     * 标准格式全部来自 PIMA 15740 Appendix D, 标准格式范围 0x3000–0x3FFF
     * (bit 11 = 0x0800 表示 image format)。
     */
    private static final HashMap<String, Integer> FORMAT_MAP = new HashMap<String, Integer>();
    /** 扩展名 → MIME type（小写键） */
    private static final HashMap<String, String> MIME_MAP = new HashMap<String, String>();

    static {
        // ——— 标准格式 (PIMA 15740 Appendix D, 0x3000–0x3FFF) ———
        add("jpg",  PtpStd.FORMAT_JPEG,      "image/jpeg");
        add("jpeg", PtpStd.FORMAT_JPEG,      "image/jpeg");
        add("tif",  PtpStd.FORMAT_TIFF,      "image/tiff");     // 0x380D
        add("tiff", PtpStd.FORMAT_TIFF,      "image/tiff");
        add("bmp",  PtpStd.FORMAT_BMP,       "image/bmp");      // 0x3804
        add("gif",  PtpStd.FORMAT_GIF,       "image/gif");      // 0x3807
        add("png",  PtpStd.FORMAT_PNG,       "image/png");      // 0x380B
        add("heic", PtpStd.FORMAT_HEIF,      "image/heic");     // 0x3812
        add("heif", PtpStd.FORMAT_HEIF,      "image/heif");
        add("jp2",  PtpStd.FORMAT_JPEG2000,       "image/jpeg2000");  // 0x380F
        add("jpx",  PtpStd.FORMAT_JPEG2000_PART2, "image/jpeg2000");  // 0x3810

        // 视频 — 0x300D QuickTime / ISO-BMFF 族，MP4 就是该容器
        add("mp4",  PtpStd.FORMAT_QUICKTIME, "video/mp4");
        add("mov",  PtpStd.FORMAT_QUICKTIME, "video/quicktime");

        // DNG — PTP 扩展已为它注册独立 code 0x3811，不要退回 TIFF
        add("dng",  PtpStd.FORMAT_DNG,       "image/tiff");

        // ——— 厂商 RAW (0xB000–0xBFFF, bit 15 = 0x8000) ———
        add("arw",  PtpStd.FORMAT_SONY_ARW,  "image/x-sony-arw");  // 0xB100，实测
        add("sr2",  PtpStd.FORMAT_SONY_ARW,  "image/x-sony-sr2");  // 同 ARW 容器族

        // 其余 RAW：没有可信的 ObjectFormatCode，只登记 MIME，格式码回退 0x3000
        MIME_MAP.put("cr2",  "image/x-canon-cr2");
        MIME_MAP.put("cr3",  "image/x-canon-cr3");
        MIME_MAP.put("nef",  "image/x-nikon-nef");
        MIME_MAP.put("nrw",  "image/x-nikon-nrw");
        MIME_MAP.put("raf",  "image/x-fuji-raf");
        MIME_MAP.put("rw2",  "image/x-panasonic-rw2");
        MIME_MAP.put("orf",  "image/x-olympus-orf");
    }

    /** 没有登记格式码的文件（含上面那些 RAW）一律回退 0x3000 Undefined。 */
    public static int objectFormatOf(String filename) {
        Integer code = FORMAT_MAP.get(lowerExt(filename));
        return (code == null) ? PtpStd.FORMAT_UNDEFINED : code.intValue();
    }

    /** MIME 只给日志/调试用；ObjectInfo 里没有 MIME 字段。 */
    public static String mimeTypeOf(String filename) {
        String mime = MIME_MAP.get(lowerExt(filename));
        return (mime == null) ? "application/octet-stream" : mime;
    }
}
```

**PTP ObjectFormatCode 标准值 (PIMA 15740 Appendix D, 节选)**:

| Code | 格式 | 类别 |
|------|------|------|
| 0x3000 | Undefined | Generic |
| 0x3001 | Association (目录) | Generic |
| 0x300A | AVI | 视频 |
| 0x300B | MPEG | 视频 |
| 0x300D | QuickTime | 视频 |
| 0x3801 | JPEG | 标准图像 |
| 0x3802 | TIFF/EP | 标准图像 |
| 0x3804 | BMP | 标准图像 |
| 0x3807 | GIF | 标准图像 |
| 0x380B | PNG | 标准图像 |
| 0x380D | TIFF | 标准图像 |
| 0x380F | JPEG 2000 | 标准图像 |
| 0x3810 | JPEG 2000 Part 2 (JPX) | 标准图像 |
| 0x3811 | DNG | 标准图像 |
| 0x3812 | HEIF / HEIC | 标准图像 |
| **0xB100** | **Sony ARW** | **Vendor (Sony)** |

**这张表最容易写错的四行**：TIFF 是 `0x380D` 不是 `0x3804`（`0x3804` 是 BMP）；BMP 是 `0x3804` 不是 `0x3806`；HEIF 是 `0x3812` 不是 `0x380D`；`0x300A` 是 AVI，不是"多画面对象"。整体右移一位的写法会导致客户端按格式过滤时把 TIFF 当 BMP、把 HEIF 当 TIFF。

**RAW 格式码结论**：PIMA 15740 标准里**没有任何 RAW 格式的 ObjectFormatCode 定义**。所有 RAW 格式码都在 vendor range (0xB000–0xBFFF) 由各厂商自行分配。主 app 实测 Sony ARW = `0xB100`，我们直接用它。其他 RAW (NEF/CR2/RAF 等) 保持 `0x3000 Undefined` — 作为标准 PTP server 我们不能臆造 vendor codes，client 可以通过文件名后缀识别 RAW 格式。DNG 是例外：PTP 扩展已为它注册了标准码 `0x3811`，所以 `dng` 映射到 `FORMAT_DNG` 而不是退回 TIFF。

---

## 6. PtpObjectCatalog 如何使用 DcimProvider

```kotlin
class PtpObjectCatalog(
    private val provider: DcimProvider,
) {
    private val handleMap = mutableMapOf<Int, DcimEntry>()
    private val handleOfPath = mutableMapOf<String, Int>()
    private val childrenOf = mutableMapOf<String, MutableList<Int>>() // parentPath → handles
    private var nextHandle = 1
    
    suspend fun build() {
        handleMap.clear()
        handleOfPath.clear()
        childrenOf.clear()
        nextHandle = 1
        
        // Root directory
        val root = provider.getRootPath()
        handleMap[0] = DcimEntry.Directory(path = root, name = "DCIM", parentPath = "")
        childrenOf[root] = mutableListOf()
        handleOfPath[root] = 0
        
        // 递归扫描
        scanRecursive(root)
    }
    
    private suspend fun scanRecursive(path: String) {
        val entries = provider.listDirectory(path)
        for (entry in entries) {
            val handle = nextHandle++
            handleMap[handle] = entry
            handleOfPath[entry.path] = handle
            childrenOf.getOrPut(entry.parentPath) { mutableListOf() }.add(handle)
            
            if (entry is DcimEntry.Directory) {
                childrenOf[entry.path] = mutableListOf()
                scanRecursive(entry.path)
            }
        }
    }
    
    // 查询方法
    fun get(handle: Int): DcimEntry? = handleMap[handle]
    fun childrenOf(parentHandle: Int): List<Int> {
        val parent = handleMap[parentHandle] ?: return emptyList()
        return childrenOf[parent.path]?.toList() ?: emptyList()
    }
    fun childCountOf(parentHandle: Int): Int = childrenOf(parentHandle).size
    
    // GetObjectHandles 参数处理
    // PARENT_ROOT = 0xFFFFFFFF → 返回所有文件 (非目录)
    // PARENT_ALL  = 0x00000000 → 返回所有对象 (文件+目录)
    // 其他值 → 指定目录的子项
    fun getHandles(parentHandle: Int): List<Int> {
        return when (parentHandle) {
            PtpStd.PARENT_ROOT -> handleMap.entries
                .filter { it.value is DcimEntry.File }
                .map { it.key }
            PtpStd.PARENT_ALL -> handleMap.keys.sorted()
            else -> childrenOf(parentHandle)
        }
    }
}
```

---

## 7. ObjectInfo dataset 构造

`DcimEntry` → PTP ObjectInfo dataset (二进制):

```kotlin
fun DcimEntry.toObjectInfoDataset(handle: Int, storageId: Long): ByteArray {
    val out = ByteArrayOutputStream()
    val writer = LittleEndianDataOutputStream(out)
    
    when (this) {
        is DcimEntry.Directory -> {
            writer.writeInt(storageId.toInt())
            writer.writeInt(0x3001)          // Association
            writer.writeInt(0x0000)          // No protection
            writer.writeLong(0)               // 目录 size = 0
            writer.writeInt(0)               // no thumb
            writer.writeInt(0); writer.writeInt(0); writer.writeInt(0)
            writer.writeInt(0); writer.writeInt(0); writer.writeInt(0)
            writer.writeInt(parentHandle)
            writer.writeInt(0x3001)          // Association type
            writer.writeUtf16le(name)
            writer.writeUtf16le(dateString()) // capture date
            writer.writeUtf16le(dateString(lastModified)) // modification date
            writer.writeUtf16le("")           // keywords
        }
        is DcimEntry.File -> {
            writer.writeInt(storageId.toInt())
            writer.writeInt(FileTypeMapper.ptpObjectFormatOf(mimeType))
            writer.writeInt(0x0000)
            writer.writeLong(size)
            writer.writeInt(0)  // 不支持 thumb
            writer.writeInt(0); writer.writeInt(0); writer.writeInt(0)
            writer.writeInt(imageWidth ?: 0)
            writer.writeInt(imageHeight ?: 0)
            writer.writeInt(8)
            writer.writeInt(parentHandle)
            writer.writeInt(0x3000) // Undefined object type
            writer.writeUtf16le(name)
            writer.writeUtf16le(dateString())
            writer.writeUtf16le(dateString(lastModified))
            writer.writeUtf16le("")
        }
    }
    
    return out.toByteArray()
}

private fun LittleEndianDataOutputStream.writeUtf16le(s: String) {
    val bytes = (s + '\u0000').toByteArray(Charsets.UTF_16LE)
    write(bytes)
}
```

---

## 8. DCIM 路径

**不写死路径。** 运行期由 `dcim/StoragePaths` 解析，`FileSystemDcimProvider()` 默认构造器直接取解析结果，其余代码零路径字面量。

| 解析顺序 | 候选 | 证据 |
|---|---|---|
| 1 | `Environment.getExternalStorageDirectory()` + `/DCIM` | 📄 已读源码 — PMCADemo `Logger.java:3,9` 用它拼可写路径，`:14-15` `mkdirs()` + `FileWriter` 实际落盘 |
| 2 | `/mnt/sdcard/DCIM` | ❔ 未验证 — 原硬编码值，仅作最后兜底，不作结论 |

- ❔ **未验证**：ILCE-7 固件上 `Environment` 返回 `/mnt/sdcard` 还是 `/sdcard`，以及该卷是否就是相机写照片的那一卷。启动日志会打印 `[DCIM] root=… (source: …)`，一次真机运行即可定论。
- 早期文档写的 "`/mnt/sdcard/DCIM` 是标准位置" 属推断，已降级为兜底项。
- PMCA 设备通常只有一张 SD 卡、无内部存储，所以 PTP 侧仍只暴露一个 Storage，对应整个 DCIM 目录树——与路径如何解析无关。

---

## 9. 存储容量信息

PTP GetStorageInfo 需要:
- `maxCapacity` — 总容量
- `freeSpace` — 剩余空间

```kotlin
fun getStorageInfo(): PtpStorageInfo {
    val stat = StatFs(rootPath)
    return PtpStorageInfo(
        storageId = 0x00010001L,
        storageType = 0x0002,    // Removable
        filesystemType = 0x0001, // Hierarchical
        accessCapability = 0x0001, // ReadOnly
        maxCapacity = stat.blockCountLong * stat.blockSizeLong,
        freeSpace = stat.availableBlocksLong * stat.blockSizeLong,
        freeSpaceInObjects = 0xFFFFFFFFL,
        storageDescription = "SD Card DCIM",
        volumeLabel = "FotLabDCIM",
    )
}
```

---

## 10. 文件组织

```
dcim/
├── DcimProvider.kt          ← 接口定义
├── DcimEntry.kt             ← File / Directory data class
├── FileSystemDcimProvider.kt ← java.io.File 实现
├── FileTypeMapper.kt        ← 扩展名 → MIME → PTP ObjectFormat
└── PtpObjectCatalog.kt      ← Handle 分配 + 查询
```

---

## 变更记录

| 日期 | 变更 |
|------|------|
| 2026-12-07 | 初版，覆盖 DcimProvider 接口、FileSystem 实现、PTP ObjectFormat 映射、Catalog 设计 |
| 2026-12-08 | §8 改写：DCIM 根改为运行期由 `dcim/StoragePaths` 解析（📄 `Environment.getExternalStorageDirectory()` + `❔ 未验证` 兜底），不再声称 `/mnt/sdcard/DCIM` 是标准位置 |
| 2026-12-08 | §5 按 `dcim/FileTypeMapper.java` 重写：删除过时的 Kotlin `object FileTypeMapper` 草案，改贴实现里的 `FORMAT_MAP` / `MIME_MAP`；更正四处错码 —— TIFF `0x380D`（原写 0x3804）、BMP `0x3804`（原写 0x3806）、HEIF `0x3812`（原写 0x380D）、DNG `0x3811`（原写 0x3804）；`mp4` 由 0x300A 改为 `FORMAT_QUICKTIME`（0x300A 是 AVI）；其余未验证 RAW 只登记 MIME，格式码回退 `0x3000` |
