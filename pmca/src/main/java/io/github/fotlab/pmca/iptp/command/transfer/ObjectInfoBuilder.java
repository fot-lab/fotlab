package io.github.fotlab.pmca.iptp.command.transfer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;

import io.github.fotlab.pmca.dcim.DcimEntry;
import io.github.fotlab.pmca.dcim.DcimEntry.FileEntry;
import io.github.fotlab.pmca.dcim.DcimEntry.DirectoryEntry;
import io.github.fotlab.pmca.dcim.FileTypeMapper;
import io.github.fotlab.pmca.iptp.command.opcodes.PtpStd;
import io.github.fotlab.pmca.thumbnail.ThumbnailFacts;
import io.github.fotlab.pmca.util.LittleEndianDataOutputStream;

/**
 * Builds the binary payload for PTP dataset responses: ObjectInfo,
 * StorageInfo, DeviceInfo. Each method writes into a little-endian byte
 * array using {@link LittleEndianDataOutputStream}.
 *
 * <p>All layouts follow the PIMA 15740 dataset definitions: ObjectInfo and
 * StorageInfo (§5.x ObjectInfo / StorageInfo datasets) and DeviceInfo (§5.5).
 * Offsets and sizes are EXACT — any mistake here will cause the PTP client to
 * misdecode the whole dataset (classic symptom: ObjectInfo filename shows up as
 * raw numbers because some preceding field was misaligned).
 *
 * <p>Compatibility: Java 6.
 */
public final class ObjectInfoBuilder {

    private ObjectInfoBuilder() { /* non-instantiable */ }

    // ========================================================================
    // PIMA 15740 — ObjectInfo dataset (variable length)
    // ========================================================================
    // Offset  Size  Field                     Type
    //   0      4    StorageID                 UINT32
    //   4      2    ObjectFormat              UINT16
    //   6      2    ObjectProtectionStatus    UINT16 (0x0000 = normal)
    //   8      4    ObjectCompressedSize      UINT32 ← 4 bytes, 0xFFFFFFFF when
    //                                             the real size is 64-bit (then the
    //                                             UINT64 goes at the END, after the
    //                                             strings)
    //  12      2    ThumbFormat               UINT16 (0x0000 = none)
    //  14      4    ThumbCompressedSize       UINT32
    //  18      4    ThumbPixWidth             UINT32
    //  22      4    ThumbPixHeight            UINT32
    //  26      4    ImagePixWidth             UINT32
    //  30      4    ImagePixHeight            UINT32
    //  34      4    ImageBitDepth             UINT32 ← 4 bytes, not UINT16
    //  38      4    ParentObject              UINT32
    //  42      2    AssociationType           UINT16 (0x0001 = generic folder)
    //  44      4    AssociationDesc           UINT32 (reserved)
    //  48      4    SequenceNumber            UINT32 (0 for a plain folder listing)
    //  52      …    Filename                  string (UINT8 count + UTF-16LE, counted)
    //          …    CaptureDate               string ("YYYYMMDDThhmmss")
    //          …    ModificationDate          string
    //          …    Keywords                  string (empty: count 1 + 0x0000)
    //  tail    8?   ObjectCompressedSize64    UINT64, ONLY when offset 8 held 0xFFFFFFFF
    //
    // "string" in PTP is counted, not NUL-scan: one byte holding the number of
    // UTF-16 code units INCLUDING the terminator, then that many code units. The
    // dataset is variable length — nothing after offset 52 is padded, and there is
    // no "ObjectType" field at all. Writing a fixed 157-byte record (64-bit size
    // inline, UINT16 bit depth, an extra ObjectType word, padded NUL-terminated
    // strings) shifts every following field, so clients decode the filename as
    // digits and the object size as a thumbnail field.

    /** Size of the fixed part through SequenceNumber. */
    public static final int OBJECT_INFO_FIXED_SIZE = 52;
    /** Offset-8 sentinel meaning "the real size is in the trailing UINT64". */
    private static final long SIZE_32_MAX = 0xFFFFFFFFL;

