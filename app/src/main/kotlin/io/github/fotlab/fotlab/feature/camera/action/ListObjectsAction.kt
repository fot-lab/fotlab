package io.github.fotlab.fotlab.feature.camera.action

import io.github.fotlab.fotlab.feature.camera.model.CameraLinkException
import io.github.fotlab.fotlab.feature.camera.model.PTP_PARENT_ALL
import io.github.fotlab.fotlab.feature.camera.model.PTP_PARENT_ROOT
import io.github.fotlab.fotlab.feature.camera.model.PtpFormats
import io.github.fotlab.fotlab.feature.camera.model.PtpMediaFilter
import io.github.fotlab.fotlab.feature.camera.model.PtpObject
import io.github.fotlab.fotlab.feature.camera.model.PtpObjectInfo
import io.github.fotlab.fotlab.feature.camera.model.PtpResponseException
import io.github.fotlab.fotlab.feature.camera.model.toPtpInt
import io.github.fotlab.fotlab.feature.camera.operation.SonyContentListDecoder
import io.github.fotlab.fotlab.feature.camera.protocol.opcode.PtpSony
import io.github.fotlab.fotlab.feature.camera.protocol.opcode.SonyHttp
import io.github.fotlab.fotlab.feature.camera.transport.DlnaEntry
import io.github.fotlab.fotlab.feature.camera.transport.DlnaResource
import io.github.fotlab.fotlab.feature.camera.transport.DlnaResourceSelector
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * List objects by storage + parent folder + media filter.
 *
 * Routing is 100% [TransportPath]-driven: the routine never reads vendor
 * or transport fields directly — it reads [ctx.path](CameraActionContext.path)
 * and looks its opcodes up in [Opcodes.objectHandles].
 *
 * ### TransportPath → listing strategy
 * | TransportPath                 | Strategy                                                      |
 * |-------------------------------|---------------------------------------------------------------|
 * | PTP_USB_STD_ISO               | Standard GetObjectHandles (0x1007) + per-handle GetObjectInfo |
 * | PTP_IP_STD_ISO                | Standard GetObjectHandles (0x1007) + per-handle GetObjectInfo |
 * | PTP_USB_SONY_0X92XX           | Sony CONTENT_LIST (0x923C) — pages with timestamp cursor       |
 * | HTTP_IP_SONY_NEX              | Sony ScalarWebAPI getContentList, paginated stIdx/cnt=100      |
 * | PTP_USB_CANON_0X91XX          | Standard → Canon OBJECT_HANDLES (0x9116) fallback              |
 * | PTP_IP_CANON_0X91XX           | Standard → Canon OBJECT_HANDLES (0x9116) fallback              |
 * | PTP_USB_NIKON_0X90XX          | Standard → Nikon OBJECT_HANDLES (0x90C7) fallback             |
 * | PTP_IP_NIKON_0X90XX           | Standard → Nikon OBJECT_HANDLES (0x90C7) fallback              |
 * | PTP_USB_FUJI_0XD2XX           | Standard GetObjectHandles (Fuji USB skips GetStorageIDs earlier)|
 */
object ListObjectsAction {

    private const val MAX_LIST_PAGES = 10_000
    private const val MAX_DLNA_PAGES = 200
    private const val DLNA_PAGE_SIZE = 100
    private const val ALL_STORAGES_SENTINEL: Long = 0xFFFFFFFFL

    suspend fun execute(
        ctx: CameraActionContext,
        storageId: Long,
        parent: Long = PTP_PARENT_ROOT,
        filter: PtpMediaFilter = PtpMediaFilter.ALL,
        batchSize: Int = 500,
    ): List<PtpObject> = when {
        ctx.path.isDlna -> executeDlna(ctx, storageId, parent, filter)
        ctx.path.isHttp -> executeHttp(ctx, storageId, filter)
        // Sony 0x92xx ContentList returns parent-sentinel (handles < 0) vs
        // standard PTP ObjectHandles where root is handle=0 — dedicated routine.
        ctx.path == TransportPath.PTP_USB_SONY_0X92XX -> listObjectsSonyContentList(ctx, storageId, filter)
        ctx.path.isPtp  -> executePtpStandard(ctx, storageId, parent, filter, batchSize)
        else -> error("Unknown TransportPath: ${ctx.path}")
    }

