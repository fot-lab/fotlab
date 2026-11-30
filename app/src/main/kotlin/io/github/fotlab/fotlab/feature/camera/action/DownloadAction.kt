package io.github.fotlab.fotlab.feature.camera.action

import io.github.fotlab.fotlab.feature.camera.model.toPtpInt
import io.github.fotlab.fotlab.feature.camera.protocol.opcode.PtpSony
import io.github.fotlab.fotlab.feature.camera.protocol.opcode.PtpStd
import io.github.fotlab.fotlab.feature.camera.transport.DlnaHttp
import io.github.fotlab.fotlab.feature.camera.transport.DlnaResourceSelector
import java.io.IOException
import java.io.OutputStream

/**
 * Download one object's bytes into an [OutputStream].
 *
 * PTP paths chunk by profile size using GetPartialObject — Sony 0x923D takes
 * a 5-param shape (handle + packedFormat + 64-bit offset + size) instead of
 * the standard 3-param. All variants look up opcodes via [Opcodes.partialObject].
 *
 * HTTP path pulls the best URL (rawUrl or jpegUrl) from [ObjectUrlCache]
 * populated by the list action. Sony HTTP returns the whole file at once —
 * no chunking, no offset params.
 */
object DownloadAction {

    private const val MAX_STANDARD_OFFSET: Long = 0xFFFFFFFFL

    suspend fun execute(
        ctx: CameraActionContext,
        handle: Long,
        totalBytes: Long,
        output: OutputStream,
        progress: (Long) -> Unit = {},
    ): Long = when {
        ctx.path.isDlna -> executeDlna(ctx, handle, output, progress)
        ctx.path.isHttp -> executeHttp(ctx, handle, output, progress)
        ctx.path.isPtp  -> executePtp(ctx, handle, totalBytes, output, progress)
        else -> error("Unknown TransportPath: ${ctx.path}")
    }

    private suspend fun executePtp(
        ctx: CameraActionContext,
        handle: Long,
        totalBytes: Long,
        output: OutputStream,
        progress: (Long) -> Unit,
    ): Long {
        val pair = Opcodes.partialObject(ctx)
        val skipStandard = ctx.path.isVendorSegment && pair.standard == null
        val packedFormat = PtpSony.STILL_IMAGE_PACKED_FORMAT

        // Sony 0x923D shape: (handle 24-bit low) + packedFormat + (offset 64-bit LE) + size
        // Only active when the effective segment is still SONY_0X92XX (ptpStdOnly=false);
        // when ptpStdOnly=true, effectiveSegment drops to ISO and we use standard shape.
        val useSonyShape = ctx.segment == Segment.SONY_0X92XX
        val chunk = ctx.profile.chunkSize(ctx.profile.preferredChunkBytes)

        var offset = 0L
        while (offset < totalBytes) {
            val size = minOf(chunk.toLong(), totalBytes - offset).toInt()
            val params = if (useSonyShape) {
                sonyPartialParams(handle, offset, size, packedFormat)
            } else {
                intArrayOf(handle.toPtpInt(), offset.toPtpInt(), size)
            }
            val result = PtpExecutor.execute(
                ctx = ctx, standard = pair.standard, vendor = pair.vendor,
                params = params, expectDataIn = true, skipStandard = skipStandard || useSonyShape,
            )
            val bytes = result.data ?: throw IOException("Missing data phase for object $handle")
            output.write(bytes); output.flush()
            offset += bytes.size; progress(offset)
            if (bytes.size < size) break
        }
        return offset
    }

    private suspend fun executeHttp(
        ctx: CameraActionContext,
        handle: Long,
        output: OutputStream,
        progress: (Long) -> Unit,
    ): Long {
        val urls = ctx.objectUrlCache[handle]
            ?: throw IllegalStateException(
                "No URL cache entry for handle $handle — list objects before downloading",
            )
        val url = urls.bestUrl
            ?: throw IOException("Sony HTTP object $handle has no downloadable URL")
        return SonyHttpExecutor.downloadTo(ctx, url, output) { copied -> progress(copied) }
    }

    /** DLNA download — reuse the DIDL entry captured during listing (or fall
     *  back to BrowseMetadata), pick the resource that carries the full file
     *  (RAW first, then `PN_ORIGINAL` / `JPEG_LRG`), then stream that res URL.
     *  The selection never fails for a missing RAW rendition: a JPEG-only
     *  server simply yields the largest still it advertises.
     *  XPushList lifecycle notifications are sent once per batch by
     *  [CameraFileRepository] so a queued transfer reports real counts. */
    private suspend fun executeDlna(
        ctx: CameraActionContext,
        handle: Long,
        output: OutputStream,
        progress: (Long) -> Unit,
    ): Long {
        val transport = ctx.dlnaTransport
            ?: error("DLNA transport missing")
        val entry = ctx.dlnaEntry(handle) ?: run {
            val objectId = ctx.dlnaParentId(handle)
                ?: throw IOException("No DLNA objectId cached for handle $handle")
            val result = transport.browse(objectId = objectId, browseFlag = "BrowseMetadata",
                startingIndex = 0, requestedCount = 1)
            result.entries.firstOrNull()
                ?: throw IOException("DLNA BrowseMetadata returned no result for $objectId")
        }
        val url = DlnaResourceSelector.original(entry)
            ?: throw IOException("DLNA item ${entry.objectId} has no downloadable resource URL")
        return DlnaHttp.downloadTo(url, output) { copied -> progress(copied) }
    }

    private fun sonyPartialParams(handle: Long, offset: Long, size: Int, packedFormat: Long): IntArray = intArrayOf(
        (handle and 0x00FFFFFFL).toPtpInt(), packedFormat.toPtpInt(),
        offset.toPtpInt(), (offset ushr 32).toPtpInt(), size,
    )
}