    /**
     * Builds an ObjectInfo dataset for one DcimEntry.
     *
     * <p>{@code thumb} carries what the responder knows about this object's
     * printable thumbnail. Its values are written straight into offsets 12/14/18/22,
     * so the size the client reads here is the size {@code GetThumb} will actually
     * deliver — a mismatch makes the initiator under- or over-allocate.
     *
     * <p>Reporting {@code ThumbFormat = 0x0000} for an object that does own a
     * thumbnail is not a harmless "we are shy" signal: per PIMA 15740 §5.5.2 that
     * value means "non-image object", and per §10.4.8 the initiator decides whether
     * to issue {@code GetThumb} from this dataset. A zero here means the request is
     * never made. Hence a probed ARW or JPEG reports its real embedded thumbnail,
     * and only a genuinely thumbnail-less object reports 0.
     *
     * @param storageId       storage identifier (pmca uses 0x00010001)
     * @param parentHandle    handle of the parent directory (from PtpObjectCatalog)
     * @param thumb           probed thumbnail facts; null is treated as "none"
     * @param e               the file or directory to describe
     */
    public static byte[] buildObjectInfo(long storageId, int parentHandle,
                                         ThumbnailFacts thumb, DcimEntry e) {
        boolean dir = e.isDirectory();
        long size = dir ? 0L : ((FileEntry) e).size;
        boolean size64 = !dir && size > SIZE_32_MAX;
        // A folder never serves a thumbnail, whatever the probe said.
        boolean hasThumb = !dir && thumb != null && thumb.present && thumb.byteSize > 0;

        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        try {
            LittleEndianDataOutputStream w = new LittleEndianDataOutputStream(baos);
            w.writeLEUInt(storageId);                     // 0
            w.writeLEUShort(dir ? PtpStd.FORMAT_ASSOCIATION
                                : FileTypeMapper.objectFormatOf(e.name)); // 4
            w.writeLEUShort(0x0000);                      // 6 protection
            w.writeLEUInt(size64 ? SIZE_32_MAX : size);   // 8 UINT32
            w.writeLEUShort(hasThumb ? thumb.formatCode : 0x0000);     // 12 ThumbFormat
            w.writeLEUInt(hasThumb ? thumb.byteSize : 0L);             // 14 ThumbCompressedSize
            w.writeLEUInt(hasThumb && thumb.width > 0 ? thumb.width : 0L);   // 18 ThumbPixWidth
            w.writeLEUInt(hasThumb && thumb.height > 0 ? thumb.height : 0L); // 22 ThumbPixHeight
            w.writeLEUInt(0);                             // 26 ImagePixWidth — unknown
            w.writeLEUInt(0);                             // 30 ImagePixHeight
            w.writeLEUInt(0);                             // 34 ImageBitDepth — 0 = unknown
            w.writeLEUInt(parentHandle);                  // 38
            w.writeLEUShort(dir ? PtpStd.ASSOCIATION_TYPE_FOLDER
                                : PtpStd.ASSOCIATION_TYPE_NONE);      // 42 AssociationType
            w.writeLEUInt(0);                             // 44 AssociationDesc (reserved)
            w.writeLEUInt(0);                             // 48 SequenceNumber
            w.writePtpString(e.name);                       // 52 Filename
            String date = formatPtpDate(dir
                    ? System.currentTimeMillis()
                    : ((FileEntry) e).lastModified);
            w.writePtpString(date);                         // CaptureDate
            w.writePtpString(date);                         // ModificationDate
            w.writePtpString("");                           // Keywords
            if (size64) w.writeLELong(size);              // trailing 64-bit size
            w.flush();
        } catch (IOException shouldNotHappen) {
            throw new RuntimeException(shouldNotHappen);
        }
        return baos.toByteArray();
    }