    // ── Progressive listing ─────────────────────────────────────────────

    /**
     * The same listing as [execute], emitted while it is still being assembled.
     *
     * The first emission carries one placeholder row per handle: the device answers the
     * handle list in a single round trip, so the grid can take its final shape at once.
     * Every later emission replaces the rows whose object info has arrived, in handle
     * order, so nothing shifts under the user's finger.
     *
     * Only the standard PTP path streams, because its cost *is* the per-handle
     * GetObjectInfo that waiting for the whole list hides. The paginated paths (Sony
     * content list, Sony HTTP, DLNA) derive a row per entry from one page reply and emit
     * the finished list once.
     */
    fun stream(
        ctx: CameraActionContext,
        storageId: Long,
        parent: Long = PTP_PARENT_ROOT,
        filter: PtpMediaFilter = PtpMediaFilter.ALL,
    ): Flow<List<PtpObject>> = when {
        ctx.path.isPtp && ctx.path != TransportPath.PTP_USB_SONY_0X92XX ->
            streamPtpStandard(ctx, storageId, parent, filter)
        else -> flow { emit(execute(ctx, storageId, parent, filter)) }
    }

    /**
     * Shortest interval between two progressive emissions, in nanoseconds.
     *
     * Each resolved object does change the list, but repainting the grid hundreds of times
     * to reveal one more name is wasted work. 80 ms keeps the fill visibly continuous while
     * collapsing a fast device's replies into a handful of recompositions.
     */
    private const val PROGRESS_EMIT_NANOS: Long = 80_000_000L

    private fun streamPtpStandard(
        ctx: CameraActionContext,
        storageId: Long,
        parent: Long,
        filter: PtpMediaFilter,
    ): Flow<List<PtpObject>> = flow {
        delay(ctx.profile.preListDelayUsbMs)
        val handles = listHandles(ctx, storageId, parent)
        if (handles.isEmpty()) {
            emit(emptyList())
            return@flow
        }
        // One slot per handle, in the order the device returned them. A slot holds a
        // pending row or the resolved row; `null` marks a resolved row the filter rejected.
        val slots = arrayOfNulls<PtpObject>(handles.size)
        handles.forEachIndexed { index, handle ->
            slots[index] = PtpObject(
                handle = handle,
                name = "",
                format = PtpFormats.UNDEFINED,
                sizeBytes = 0L,
                pending = true,
            )
        }
        emit(slots.filterNotNull())

        var lastEmit = System.nanoTime()
        handles.forEachIndexed { index, handle ->
            val info = try {
                ObjectInfoAction.execute(ctx, handle)
            } catch (_: PtpResponseException) {
                PtpObjectInfo(handle = handle)
            }
            val folder = info.format == PtpFormats.ASSOCIATION
            val accepted = folder || filter == PtpMediaFilter.ALL || filter.accepts(info.format)
            slots[index] = if (accepted) {
                PtpObject(
                    handle = handle, name = info.name.ifEmpty { handle.toString() },
                    format = info.format, sizeBytes = info.sizeBytes,
                    storageId = info.storageId, parent = info.parent,
                    hasThumbnail = info.thumbBytes > 0,
                )
            } else {
                null
            }
            val now = System.nanoTime()
            if (index == handles.lastIndex || now - lastEmit >= PROGRESS_EMIT_NANOS) {
                emit(slots.filterNotNull())
                lastEmit = now
            }
        }
    }

    // ── Standard PTP path (with vendor fallback from Opcodes table) ─────

    private suspend fun executePtpStandard(
        ctx: CameraActionContext,
        storageId: Long,
        parent: Long,
        filter: PtpMediaFilter,
        batchSize: Int,
    ): List<PtpObject> {
        delay(ctx.profile.preListDelayUsbMs)
        val handles = listHandles(ctx, storageId, parent)
        val result = ArrayList<PtpObject>(handles.size)
        handles.chunked(batchSize).forEach { batch ->
            batch.forEach { handle ->
                val info = try {
                    ObjectInfoAction.execute(ctx, handle)
                } catch (_: PtpResponseException) {
                    PtpObjectInfo(handle = handle)
                }
                val folder = info.format == PtpFormats.ASSOCIATION
                val accepted = folder || filter == PtpMediaFilter.ALL || filter.accepts(info.format)
                if (accepted) {
                    result += PtpObject(
                        handle = handle, name = info.name.ifEmpty { handle.toString() },
                        format = info.format, sizeBytes = info.sizeBytes,
                        storageId = info.storageId, parent = info.parent,
                        hasThumbnail = info.thumbBytes > 0,
                    )
                }
            }
        }
        return result
    }

