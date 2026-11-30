# Sony ILCE-7R DLNA ContentDirectory 原始文件选择器 — 真机 DIDL-Lite 结构与 `DlnaResourceSelector.originalResource()` 优先级错配

- ID: CAMERA-NEXAPI-000001
- Status: Open
- Priority: P1
- Created: 2026-11-30
- Owner: —
- Related: [CAMERA-DISCOV-000001](CAMERA-DISCOV-000001.md) (发现链路), [CAMERA-OPCODE-000001](CAMERA-OPCODE-000001.md) (opcode affinity), `FOTLAB-SURVEY-000005` (Sony HTTP JSON-RPC avContent 调研), `CAMERA-NEXAPI-000002` (ILCE-7 / ILCE-7R body-level capability 调研)

## Background & Goal

ILCE-7R 在 "Share" 模式下暴露纯 DLNA MediaServer（ContentDirectory SOAP on port 64321）。我们于 2026-11-29 引入了 `DLNA_IP_SONY_NEX` 传输路径（commit `e6dcf5b`），随后在 11-30 又大改了 `DlnaResourceSelector`，加入 RAW 容器优先 + PN_ORIGINAL + JPEG_LRG + fallback 的 4 级资源选择链。

缩略图跑通了，但下载始终拿到缩略图尺寸的文件而非原始文件。本文通过真机 curl 逐级 Browse，拿到完整的 DIDL-Lite item 结构，定位根因并给出修复方向。

## Evidence — 真机 4 级 Browse 路径

所有 curl 命令发往 `http://10.0.0.1:64321/upnp/control/ContentDirectory`，SOAP `BrowseDirectChildren`，`Filter=*`。

### Level 1 — objectId "0" → PhotoRoot 容器

```xml
<container id="PhotoRoot" restricted="1" parentID="0" childCount="1">
  <dc:title>PhotoRoot</dc:title>
  <upnp:class>object.container</upnp:class>
  <av:mediaClass>P,V</av:mediaClass>
</container>
```

### Level 2 — objectId PhotoRoot → Date 容器

```xml
<container id="02_00_0598434472_000000_000000_000000" childCount="6">
  <dc:title>Date</dc:title>
  <upnp:class>object.container</upnp:class>
  <av:containerClass>photoAllDateTime:1</av:containerClass>
</container>
```

### Level 3 — Date → 日期文件夹容器

```
03_01_0598434472_000001_... title=2026-3-29        childCount=6
03_01_0598434472_000002_... title=2026-10-16      childCount=1
03_01_0598434472_000003_... title=2026-11-1       childCount=2
03_01_0598434472_000004_... title=2026-11-7       childCount=27
03_01_0598434472_000005_... title=2026-11-28      childCount=123  ← 本次实测
03_01_0598434472_000006_... title=2026-11-29      childCount=87
```

### Level 4 — 2026-11-28 → 真正的 `<item>`（核心证据）

每个 item **有 4 个 `<res>`**，顺序和 profile token 完全固定：

| # | protocolInfo | PN token | URL 前缀 | 含义 | 尺寸 |
|---|---|---|---|---|---|
| 1 | `http-get:*:image/jpeg:DLNA.ORG_PN=JPEG_LRG;DLNA.ORG_CI=1` | `JPEG_LRG` | `LRG_` | ≈1920×1080 预览 | — |
| 2 | `http-get:*:image/jpeg:DLNA.ORG_PN=JPEG_SM;DLNA.ORG_CI=1` | `JPEG_SM` | `SM_` | VGA 小图 | — |
| 3 | `http-get:*:image/jpeg:DLNA.ORG_PN=JPEG_TN;DLNA.ORG_CI=1` | `JPEG_TN` | `TN_` | 缩略图 | — |
| 4 | `http-get:*:image/jpeg:*` | **无**（第 4 字段 = `*`） | `ORG_` | **原始文件** | `7360×4912`, `size=5996544` |

**关键发现**：Sony ILCE-7R 的 **原始文件用 `protocolInfo` 第 4 字段为 wildcard `*` 来标识**，没有 PN profile token。URL 前缀 `ORG_` 是唯一能直接区分原始文件的文本线索。

以 DSC03201.JPG 为例：

```
res #1  URL: http://10.0.0.1:60151/LRG_DSC03201.JPG?...   PN=JPEG_LRG
res #2  URL: http://10.0.0.1:60151/SM_DSC03201.JPG?...   PN=JPEG_SM
res #3  URL: http://10.0.0.1:60151/TN_DSC03201.JPG?...   PN=JPEG_TN
res #4  URL: http://10.0.0.1:60151/ORG_DSC03201.JPG?...   PN=*   size=5996544  resolution=7360x4912
```

所有 10 个 item（DSC03201–DSC03210）呈现完全相同的 `<res>` 模式——这是 Sony ILCE-7R Share 模式 ContentDirectory 的稳定行为，而非单文件偶然。

## ObjectId 稳定性观察

