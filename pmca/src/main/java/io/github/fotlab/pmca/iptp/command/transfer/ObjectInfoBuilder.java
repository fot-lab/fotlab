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
import io.github.fotlab.pmca.util.LittleEndianDataOutputStream;

/**
 * Builds the binary payload for PTP dataset responses: ObjectInfo,
 * StorageInfo, DeviceInfo. Each method writes into a little-endian byte
 * array using {@link LittleEndianDataOutputStream}.
 *
 * <p>All layouts come from PIMA 15740 §5.1.4 (ObjectInfo), §5.1.5
 * (StorageInfo), and §5.1.2 (DeviceInfo). Offsets and sizes are EXACT — any
 * mistake here will cause the PTP client to misdecode the whole dataset
 * (classic symptom: ObjectInfo filename shows up as raw numbers because
 * some preceding UINT64 was misaligned).
 *
 * <p>Compatibility: Java 6.
 */
public final class ObjectInfoBuilder {

    private ObjectInfoBuilder() { /* non-instantiable */ }

    // ========================================================================
    // PIMA 15740 §5.1.4 — ObjectInfo dataset (exactly 157 bytes)
    // ========================================================================
    // Offset  Size  Field                   Type
    //   0      4    StorageID               UINT32
    //   4      2    ObjectFormat            UINT16
    //   6      2    ObjectProtectionStatus  UINT16 (0x0000 = normal)
    //   8      8    ObjectSize               UINT64   ← NOTE: UINT64, NOT UINT32
    //  16      2    ThumbFormat             UINT16 (0x0000 = none)
    //  18      4    ThumbCompressedSize     UINT32
    //  22      4    ThumbWidth              UINT32
    //  26      4    ThumbHeight             UINT32
    //  30      4    ImageWidth              UINT32
    //  34      4    ImageHeight             UINT32
    //  38      2    ImageBitDepth           UINT16 (8, 10, 12, 14, etc.)
    //  40      4    ParentObjectHandle      UINT32
    //  44      2    ObjectType              UINT16 (0x3001=dir, 0x0000=file)
    //  46     55    ObjectFileName          UTF-16LE + null, 55 bytes fixed
    // 101     15    CaptureDate             ASCII "YYYYMMDDTHHMMSS" + null, 15 bytes
    // 116     15    ModificationDate        same ASCII format + null, 15 bytes
    // 131     26    Keywords                UTF-16LE + null, 26 bytes fixed
    //
    // TOTAL = 157 bytes

    public static final int OBJECT_INFO_SIZE = 157;