    private suspend fun listHandles(
        ctx: CameraActionContext,
        storageId: Long,
        parent: Long,
    ): List<Long> {
        val pair = Opcodes.objectHandles(ctx)
        val skipStandard = ctx.path.isVendorSegment && pair.standard == null
        val params = intArrayOf(storageId.toPtpInt(), 0, parent.toPtpInt())
        val result = PtpExecutor.execute(
            ctx = ctx, standard = pair.standard, vendor = pair.vendor,
            params = params, expectDataIn = true, skipStandard = skipStandard,
        )
        var handles = decodeHandles(result.data)
        if (handles.isEmpty() && parent == PTP_PARENT_ROOT) {
            val fallback = PtpExecutor.execute(
                ctx = ctx, standard = pair.standard, vendor = pair.vendor,
                params = intArrayOf(ALL_STORAGES_SENTINEL.toPtpInt(), 0, PTP_PARENT_ALL.toPtpInt()),
                expectDataIn = true, skipStandard = skipStandard,
            )
            handles = decodeHandles(fallback.data)
        }
        return handles
    }

    private fun decodeHandles(raw: ByteArray?): List<Long> {
        if (raw == null || raw.size < 4) return emptyList()
        return try {
            val buffer = java.nio.ByteBuffer.wrap(raw).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val count = buffer.int.toLong() and 0xFFFFFFFFL
            if (count < 0 || count > 200_000 || (count * 4) + 4 > raw.size) return emptyList()
            ArrayList<Long>(count.toInt()).apply { repeat(count.toInt()) { add(buffer.int.toLong() and 0xFFFFFFFFL) } }
        } catch (_: RuntimeException) { emptyList() }
    }

    // ── Sony CONTENT_LIST path (PTP_USB_SONY_0X92XX) ────────────────────

    private suspend fun listObjectsSonyContentList(
        ctx: CameraActionContext,
        storageId: Long,
        filter: PtpMediaFilter,
    ): List<PtpObject> {
        val targets = if (storageId == ALL_STORAGES_SENTINEL) {
            StoragesAction.execute(ctx).map { it.id }.filter { it != ALL_STORAGES_SENTINEL }
        } else {
            listOf(storageId)
        }
        if (targets.isEmpty()) return emptyList()
        delay(ctx.profile.preListDelayUsbMs)

        val result = ArrayList<PtpObject>(1024)
        for (target in targets) {
            val classByte = (target ushr 24).toInt()
            var cursor = 0L
            var pages = 0
            val seenHandles = mutableSetOf<Long>()
            while (pages < MAX_LIST_PAGES) {
                pages++
                val page = PtpExecutor.execute(
                    ctx = ctx, standard = null, vendor = PtpSony.CONTENT_LIST,
                    params = intArrayOf(cursor.toPtpInt(), (cursor ushr 32).toPtpInt(), PtpSony.CONTENT_LIST_PAGE_SIZE, classByte, 0),
                    expectDataIn = true, skipStandard = true,
                )
                // The single decoder of record (operation/SonyContentListDecoder) —
                // 148-byte header + record-chain layout, bounds-guarded per read.
                val decoded = SonyContentListDecoder.decodePage(page.data)
                if (decoded.recordCount <= 0 || decoded.entries.isEmpty()) break
                for (entry in decoded.entries) {
                    if (!seenHandles.add(entry.handle)) continue
                    val accepted = filter == PtpMediaFilter.ALL || filter.accepts(entry.format)
                    if (accepted) {
                        result += PtpObject(
                            handle = entry.handle, name = entry.name.ifEmpty { entry.handle.toString() },
                            format = entry.format, sizeBytes = entry.sizeBytes,
                            storageId = target, parent = 0L, hasThumbnail = entry.hasImageBlock,
                        )
                    }
                }
                if (decoded.recordCount < PtpSony.CONTENT_LIST_PAGE_SIZE) break
                cursor = if (decoded.maxCursor == cursor) cursor + 1 else decoded.maxCursor
            }
        }
        return result
    }