Sony ContentDirectory objectId 格式是**设备内部生成的结构化 ID**，不以会话为作用域：

```
PhotoRoot → 02_00_0598434472_000000_000000_000000 → 03_01_0598434472_000005_000000_000000
                                                                     → 04_02_0598434472_000005_000001_000000
```

实测跨 WiFi 断连重连后，同一日期文件夹的 objectId 保持不变。但如果卡上新增/删除照片，序号段（`000005` / `000001` 部分）可能变化，导致旧 ID 返回 `NoSuchObject`（UPnP 600 错误）。这意味着我们必须在每次 Browse 时重新从返回里建立 objectId↔handle 映射，不能持久化。

## Root Cause — 选择器优先级错配

当前 `DlnaResourceSelector.originalResource()` 的优先级（commit `c895138`）：

```kotlin
fun originalResource(entry: DlnaEntry): DlnaResource? {
    val usable = entry.resources.filter { it.url.isNotBlank() }
    usable.firstOrNull { it.isRaw }                              // 1. RAW 容器
    usable.firstOrNull { it.profile.equals("PN_ORIGINAL") }      // 2. Sony HTTP token
    usable.firstOrNull { it.profile.equals("JPEG_LRG") }         // 3. ← 这里命中了！LRG_ 预览 ≈ 2M
    return usable.firstOrNull { !it.isThumbnail }                // 4. fallback
}
```

真机数据代入后：

| 资源 | profile | isThumbnail | isRaw | 被哪一级选中 |
|---|---|---|---|---|
| LRG_... | `JPEG_LRG` | ✗ | ✗ | **第 3 级** ← 被选为 "original" |
| SM_... | `JPEG_SM` | ✗ | ✗ | — |
| TN_... | `JPEG_TN` | ✓ | ✗ | — |
| ORG_... | **null** (`*`) | ✗ | ✗ | **无任何条件命中** |

**所有条件都跳过了真正的原始文件（第 4 个 `<res>`，profile=null），第 3 级把 JPEG_LRG（≈1920×1080 预览）当成了 original。**

## 为什么之前加的 "wildcard profile" 条件被漏掉了？

回查 `protocolProfile()` 的正则：

```kotlin
private fun protocolProfile(additionalInfo: String): String? {
    val regex = Regex("(?:DLNA\\.ORG_PN|SONY\\.COM_PN)=([^;]+)", RegexOption.IGNORE_CASE)
    return regex.find(additionalInfo)?.groupValues?.getOrNull(1)?.trim()?.ifBlank { null }
}
```

对 Sony 的第 4 个 `<res>`，`protocolInfo = "http-get:*:image/jpeg:*"`：
- `additionalInfo = "*"`（split(':')[3]）
- 正则匹配 `DLNA.ORG_PN=*` 或 `SONY.COM_PN=*` 时，`[^;]+` 会匹配 `*`，但 `.ifBlank { null }` — `"*"` 不是 blank，所以返回 `"*"`
- **然后 `DlnaResource.isThumbnail` 检查 `profile?.equals("JPEG_TN", ...)` 不会误判**（`"*"` ≠ `"JPEG_TN"`）
- **但 `originalResource` 也不会命中**（`profile.equals("JPEG_LRG")` 检查 `"*"` ≠ `"JPEG_LRG"`，且没有 `profile == null || profile == "*"` 这一级）

所以 `profile` 字段会是 `"*"` 而非 `null`。当前选择器没有 `profile == "*"` 的检查条件。

## 额外发现 — 目录层级比预期深一层

我们代码里 `ListObjectsAction.executeDlna()` 直接从 objectId `"0"` 开始 Browse，期望返回的就是 item。但 Sony ContentDirectory 的实际结构是：

```
"0" → PhotoRoot (container) → Date (container) → 日期文件夹 (container) → item
```

**3 层 container 之后才到 item。** 目前代码处理 container/item 分流逻辑是正确的（`DlnaEntry.Type.CONTAINER` → `PtpFormats.ASSOCIATION` → 可展开），所以能看到层级但下载拿到缩略图。如果有其他相机品牌的 DLNA MediaServer 直接把 item 放在 `"0"` 下（更扁平），我们也能处理——但对 Sony 来说我们永远会经历 3 层 container。

## 修复方案

### F1 — 在 `originalResource` 中加入 "wildcard profile = 原始文件" 优先级

新的优先级链（修复后）：

