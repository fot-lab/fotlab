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

从文件扩展名推断 PTP ObjectFormat:

```kotlin
object FileTypeMapper {

    /**
     * 扩展名 → PTP ObjectFormatCode 的直接映射。
     *
     * PIMA 15740 Appendix D 没有定义任何 RAW 格式的标准 code —
     * 各相机厂商自行在 vendor range (0xB000–0xBFFF, bit 15 = 1) 分配。
     *
     * 我们只填有**已知实测值**的 RAW 格式 (来自主 app CameraModels.kt、
     * SonyContentListDecoder 注释、以及外部 camera module 长期验证)。
     * 不确定的 RAW → 回退到 0x3000 Undefined。
     *
     * 标准格式全部来自 PIMA 15740 Appendix D, 标准格式范围 0x3000–0x3FFF
     * (bit 11 = 0x0800 表示 image format)。
     */
    private val extensionToFormat: Map<String, Int> = mapOf(
        // —— 标准 PTP ObjectFormat (PIMA 15740 Appendix D) ——
        "jpg"  to 0x3801, // JPEG
        "jpeg" to 0x3801, // JPEG
        "png"  to 0x380B, // PNG   (注意: PIMA 里 PNG = 0x380B, 不是 0x3802 — 已修正)
        "tif"  to 0x3804, // TIFF
        "tiff" to 0x3804, // TIFF
        "bmp"  to 0x3806, // BMP
        "gif"  to 0x3807, // GIF
        "heic" to 0x380D, // HEIF (JPEG 2000 family)
        "heif" to 0x380D, // HEIF
        "jp2"  to 0x380F, // JPEG 2000
        "jpx"  to 0x3810, // JPEG 2000 Part 2

        // 视频 — 用 ObjectType (Directory 里的 video 组) + 标准 Format Code
        // 0x300A = Undefined Multi-Picture Object, 各家通用
        "mp4"  to 0x300A,
        "mov"  to 0x300D, // QuickTime 是标准 ObjectFormat

        // —— 厂商 RAW 格式 (vendor range 0xB000–0xBFFF, bit 15 = 0x8000) ——
        // Sony — 来自主 app CameraModels.kt.CameraFormats.ARW 实测值
        "arw"  to 0xB100, // Sony ARW (vendor still-image format) — 主 app 实测
        "sr2"  to 0xB100, // Sony SR2 — 同 ARW container 族

        // 其他厂商 RAW — 以下值来自行业实测经验, 有不确定的保留 Undefined
        // Nikon NEF: 一些来源提到 0xB10B, 但 SonyContentListDecoder 注释里
        // 0xB10B 也是某种 RAW; 暂时用 0x3000 Undefined 最安全
        // Canon CR2/CR3: 无可靠来源
        // Fuji RAF: 无可靠来源
        // Panasonic RW2: 无可靠来源
        // Olympus ORF: 无可靠来源
        "nef"  to 0x3000, // Undefined — RAW 但不知道格式码
        "nrw"  to 0x3000,
        "cr2"  to 0x3000,
        "cr3"  to 0x3000,
        "raf"  to 0x3000,
        "rw2"  to 0x3000,
        "orf"  to 0x3000,
        // DNG — 没有标准 code, 容器是 TIFF/EP, 某些设备给 0x3804 TIFF
        "dng"  to 0x3804, // TIFF — DNG 底层是 TIFF/EP, 这是合理的猜测
    )

    fun formatCodeOf(filename: String): Int {
        val ext = filename.substringAfterLast('.', "").lowercase()
        return extensionToFormat[ext] ?: 0x3000 // Undefined for everything else
    }

    /** MIME type 仅给 ObjectInfo.dataset 里没有的地方用 (调试/日志) */
    fun mimeTypeOf(filename: String): String {
        val ext = filename.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "tif", "tiff" -> "image/tiff"
            "bmp" -> "image/bmp"
            "gif" -> "image/gif"
            "heic" -> "image/heic"
            "heif" -> "image/heif"
            "mp4" -> "video/mp4"
            "mov" -> "video/quicktime"
            else -> "application/octet-stream"
        }
    }
}
```

**PTP ObjectFormatCode 标准值 (PIMA 15740 Appendix D, 节选)**:

| Code | 格式 | 类别 |
|------|------|------|
| 0x3000 | Undefined | Generic |
| 0x3001 | Association (目录) | Generic |
| 0x300A | Undefined Multi-Picture Object | Generic (视频通用) |
| 0x300B | MPEG | 视频 |
| 0x300D | QuickTime | 视频 |
| 0x3801 | JPEG | 标准图像 |
| 0x3802 | TIFF/EP (DNG 底层) | 标准图像 |
| 0x3804 | TIFF | 标准图像 |
| 0x3806 | BMP | 标准图像 |
| 0x3807 | GIF | 标准图像 |
| 0x380B | PNG | 标准图像 (注意不是 0x3802) |
| 0x380D | HEIF / HEIC | 标准图像 |
| 0x380F | JPEG 2000 | 标准图像 |
| 0x3810 | JPEG 2000 Part 2 (JPX) | 标准图像 |
| **0xB100** | **Sony ARW** | **Vendor (Sony)** |

**RAW 格式码结论**: PIMA 15740 标准里**没有任何 RAW 格式的 ObjectFormatCode 定义**。所有 RAW 格式码都在 vendor range (0xB000–0xBFFF) 由各厂商自行分配。主 app 实测 Sony ARW = `0xB100`，我们直接用它。其他 RAW (NEF/CR2/RAF 等) 保持 `0x3000 Undefined` — 作为标准 PTP server 我们不能臆造 vendor codes，client 可以通过文件名后缀识别 RAW 格式。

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