    /**
     * PIMA 15740 date format: "YYYYMMDDThhmmss" — an ordinary PTP string
     * (UTF-16LE, 0x0000 terminated), not fixed-length ASCII.
     */
    private static final SimpleDateFormat DATE_FMT = new SimpleDateFormat("yyyyMMdd'T'HHmmss");

    private static String formatPtpDate(long epochMs) {
        return DATE_FMT.format(new Date(epochMs));
    }

    // ========================================================================
    // PIMA 15740 — StorageInfo dataset (variable length)
    // ========================================================================
    // Offset  Size  Field                  Type
    //   0      4    StorageID              UINT32
    //   4      2    StorageType            UINT16 (0x0002 = Removable RAM)
    //   6      2    FilesystemType         UINT16 (0x0002 = Generic hierarchical)
    //   8      2    AccessCapability       UINT16 (0x0001 = Read-Only)
    //  10      8    MaxCapacity            UINT64
    //  18      8    FreeSpaceInBytes       UINT64
    //  26      8    FreeSpaceInObjects     UINT64
    //  34      …    StorageDescription     string (UINT8 count + UTF-16LE)
    //          …    VolumeLabel            string
    //
    // The two trailing strings are counted PTP strings, so the dataset has no
    // fixed total size — padding them to 40 bytes puts the volume label inside
    // the description's padding instead of after it.

    /**
     * Size of the fixed part through FreeSpaceInImages.
     *
     * Per PIMA 15740:2000 §5.5.3 Table 10, StorageInfo starts with StorageType
     * (no StorageID prefix — that lives in GetStorageIDs / GetStorageInfo opcode
     * parameters, not in the dataset body). The last fixed field is
     * FreeSpaceInImages, a UINT32. Total = 2+2+2+8+8+4 = 26 bytes.
     */
    public static final int STORAGE_INFO_FIXED_SIZE = 26;