```kotlin
fun originalResource(entry: DlnaEntry): DlnaResource? {
    val usable = entry.resources.filter { it.url.isNotBlank() }
    // 1. RAW 容器（declared MIME 含 raw，profile 含 RAW，或 URL 后缀 .ARW/.NEF/...）
    usable.firstOrNull { it.isRaw }?.let { return it }
    // 2. Wildcard PN = Sony 式原始文件（protocolInfo 第 4 字段是 "*" 或 profile 为 null/"*"）
    //    URL 前缀 ORG_ 是原始文件文本线索，但 protocolInfo 通配更可靠
    usable.firstOrNull { it.profile == null || it.profile == "*" }?.let { return it }
    // 3. Sony HTTP token（PN_ORIGINAL 出现在部分 HTTP→DLNA bridge 场景）
    usable.firstOrNull { it.profile?.equals("PN_ORIGINAL", ignoreCase = true) == true }?.let { return it }
    // 4. DLNA 标准 JPEG_LRG ≈ 2M 预览（不是原始，但比 TN/SM 好）
    usable.firstOrNull { it.profile?.equals("JPEG_LRG", ignoreCase = true) == true }?.let { return it }
    // 5. 兜底：任何非 thumbnail
    return usable.firstOrNull { !it.isThumbnail } ?: usable.firstOrNull()
}
```

### F2 — `isThumbnail` 不应排除 wildcard profile

当前 `isThumbnail` 检查 `profile?.equals("JPEG_TN"...)` — 对 `"*"` profile 返回 false，这是正确的，不需要改。但要确认：如果某个设备的 wildcard resource 同时带 TN 后缀（极端场景），我们的第 2 级优先应该仍然选 wildcard（因为它是声明式原始文件），而不是让第 5 级 fallback 排除它。修复后第 2 级在第 5 级之前，没问题。

### F3 — `originalResource` 还需要返回该 resource 的 `sizeBytes`

我们在 `ListObjectsAction.executeDlna` 里用 `originalRes?.sizeBytes` 作为 `PtpObject.sizeBytes`。Sony 的第 4 个 `<res>` 有 `size="5996544"` 属性，会被 `parseDidlLite` 正确填充到 `DlnaResource.sizeBytes`。一旦 F1 修复生效，`originalResource` 就会返回正确的那个 `<res>`，size 也就对了。不需要额外改动。

## Scope of Fix

| 模块 | 改动 | 复杂度 |
|---|---|---|
| `transport/DlnaContentDirectoryTransport.kt` | `DlnaResourceSelector.originalResource()` 加 wildcard profile 优先级 | 低（1 行 + 1 条件） |
| `transport/DlnaContentDirectoryTransport.kt` | `isThumbnail` — 无需改动（已正确） | 无 |
| `action/ListObjectsAction.kt` | 无需改动（sizeBytes 链路已就绪） | 无 |
| `action/DownloadAction.kt` | 无需改动（调用 `DlnaResourceSelector.original(entry)`，修复后自动走对 URL） | 无 |
| `action/ThumbnailAction.kt` | 无需改动（`thumbnail()` 匹配 JPEG_TN/SM/TN profile，Sony 有明确 TN，已正确） | 无 |

## Open Questions

1. **ARW 原始文件**：ILCE-7R 机身如果插了 RAW+JPEG 同时记录的卡，Share 模式下 ContentDirectory 会暴露几个 `<res>`？Sony 会给 RAW 单独一个 wildcard profile resource 还是用 RAW 专属 PN token？需要用有 RAW 数据的卡实测。
2. **Sony HTTP avContent 在 Share 模式下是否可访问**：`http://10.0.0.1:10000/sony/avContent` 的 `getContentList` 在 Share 模式端口 10000 是否可达？如果可达，`content[].original[].url` 可能走不同端口（如 56001），那我们可以同时支持两条文件获取路径——DLNA 用于浏览，HTTP 用于下载（`CAMERA-NEXAPI-000002` open question 1/2）。
3. **XPushList 端口**：Description XML 宣告的 `urn:schemas-sony-com:service:XPushList:1` 我们还没研究。它可能提供事件订阅（目录变化通知），但非阻塞。
4. **其他 Sony 相机是否也用 wildcard profile 暴露原始文件**：ILCE-6000、ILCE-7M2（已带 PTP/IP，DLNA 只是 fallback）、HX 系列等。如果所有 Sony 都用 `PN=*` 模式，那我们的修复可以推广；如果某些用 PN_ORIGINAL，我们需要保留两个分支。

## Acceptance Criteria

- [ ] `DlnaResourceSelector.originalResource(entry)` 对 Sony ILCE-7R item 返回 `ORG_` 前缀的 `<res>`，而非 `LRG_`
- [ ] 下载 DSC03201.JPG 拿到 5996544 字节（+/- 少量 header overhead），而非 ≈2M
- [ ] 缩略图路径仍然拿到 TN_ URL（`DlnaResourceSelector.thumbnail` 不被影响）
- [ ] `PtpObject.sizeBytes` 显示正确的原始文件尺寸
- [ ] 文件后缀正确（`.JPG`，来自 ORG_ URL 或 dc:title）

## Change History

| Date | Change |
| --- | --- |
| 2026-11-30 | Initial draft — 4 级真机 Browse 拿到 DIDL-Lite item 结构，定位 `originalResource` 第 3 级命中 JPEG_LRG 而非第 4 级 wildcard profile，给出 F1/F2/F3 修复方案。 |
