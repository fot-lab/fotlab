package io.github.fotlab.fotlab.feature.camera.action

import io.github.fotlab.fotlab.feature.camera.model.PtpFormats
import io.github.fotlab.fotlab.feature.camera.model.PtpObjectInfo
import io.github.fotlab.fotlab.feature.camera.model.toPtpInt
import io.github.fotlab.fotlab.feature.camera.protocol.opcode.PtpNikon
import io.github.fotlab.fotlab.feature.camera.protocol.opcode.PtpStd
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Per-object metadata — format, size, name, parent, thumbnail size.
 *
 * HTTP paths have no separate object info call; everything is bundled in
 * the list response. The [SonyHttpContentAdapter] already fills the
 * [ObjectUrlCache] with all the information we need during [ListObjectsAction].
 */
object ObjectInfoAction {

    suspend fun execute(ctx: CameraActionContext, handle: Long): PtpObjectInfo = when {
        ctx.path.isDlna || ctx.path.isHttp -> cachedOrSynthetic(ctx, handle)
        ctx.path.isPtp  -> executePtp(ctx, handle)
        else -> error("Unknown TransportPath: ${ctx.path}")
    }

    /**
     * HTTP/DLNA advertise all metadata inline with the list response. Use the
     * cached copy when available (the normal UI flow); a synthetic fallback
     * keeps queued transfers from failing outright before the list is refreshed.
     */
    private fun cachedOrSynthetic(ctx: CameraActionContext, handle: Long): PtpObjectInfo =
        ctx.cachedObjectInfo(handle) ?: PtpObjectInfo(
            handle = handle,
            format = PtpFormats.JPEG,
            sizeBytes = 0L,
        )

    private suspend fun executePtp(ctx: CameraActionContext, handle: Long): PtpObjectInfo {
        val pair = Opcodes.objectInfo(ctx)
        val skipStandard = ctx.path.isVendorSegment && pair.standard == null

        val result = PtpExecutor.executeNoRetry(
            ctx = ctx, standard = pair.standard, vendor = pair.vendor,
            params = intArrayOf(handle.toPtpInt()), expectDataIn = true, skipStandard = skipStandard,
        )

        var info = decodeObjectInfo(result.data, handle)

        // 64-bit size repair — Nikon LARGE_OBJECT_LENGTH (0x9421) only
        if (info.sizeBytes == PtpStd.SIZE_32_SENTINEL && ctx.path == TransportPath.PTP_USB_NIKON_0X90XX) {
            val extended = PtpExecutor.executeNoRetry(
                ctx = ctx, standard = null, vendor = PtpNikon.LARGE_OBJECT_LENGTH,
                params = intArrayOf(handle.toPtpInt()), expectDataIn = true,
            )
            val raw = extended.data
            if (raw != null && raw.size >= 8) {
                info = info.copy(sizeBytes = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).long)
            }
        }
        return info
    }

    private fun decodeObjectInfo(raw: ByteArray?, handle: Long): PtpObjectInfo {
        // PIMA 15740 §5.1.3 ObjectInfo dataset — fixed part is 42 bytes through ParentObject,
        // then optionally 10 bytes for association fields (type + descriptor + sequence),
        // then four PTP-counted UTF-16LE strings (name, captured, modified, keywords),
        // optionally followed by an 8-byte ExtendedObjectSize (UINT64) suffix (v1.11).
        if (raw == null || raw.size < 42) return PtpObjectInfo(handle = handle)
        return try {
            val buffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            val storageId = buffer.u32()                  // 0: StorageID
            val format = buffer.u16().toLong()             // 4: ObjectFormatCode
            val protection = buffer.u16()                  // 6: ProtectionStatus
            var size = buffer.u32()                        // 8: ObjectSize
            val thumbFormat = buffer.u16().toLong()        // 12: ThumbFormat
            val thumbBytes = buffer.u32()                  // 14: ThumbSize
            buffer.u32()                                   // 18: ThumbPixelWidth
            buffer.u32()                                   // 22: ThumbPixelHeight
            val pixelWidth = buffer.u32()                  // 26: ImagePixelWidth
            val pixelHeight = buffer.u32()                 // 30: ImagePixelHeight
            buffer.u32()                                   // 34: ImageBitDepth
            val parent = buffer.u32()                      // 38: ParentObject
            if (buffer.remaining() >= 10) {
                buffer.u16()                               // 42: AssociationType
                buffer.u32()                               // 44: AssociationDescriptor
                buffer.u32()                               // 48: SequenceNumber
            }
            val name = readPtpString(buffer)               // 52+: ObjectFileName
            val captured = readPtpString(buffer)           // CaptureDate
            val modified = readPtpString(buffer)            // ModificationDate
            readPtpString(buffer)                           // Keywords
            if (size == PtpStd.SIZE_32_SENTINEL && buffer.remaining() >= 8) {
                size = buffer.long
            }
            PtpObjectInfo(
                handle = handle, storageId = storageId,
                format = format, protectionStatus = protection,
                sizeBytes = size, thumbFormat = thumbFormat, thumbBytes = thumbBytes,
                pixelWidth = pixelWidth, pixelHeight = pixelHeight, parent = parent,
                name = name, capturedAt = parsePtpDate(captured), modifiedAt = parsePtpDate(modified),
            )
        } catch (_: RuntimeException) { PtpObjectInfo(handle = handle) }
    }

    private fun parsePtpDate(s: String): Long = runCatching {
        java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")
            .parse(s).let { java.time.Instant.from(it).toEpochMilli() }
    }.getOrDefault(0L)

    private fun readPtpString(buffer: ByteBuffer): String {
        if (!buffer.hasRemaining()) return ""
        val units = buffer.get().toInt() and 0xFF
        if (units == 0) return ""
        // PIMA 15740: the UINT8 count includes the terminating 0x0000 and each
        // unit occupies two bytes, so the field spans units * 2 bytes. The whole
        // field must be consumed or CaptureDate/ModificationDate are read early.
        if (buffer.remaining() < units * 2) return ""
        val bytes = ByteArray(units * 2)
        buffer.get(bytes)
        return String(bytes, 0, (units - 1) * 2, java.nio.charset.StandardCharsets.UTF_16LE)
    }

    private fun ByteBuffer.u16(): Int = short.toInt() and 0xFFFF
    private fun ByteBuffer.u32(): Long = int.toLong() and 0xFFFFFFFFL
}