    public static byte[] buildStorageInfo(long storageId, long maxCapacity, long freeBytes) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(96);
        try {
            LittleEndianDataOutputStream w = new LittleEndianDataOutputStream(baos);
            w.writeLEUShort(0x0002);                          // 0 StorageType — Removable RAM
            w.writeLEUShort(0x0002);                          // 2 FilesystemType — Generic hierarchical
            w.writeLEUShort(0x0001);                          // 4 AccessCapability — Read-Only
            w.writeLELong(maxCapacity);                       // 6 MaxCapacity
            w.writeLELong(freeBytes);                         // 14 FreeSpaceInBytes
            w.writeLEInt(0xFFFFFFFF);                         // 22 FreeSpaceInImages — UINT32, unknown
            w.writePtpString("DCIM");                          // 26 StorageDescription
            w.writePtpString("DCIM");                          // … VolumeLabel
            w.flush();
        } catch (IOException shouldNotHappen) {
            throw new RuntimeException(shouldNotHappen);
        }
        return baos.toByteArray();
    }

    // ========================================================================
    // PIMA 15740 §5.5 — DeviceInfo dataset (variable length)
    // ========================================================================
    //
    // StandardVersion          UINT16  (0x0102 = PTP v1.2)
    // VendorExtensionID        UINT32  (0 = none)
    // VendorExtensionVersion   UINT16  (0)
    // VendorExtensionDesc      string  ← ORDINARY counted string, NOT a 64-byte
    //                                    fixed field: writing 64 bytes here shifts
    //                                    FunctionalMode and every array after it
    // FunctionalMode           UINT16  (0 = Standard)
    // OperationsSupported      UINT32 count + ×UINT16 opcodes
    // EventsSupported          UINT32 count + ×UINT16 (we support none)
    // DevicePropertiesSupported UINT32 count + ×UINT16 (we support none)
    // CaptureFormats           UINT32 count + ×UINT16 (0 = no capture, we're a bridge)
    // ImageFormats             UINT32 count + ×UINT16
    // Manufacturer             string
    // Model                    string
    // DeviceVersion            string
    // SerialNumber             string
    //
    // Every field is variable length: the array counts are UINT32 and all five
    // strings are ordinary PTP strings, so the dataset size depends on content.

    /**
     * Builds DeviceInfo. Every array field is a UINT32 element count followed by
     * that many UINT16 entries, and every string field — including
     * VendorExtensionDesc — is a counted PTP string (UINT8 count incl. the
     * terminator + UTF-16LE). No field has a fixed width.
     */
    public static byte[] buildDeviceInfo() {
        int[] ops = {
                PtpStd.GET_DEVICE_INFO, PtpStd.OPEN_SESSION, PtpStd.CLOSE_SESSION,
                PtpStd.GET_STORAGE_IDS, PtpStd.GET_STORAGE_INFO,
                PtpStd.GET_NUM_OBJECTS, PtpStd.GET_OBJECT_HANDLES,
                PtpStd.GET_OBJECT_INFO, PtpStd.GET_OBJECT,
                PtpStd.GET_PARTIAL_OBJECT, PtpStd.GET_THUMB,
        };
        int[] formats = {
                PtpStd.FORMAT_UNDEFINED, PtpStd.FORMAT_JPEG, PtpStd.FORMAT_PNG,
                PtpStd.FORMAT_TIFF, PtpStd.FORMAT_BMP, PtpStd.FORMAT_GIF,
                PtpStd.FORMAT_HEIF, PtpStd.FORMAT_DNG, PtpStd.FORMAT_SONY_ARW,
        };

        ByteArrayOutputStream baos = new ByteArrayOutputStream(512);
        try {
            LittleEndianDataOutputStream w = new LittleEndianDataOutputStream(baos);

            w.writeLEUShort(0x0102);                          // StandardVersion PTP v1.2
            w.writeLEUInt(0);                                  // VendorExtensionID
            w.writeLEUShort(0);                                // VendorExtensionVersion
            w.writePtpString("");                              // VendorExtensionDesc (empty, counted)
            w.writeLEUShort(0);                                // FunctionalMode

            // The five following fields are UINT16-array data types: a UINT32 element
            // count, then that many UINT16 values (PIMA 15740 AINT16/UINT16).
            // A UINT16 count here shifts every later field by two bytes.
            // OperationsSupported
            w.writeLEUInt(ops.length);
            for (int op : ops) w.writeLEUShort(op);

            // EventsSupported (none — pmca doesn't push)
            w.writeLEUInt(0);

            // DevicePropertiesSupported (none — RO bridge, no device property model)
            w.writeLEUInt(0);

            // CaptureFormats (none — we don't capture, we bridge DCIM)
            w.writeLEUInt(0);

            // ImageFormats
            w.writeLEUInt(formats.length);
            for (int f : formats) w.writeLEUShort(f);

            // String fields — PTP strings: UINT8 count (incl. terminator) + UTF-16LE
            w.writePtpString("FotLab");                          // Manufacturer
            w.writePtpString("PMCA Bridge");                      // Model
            w.writePtpString("0.1.0");                            // DeviceVersion
            w.writePtpString("IOGitHubFotlabPMCA");               // SerialNumber

            w.flush();
        } catch (IOException shouldNotHappen) {
            throw new RuntimeException(shouldNotHappen);
        }
        return baos.toByteArray();
    }

    // ========================================================================
    // Helper: ObjectHandles list payload — UINT32 count + count × UINT32 handles
    // ========================================================================

    public static byte[] buildObjectHandlesList(java.util.List<Integer> handles) {
        int count = handles.size();
        ByteArrayOutputStream baos = new ByteArrayOutputStream(4 + count * 4);
        try {
            LittleEndianDataOutputStream w = new LittleEndianDataOutputStream(baos);
            w.writeLEUInt(count);
            for (Integer h : handles) w.writeLEUInt(h.intValue());
            w.flush();
        } catch (IOException shouldNotHappen) {
            throw new RuntimeException(shouldNotHappen);
        }
        return baos.toByteArray();
    }
}