    // ── DLNA path (ContentDirectory SOAP) ───────────────────────────────

    /** Browse the ContentDirectory. [parent] maps to objectId: PTP root → "0"
     *  (the transport resolves this to the populated root, standard first);
     *  non-root [parent] is looked up from the DIDL objectId map built during
     *  the previous listing. All pages are collected, not just the first. */
    private suspend fun executeDlna(
        ctx: CameraActionContext,
        storageId: Long,
        parent: Long,
        filter: PtpMediaFilter,
    ): List<PtpObject> {
        val transport = ctx.dlnaTransport
            ?: error("DLNA transport missing")
        val objectId = if (parent == PTP_PARENT_ROOT) "0" else {
            ctx.dlnaParentId(parent) ?: "0"
        }

        val result = ArrayList<PtpObject>(128)
        val seen = HashSet<Long>()
        var start = 0
        var pages = 0
        var totalMatched = Int.MAX_VALUE
        while (pages < MAX_DLNA_PAGES && start < totalMatched) {
            pages++
            val page = transport.browse(
                objectId = objectId,
                browseFlag = "BrowseDirectChildren",
                startingIndex = start,
                requestedCount = DLNA_PAGE_SIZE,
            )
            // Some servers omit TotalMatches; keep paging until a short page.
            if (page.totalMatched > 0) totalMatched = page.totalMatched
            if (page.entries.isEmpty() || page.numberReturned == 0) break
            for (entry in page.entries) {
                val handle = ctx.objectIdToHandle(entry.objectId)
                if (!seen.add(handle)) continue
                ctx.cacheHandleObjectId(handle, entry.objectId)
                ctx.cacheDlnaEntry(handle, entry)
                when (entry.type) {
                    DlnaEntry.Type.CONTAINER -> {
                        val name = entry.title.ifBlank { handle.toString() }
                        result += PtpObject(
                            handle = handle, name = name,
                            format = PtpFormats.ASSOCIATION, sizeBytes = 0L,
                            storageId = storageId, parent = parent, hasThumbnail = false,
                        )
                        ctx.cacheObjectInfo(handle, PtpObjectInfo(
                            handle = handle, storageId = storageId,
                            format = PtpFormats.ASSOCIATION, parent = parent, name = name,
                        ))
                    }
                    DlnaEntry.Type.ITEM -> {
                        val originalRes = DlnaResourceSelector.originalResource(entry)
                        val format = dlnaFormatOf(originalRes, entry.mimeType)
                        val accepted = filter == PtpMediaFilter.ALL || filter.accepts(format)
                        if (accepted) {
                            val thumbnail = DlnaResourceSelector.thumbnail(entry)
                            val original = originalRes?.url
                            val name = entry.filenameFor(originalRes)
                            // Advertise the size of the resource that will actually be streamed:
                            // the download path verifies written bytes against this value, so
                            // reporting the first <res> (often the thumbnail) would fail it.
                            val size = originalRes?.sizeBytes ?: entry.sizeBytes ?: 0L
                            result += PtpObject(
                                handle = handle, name = name,
                                format = format, sizeBytes = size,
                                storageId = storageId, parent = parent,
                                hasThumbnail = thumbnail != null && thumbnail != original,
                            )
                            ctx.cacheObjectInfo(handle, PtpObjectInfo(
                                handle = handle, storageId = storageId, format = format,
                                sizeBytes = size, parent = parent, name = name,
                                pixelWidth = entry.width?.toLong() ?: 0L,
                                pixelHeight = entry.height?.toLong() ?: 0L,
                                thumbBytes = if (thumbnail != null) 1L else 0L,
                            ))
                        }
                    }
                }
            }
            start += if (page.numberReturned > 0) page.numberReturned else page.entries.size
            if (page.numberReturned < DLNA_PAGE_SIZE) break
        }
        return result
    }

    /**
     * Format for a DLNA item, taken from the resource that will be downloaded: a RAW
     * container keeps its RAW format even when the entry MIME advertises the JPEG side.
     */
    private fun dlnaFormatOf(resource: DlnaResource?, fallbackMime: String?): Long = when {
        resource?.isRaw == true -> PtpFormats.ARW
        else -> dlnaMimeTypeToPtpFormat(resource?.contentType?.takeIf { it.isNotBlank() } ?: fallbackMime)
    }

