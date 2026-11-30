package io.github.fotlab.fotlab.feature.camera.action

import io.github.fotlab.fotlab.feature.camera.model.toPtpInt
import io.github.fotlab.fotlab.feature.camera.transport.DlnaHttp
import io.github.fotlab.fotlab.feature.camera.transport.DlnaResourceSelector
import java.io.IOException

/**
 * Thumbnail bytes for one object.
 *
 * PTP paths use GetThumb (0x100A) with vendor overrides pulled from [Opcodes.thumbnail].
 * HTTP path pulls the thumbnailUrl from [ObjectUrlCache] — every Sony
 * getContentList item carries it inline, filled during [ListObjectsAction.executeHttp].
 */
object ThumbnailAction {

    suspend fun execute(ctx: CameraActionContext, handle: Long): ByteArray = when {
        ctx.path.isDlna -> executeDlna(ctx, handle)
        ctx.path.isHttp -> executeHttp(ctx, handle)
        ctx.path.isPtp  -> executePtp(ctx, handle)
        else -> error("Unknown TransportPath: ${ctx.path}")
    }

    // ── PTP path ─────────────────────────────────────────────────────────

    private suspend fun executePtp(ctx: CameraActionContext, handle: Long): ByteArray {
        val pair = Opcodes.thumbnail(ctx)
        val skipStandard = ctx.path.isVendorSegment && pair.standard == null
        val result = PtpExecutor.executeNoRetry(
            ctx = ctx, standard = pair.standard, vendor = pair.vendor,
            params = intArrayOf(handle.toPtpInt()), expectDataIn = true, skipStandard = skipStandard,
        )
        return result.data ?: throw IOException("Device returned no thumbnail for $handle")
    }

    // ── HTTP path ────────────────────────────────────────────────────────

    private suspend fun executeHttp(ctx: CameraActionContext, handle: Long): ByteArray {
        val urls = ctx.objectUrlCache[handle]
            ?: throw IllegalStateException(
                "No URL cache entry for handle $handle — list objects before fetching thumbnails",
            )
        val url = urls.thumbnailUrl
            ?: throw IOException("Sony HTTP object $handle has no thumbnailUrl")
        return SonyHttpExecutor.download(ctx, url)
    }

    // ── DLNA path ────────────────────────────────────────────────────────

    /** Use the DIDL entry cached during listing and select a thumbnail `<res>`
     *  by protocolInfo (JPEG_TN / JPEG_SM / HEIF_TN), falling back to the
     *  secondary resource. BrowseMetadata is only used when the cache was lost. */
    private suspend fun executeDlna(ctx: CameraActionContext, handle: Long): ByteArray {
        val entry = ctx.dlnaEntry(handle) ?: run {
            val objectId = ctx.dlnaParentId(handle)
                ?: throw IOException("No DLNA objectId cached for handle $handle")
            val transport = ctx.dlnaTransport
                ?: error("DLNA transport missing")
            val result = transport.browse(objectId = objectId, browseFlag = "BrowseMetadata",
                startingIndex = 0, requestedCount = 1)
            result.entries.firstOrNull()
                ?: throw IOException("DLNA BrowseMetadata returned no result for $objectId")
        }
        val url = DlnaResourceSelector.thumbnail(entry)
            ?: throw IOException("DLNA item ${entry.objectId} has no resource URL")
        return DlnaHttp.download(url)
    }
}
