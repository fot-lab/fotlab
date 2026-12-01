package io.github.fotlab.fotlab.feature.camera.action

import io.github.fotlab.fotlab.feature.camera.model.CameraLinkException
import io.github.fotlab.fotlab.feature.camera.model.toPtpInt
import io.github.fotlab.fotlab.feature.camera.protocol.opcode.SonyHttp

/**
 * Delete one object from the device.
 *
 * PTP: standard DeleteObject (0x100B) for ISO and most vendor blocks;
 * Sony 0x9250 needs a class byte in its parameter array on top of the handle.
 * Opcodes come from [Opcodes.delete].
 *
 * HTTP: Sony ScalarWebAPI `deleteContent` is used when the content URI was
 * cached during listing; DLNA ContentDirectory has no delete action.
 */
object DeleteAction {

    suspend fun execute(ctx: CameraActionContext, handle: Long) = when {
        ctx.path.isDlna -> throw UnsupportedOperationException("DLNA ContentDirectory does not support delete")
        ctx.path.isHttp -> executeHttp(ctx, handle)
        ctx.path.isPtp  -> executePtp(ctx, handle)
        else -> error("Unknown TransportPath: ${ctx.path}")
    }

    private suspend fun executeHttp(ctx: CameraActionContext, handle: Long) {
        // Availability gate from the connection-time `getAvailableApiList`
        // probe (unknown → allowed). A body that never advertises
        // deleteContent would otherwise answer with a bare error code.
        val transport = ctx.httpTransport
        if (transport != null && !transport.supportsAvContent(SonyHttp.AvContent.DELETE_CONTENT)) {
            throw CameraLinkException(
                "Sony HTTP: deleteContent is not in the camera's available API list " +
                    "(reported: ${transport.capabilities.avContent.sorted().joinToString()})",
            )
        }

        val uri = ctx.objectUrlCache[handle]?.uri
            ?: throw UnsupportedOperationException("No Scalar content URI cached for handle $handle")
        SonyHttpExecutor.callAvContent(
            ctx = ctx,
            method = SonyHttp.AvContent.DELETE_CONTENT,
            params = listOf(mapOf("targetUri" to uri)),
            version = SonyHttp.VERSION_DELETE_CONTENT,
        )
    }

    private suspend fun executePtp(ctx: CameraActionContext, handle: Long) {
        val pair = Opcodes.delete(ctx)
        val skipStandard = ctx.path.isVendorSegment && pair.standard == null

        // Sony 0x9250 needs a class byte after the handle — standard shape is (handle) only.
        val params = when (ctx.path) {
            TransportPath.PTP_USB_SONY_0X92XX -> intArrayOf(
                (handle and 0x00FFFFFFL).toPtpInt(),
                1, // still-image class
            )
            else -> intArrayOf(handle.toPtpInt())
        }

        PtpExecutor.executeNoRetry(
            ctx = ctx, standard = pair.standard, vendor = pair.vendor,
            params = params, expectDataIn = false, skipStandard = skipStandard,
        )
    }
}
