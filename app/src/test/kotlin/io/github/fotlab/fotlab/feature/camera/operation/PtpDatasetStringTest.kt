package io.github.fotlab.fotlab.feature.camera.operation

import io.github.fotlab.fotlab.feature.camera.protocol.DeviceInfoDecoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Regression for the PTP counted-string length (PIMA 15740 §5.1.1).
 *
 * The UINT8 count is the number of UTF-16 code units *including* the
 * terminating 0x0000, so a field spans `count * 2` bytes. Reading only
 * `(count - 1) * 2` left the terminator in the buffer, and because the next
 * reader then saw a zero length the whole tail of the dataset shifted: empty
 * CaptureDate/ModificationDate, the date surfacing in Keywords, and an empty
 * or garbled Manufacturer/Model in DeviceInfo.
 */
class PtpDatasetStringTest {

    @Test
    fun objectInfoStringsKeepTheFollowingFieldsAligned() {
        val raw = objectInfoDataset(
            name = "IMG_0001.JPG",
            captured = "20261201T101112",
            modified = "20261202T121314",
            keywords = "",
            extendedSize = 5_000_000_000L,
        )

        val info = withUtc { ObjectInfoDecoder.decode(raw, handle = 42L) }

        assertEquals("IMG_0001.JPG", info.name)
        assertEquals(Instant.parse("2026-12-01T10:11:12Z").toEpochMilli(), info.capturedAt)
        assertEquals(Instant.parse("2026-12-02T12:13:14Z").toEpochMilli(), info.modifiedAt)
        // The 64-bit size suffix follows the four strings; a read that stalls one
        // unit early picks it up at the wrong offset and yields a garbage size.
        assertEquals(5_000_000_000L, info.sizeBytes)
    }

    @Test
    fun deviceInfoStringsSurviveAnEmptyVendorExtensionDescription() {
        val raw = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0102.toShort()) // StandardVersion (PTP 1.2)
            putInt(0)                  // VendorExtensionID
            putShort(0.toShort())      // VendorExtensionVersion
            putPtpString("")           // VendorExtensionDesc — empty, but still counted
            putShort(0.toShort())      // FunctionalMode
            putCodeArray(0x1001, 0x1002) // OperationsSupported
            putCodeArray()               // EventsSupported
            putCodeArray()               // DevicePropertiesSupported
            putCodeArray()               // CaptureFormats
            putCodeArray(0x3801)         // ImageFormats
            putPtpString("SONY")         // Manufacturer
            putPtpString("ILCE-7RM5")    // Model
        }.toByteArray()

        val identity = DeviceInfoDecoder.decode(raw)

        assertEquals("SONY", identity.manufacturer)
        assertEquals("ILCE-7RM5", identity.model)
    }

    // ── Fixtures ──────────────────────────────────────────────────────────

    /** PIMA 15740 §5.1.3 ObjectInfo dataset, LittleEndian, with the 64-bit size suffix. */
    private fun objectInfoDataset(
        name: String,
        captured: String,
        modified: String,
        keywords: String,
        extendedSize: Long,
    ): ByteArray = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN).apply {
        putInt(0x00010001)        // StorageID
        putShort(0x3801.toShort()) // ObjectFormatCode (EXIF/JPEG)
        putShort(0.toShort())      // ProtectionStatus
        putInt(-1)                 // ObjectSize: 0xFFFFFFFF → size lives in the suffix
        putShort(0.toShort())      // ThumbFormat
        putInt(0)                  // ThumbCompressedSize
        putInt(6000)               // ThumbPixWidth
        putInt(4000)               // ThumbPixHeight
        putInt(9504)               // ImagePixWidth
        putInt(6336)               // ImagePixHeight
        putInt(16)                 // ImageBitDepth
        putInt(0)                  // ParentObject
        putShort(0.toShort())      // AssociationType
        putInt(0)                  // AssociationDesc
        putInt(0)                  // SequenceNumber
        putPtpString(name)         // ObjectFileName
        putPtpString(captured)     // CaptureDate
        putPtpString(modified)     // ModificationDate
        putPtpString(keywords)     // Keywords
        putLong(extendedSize)      // ExtendedObjectSize (UINT64)
    }.toByteArray()

    private fun ByteBuffer.putPtpString(value: String) {
        put((value.length + 1).toByte()) // count includes the terminating 0x0000
        value.forEach { ch ->
            put(ch.code.toByte())
            put((ch.code ushr 8).toByte())
        }
        putShort(0.toShort())
    }

    private fun ByteBuffer.putCodeArray(vararg codes: Int) {
        putInt(codes.size)
        codes.forEach { putShort(it.toShort()) }
    }

    private fun ByteBuffer.toByteArray(): ByteArray {
        val out = ByteArray(position())
        rewind()
        get(out)
        return out
    }

    private fun <T> withUtc(block: () -> T): T {
        val original = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            return block()
        } finally {
            TimeZone.setDefault(original)
        }
    }
}