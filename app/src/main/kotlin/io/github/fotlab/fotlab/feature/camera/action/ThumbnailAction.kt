package io.github.fotlab.fotlab.feature.camera.action

import io.github.fotlab.fotlab.feature.camera.model.toPtpInt
import io.github.fotlab.fotlab.feature.camera.transport.DlnaHttp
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

    /** DLNA DIDL items may have multiple `<res>` elements; the second one
     *  is typically the thumbnail. Fall back to the raw URL if none found. */
    private suspend fun executeDlna(ctx: CameraActionContext, handle: Long): ByteArray {
        val objectId = ctx.dlnaParentId(handle)
            ?: throw IOException("No DLNA objectId cached for handle $handle")
        val transport = ctx.dlnaTransport
            ?: error("DLNA transport missing")
        val result = transport.browse(objectId = objectId, browseFlag = "BrowseMetadata",
            startingIndex = 0, requestedCount = 1)
        val entry = result.entries.firstOrNull()
            ?: throw IOException("DLNA BrowseMetadata returned no result for $objectId")
        // Pick first non-raw res URL as thumbnail fallback
        val url = entry.resourceUrls.firstOrNull()
            ?: throw IOException("DLNA item $objectId has no resource URL")
        return DlnaHttp.download(url)
    }
}