    private fun dlnaMimeTypeToPtpFormat(mime: String?): Long = when {
        mime == null -> PtpFormats.JPEG
        mime.contains("jpeg") || mime.contains("jpg") -> PtpFormats.JPEG
        mime.contains("png") -> PtpFormats.PNG
        mime.contains("tiff") -> PtpFormats.TIFF
        mime.contains("gif") -> PtpFormats.GIF
        mime.contains("raw") -> PtpFormats.ARW
        mime.contains("mp4") -> 0x9582L // MP4 video
        mime.contains("mpeg") -> 0x9580L // MPEG
        else -> PtpFormats.JPEG
    }

    // ── HTTP path (Sony NEX ScalarWebAPI) ───────────────────────────────

    private suspend fun executeHttp(
        ctx: CameraActionContext,
        storageId: Long,
        filter: PtpMediaFilter,
    ): List<PtpObject> {
        // Availability gate from the connection-time `getAvailableApiList`
        // probe. An empty (unprobed) snapshot reads as unknown and lets the
        // call through, so this only fires for bodies that explicitly said
        // they cannot list content.
        val transport = ctx.httpTransport
        if (transport != null && !transport.supportsAvContent(SonyHttp.AvContent.GET_CONTENT_LIST)) {
            throw CameraLinkException(
                "Sony HTTP: getContentList is not in the camera's available API list " +
                    "(reported: ${transport.capabilities.avContent.sorted().joinToString()})",
            )
        }

        ctx.objectUrlCache.clear()

        val storages = StoragesAction.execute(ctx)
        val target = storages.firstOrNull { it.id == storageId } ?: storages.firstOrNull() ?: return emptyList()
        val sourceUri = buildSonySourceUri(target)
        val result = mutableListOf<PtpObject>()
        var start = 0
        val pageSize = 24 // Scalar WebAPI caps getContentList at 24 entries per call.
        val contentTypes = when (filter) {
            PtpMediaFilter.ALL -> emptyList()
            PtpMediaFilter.IMAGE -> listOf("still")
            PtpMediaFilter.VIDEO -> listOf("movie_mp4", "movie_xavcs")
        }
        while (true) {
            val params = LinkedHashMap<String, Any>().apply {
                put("uri", sourceUri)
                put("stIdx", start)
                put("cnt", pageSize)
                put("target", "all")
                put("view", "flat")
                put("sort", "")
                if (contentTypes.isNotEmpty()) put("type", contentTypes)
            }
            val response = SonyHttpExecutor.callAvContent(
                ctx = ctx, method = SonyHttp.AvContent.GET_CONTENT_LIST,
                params = listOf(params),
                version = SonyHttp.VERSION_CONTENT_LIST,
            )
            val items = response.optJSONArray("result")?.optJSONArray(0) ?: break
            for (i in 0 until items.length()) {
                try {
                    val item = items.getJSONObject(i)
                    val handle = SonyHttpContentAdapter.makeSyntheticHandle(storageId, start + i)
                    val urls = SonyHttpContentAdapter.extractUrls(item)
                    ctx.objectUrlCache[handle] = urls
                    val obj = SonyHttpContentAdapter.toPtpObject(item, storageId, handle.toInt())
                    val accepted = filter == PtpMediaFilter.ALL || filter.accepts(obj.format)
                    if (accepted) {
                        ctx.cacheObjectInfo(handle, PtpObjectInfo(
                            handle = handle, storageId = obj.storageId, format = obj.format,
                            sizeBytes = obj.sizeBytes, parent = obj.parent, name = obj.name,
                            thumbBytes = if (urls.thumbnailUrl != null) 1L else 0L,
                        ))
                        result += obj
                    }
                } catch (_: Exception) { /* skip malformed */ }
            }
            start += items.length()
            if (items.length() < pageSize) break
        }
        return result
    }

    private fun buildSonySourceUri(target: io.github.fotlab.fotlab.feature.camera.model.PtpStorage): String {
        val parts = target.description.split(':', limit = 2)
        return if (parts.size == 2) "${parts[0]}:${parts[1]}" else target.description
    }
}