    /**
     * Builds an ObjectInfo dataset for one DcimEntry.
     *
     * @param storageId       storage identifier (pmca uses 0x00010001)
     * @param parentHandle    handle of the parent directory (obtained from PtpObjectCatalog)
     * @param e               the file or directory to describe
     */
    public static byte[] buildObjectInfo(long storageId, int parentHandle, DcimEntry e) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(OBJECT_INFO_SIZE);
        try {
            LittleEndianDataOutputStream w = new LittleEndianDataOutputStream(baos);
            w.writeLEUInt(storageId);                // 0
            w.writeLEUShort(FileTypeMapper.objectFormatOf(e.name)); // 4
            w.writeLEUShort(0x0000);                 // 6 protection
            w.writeLELong(e.isDirectory() ? 0 : ((FileEntry) e).size); // 8 UINT64!
            w.writeLEUShort(0x0000);                 // 16 ThumbFormat = none
            w.writeLEUInt(0);                        // 18 ThumbCompressedSize
            w.writeLEUInt(0);                        // 22 ThumbWidth
            w.writeLEUInt(0);                        // 26 ThumbHeight
            w.writeLEUInt(0);                        // 30 ImageWidth — unknown
            w.writeLEUInt(0);                        // 34 ImageHeight
            w.writeLEUShort(8);                      // 38 ImageBitDepth (default 8; RAW could have 10/12)
            w.writeLEUInt(parentHandle);             // 40
            w.writeLEUShort(e.isDirectory()         // 44 ObjectType
                    ? PtpStd.OBJECT_TYPE_ASSOCIATION
                    : PtpStd.OBJECT_TYPE_UNDEFINED);
            w.writeUtf16leFixed(e.name, 55);         // 46 ObjectFileName — UTF-16LE!
            // CaptureDate + ModificationDate — 15 bytes ASCII, NOT UTF-16LE!
            String date = formatAsciiDate(e.isDirectory()
                    ? System.currentTimeMillis()
                    : ((FileEntry) e).lastModified);
            w.writeAsciiFixed(date, 15);             // 101
            w.writeAsciiFixed(date, 15);             // 116
            w.writeUtf16leFixed("", 26);             // 131 Keywords (empty)
            w.flush();
        } catch (IOException shouldNotHappen) {
            throw new RuntimeException(shouldNotHappen);
        }
        return baos.toByteArray();
    }

    /** PIMA 15740 §14 date format: "YYYYMMDDTHHMMSS" as ASCII (14 chars) + 1 null byte. */
    private static final SimpleDateFormat DATE_FMT = new SimpleDateFormat("yyyyMMdd'T'HHmmss");

    private static String formatAsciiDate(long epochMs) {
        return DATE_FMT.format(new Date(epochMs));
    }

    // ========================================================================
    // PIMA 15740 §5.1.5 — StorageInfo dataset (exactly 214 bytes)
    // ========================================================================
    // Offset  Size  Field                  Type
    //   0      4    StorageID              UINT32
    //   4      2    StorageType            UINT16 (0x0002 = Removable)
    //   6      2    FilesystemType         UINT16 (0x0001 = Hierarchical)
    //   8      2    AccessCapability       UINT16 (0x0001 = ReadOnly)
    //  10      8    MaxCapacity            UINT64
    //  18      8    FreeSpaceInBytes       UINT64
    //  26      8    FreeSpaceInObjects     UINT64
    //  34     40    StorageDescription     UTF-16LE + null, 40 bytes
    //  74     40    VolumeLabel            UTF-16LE + null, 40 bytes
    //
    // TOTAL = 214 bytes

    public static byte[] buildStorageInfo(long storageId, long maxCapacity, long freeBytes) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(214);
        try {
            LittleEndianDataOutputStream w = new LittleEndianDataOutputStream(baos);
            w.writeLEUInt(storageId);                         // 0
            w.writeLEUShort(0x0002);                          // 4 Removable
            w.writeLEUShort(0x0001);                          // 6 Hierarchical
            w.writeLEUShort(0x0001);                          // 8 ReadOnly
            w.writeLELong(maxCapacity);                       // 10
            w.writeLELong(freeBytes);                         // 18
            w.writeLELong(0xFFFFFFFFFFFFFFFFL);               // 26 unknown
            w.writeUtf16leFixed("FotLab DCIM", 40);           // 34
            w.writeUtf16leFixed("FotLabSD", 40);              // 74
            w.flush();
        } catch (IOException shouldNotHappen) {
            throw new RuntimeException(shouldNotHappen);
        }
        return baos.toByteArray();
    }

    // ========================================================================
    // PIMA 15740 §5.1.2 — DeviceInfo dataset (variable length)
    // ========================================================================
    //
    // StandardVersion          UINT16  (0x0102 = PTP v1.2)
    // VendorExtensionID         UINT32  (0 = none)
    // VendorExtensionVersion    UINT16  (0)
    // VendorExtensionDesc       64 bytes UTF-16LE + null
    // FunctionalMode           UINT16  (0 = Standard)
    // OperationsSupported      UINT16 count + ×UINT16 opcodes
    // EventsSupported          UINT16 count + ×UINT16 (we support none)
    // DevicePropertiesSupported UINT16 count + ×UINT16 (we support none)
    // CaptureFormats           UINT16 count + ×UINT16 (0 = no capture, we're a bridge)
    // ImageFormats             UINT16 count + ×UINT16
    // Manufacturer             40 bytes UTF-16LE + null
    // Model                    40 bytes UTF-16LE + null
    // DeviceVersion            ... UTF-16LE + null
    // SerialNumber             40 bytes UTF-16LE + null

    /**
     * Builds DeviceInfo. Count fields are encoded as UINT16 immediately
     * followed by that many UINT16 entries — same PIMA convention used for
     * OperationsSupported. String fields are padded/truncated to their fixed
     * sizes with UTF-16LE null termination.
     */
    public static byte[] buildDeviceInfo() {
        int[] ops = {
                PtpStd.GET_DEVICE_INFO, PtpStd.OPEN_SESSION, PtpStd.CLOSE_SESSION,
                PtpStd.GET_STORAGE_IDS, PtpStd.GET_STORAGE_INFO,
                PtpStd.GET_NUM_OBJECTS, PtpStd.GET_OBJECT_HANDLES,
                PtpStd.GET_OBJECT_INFO, PtpStd.GET_OBJECT,
                PtpStd.GET_PARTIAL_OBJECT,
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
            for (int i = 0; i < 32; i++) w.writeLEUShort(0);   // VendorExtensionDesc (64 bytes, zeroed)
            w.writeLEUShort(0);                                // FunctionalMode

            // OperationsSupported
            w.writeLEUShort(ops.length);
            for (int op : ops) w.writeLEUShort(op);

            // EventsSupported (none — pmca doesn't push)
            w.writeLEUShort(0);

            // DevicePropertiesSupported (none — RO bridge, no device property model)
            w.writeLEUShort(0);

            // CaptureFormats (none — we don't capture, we bridge DCIM)
            w.writeLEUShort(0);

            // ImageFormats
            w.writeLEUShort(formats.length);
            for (int f : formats) w.writeLEUShort(f);

            // String fields
            w.writeUtf16leFixed("FotLab", 40);                 // Manufacturer
            w.writeUtf16leFixed("PMCA Bridge", 40);            // Model
            w.writeUtf16leFixed("0.1.0", 32);                  // DeviceVersion (no fixed size, keep ~64 bytes)
            w.writeUtf16leFixed("IOGitHubFotlabPMCA", 40);    // SerialNumber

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
