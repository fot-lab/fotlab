package io.github.fotlab.pmca.iptp.command.opcodes;

/**
 * PIMA 15740 PTP standard opcode constants + response codes + CIPA DC-X005
 * PTP/IP packet type constants.
 *
 * <p>All values are authoritative references from the standards documents.
 * Vendor opcodes (Sony 0x92xx, Canon 0x91xx, Nikon 0x90xx, Fuji 0xD2xx) are
 * intentionally NOT listed here — pmca is a PTP 15740 STANDARD-ONLY server
 * that returns {@link #OPERATION_NOT_SUPPORTED} for any vendor opcode.
 *
 * <p>Compatibility: Java 6. This class is a static constants bag; all fields
 * are {@code public static final int}.
 */
public final class PtpStd {

    private PtpStd() { /* non-instantiable */ }

    // ========================================================================
    // CIPA DC-X005 — PTP/IP Packet Type (8-byte header, offset +4)
    // ========================================================================

    public static final int INIT_COMMAND_REQUEST = 0x00000001;
    public static final int INIT_COMMAND_ACK    = 0x00000002;
    public static final int INIT_EVENT_REQUEST  = 0x00000003;
    public static final int INIT_EVENT_ACK      = 0x00000004;
    public static final int INIT_FAIL           = 0x00000005;

    /**
     * CIPA DC-X005 §3 — binary protocol version 1.0: major number in the high
     * 16 bits, minor in the low 16 bits, so the whole UINT32 is 0x00010000.
     * Both Init Command Request and Init Command Ack carry it as a UINT32.
     */
    public static final int PTP_IP_BINARY_PROTOCOL_VERSION = 0x00010000;

    /** INIT_FAIL reason — the responder refuses this initiator (§2.3.5). */
    public static final int INIT_FAIL_REJECTED_INITIATOR = 0x00000001;
    /** INIT_FAIL reason — no resources left for another connection (§2.3.5). */
    public static final int INIT_FAIL_BUSY              = 0x00000002;
    /** INIT_FAIL reason — anything else (§2.3.5). */
    public static final int INIT_FAIL_UNSPECIFIED       = 0x00000003;

    /** Client → Server PTP command packet. */
    public static final int COMMAND_REQUEST     = 0x00000006;
    /** Server → Client PTP response packet. */
    public static final int COMMAND_RESPONSE    = 0x00000007;
    /** Server → Client event (pmca doesn't push events, but type must be known). */
    public static final int EVENT               = 0x00000008;

    /**
     * Data-phase start (Start Data Packet) — declares the total byte count that
     * follows. CIPA DC-X005 §2.3.9 numbers it {@code 0x00000009}; the earlier
     * 0x100/0x101/0x102 values were wrong and made standard initiators skip
     * every data packet we sent.
     */
    public static final int START_DATA          = 0x00000009;
    /** Data-phase chunk (Data Packet, CIPA DC-X005 §2.3.10 = 0x0000000A). */
    public static final int DATA                = 0x0000000A;
    /** Data-phase end (End Data Packet, CIPA DC-X005 §2.3.11 = 0x0000000C). */
    public static final int END_DATA            = 0x0000000C;
    /** Client → Server cancel current transaction (CIPA DC-X005 §2.3.12). */
    public static final int CANCEL              = 0x0000000B;
    /** Session-level liveness probe (CIPA DC-X005 §2.3.13). */
    public static final int PROBE_REQUEST       = 0x0000000D;
    /** Answer to {@link #PROBE_REQUEST} (CIPA DC-X005 §2.3.14). */
    public static final int PROBE_RESPONSE      = 0x0000000E;

    // ========================================================================
    // CIPA DC-X005 §2.3.6 — DataPhaseInfo values (UINT32 after the header)
    // ========================================================================

    /**
     * No data phase, or a data-IN phase (responder → initiator). DC-X005 §2.3.6
     * folds both cases into one value: the initiator does not know whether the
     * responder will answer with data plus a response, or with a response only.
     */
    public static final int DATA_PHASE_IN_OR_NONE = 0x00000001;
    /** Data-OUT phase: the initiator follows the request with a Start Data packet. */
    public static final int DATA_PHASE_OUT        = 0x00000002;

    // ========================================================================
    // PIMA 15740 §10 — Standard PTP Operation Codes
    // ========================================================================

    /** Returns device capabilities — always the first command a client sends. */
    public static final int GET_DEVICE_INFO          = 0x1001;
    /** Opens a session; client sends sessionId hint, server allocates own id. */
    public static final int OPEN_SESSION             = 0x1002;
    /** Closes the session — pmca only supports one session, next OpenSession overrides. */
    public static final int CLOSE_SESSION            = 0x1003;
    /** Lists available storage IDs — pmca returns exactly one (0x00010001). */
    public static final int GET_STORAGE_IDS           = 0x1004;
    /** Detailed info about one storage (type, capacity, free space). */
    public static final int GET_STORAGE_INFO          = 0x1005;
    /** Count of objects matching (storageId, formatCode, parentHandle). */
    public static final int GET_NUM_OBJECTS           = 0x1006;
    /** Array of ObjectHandles matching filter. */
    public static final int GET_OBJECT_HANDLES        = 0x1007;
    /** ObjectInfo dataset for one handle (52-byte fixed part + 4 counted strings). */
    public static final int GET_OBJECT_INFO           = 0x1008;
    /** Stream a file (START_DATA → DATA* → END_DATA → RESPONSE). */
    public static final int GET_OBJECT                = 0x1009;
    /** Thumbnail of one object — the embedded JPEG of an ARW, or the Exif 1st-IFD
     *  thumbnail of a JPEG; 0x2005 when the file carries neither. */
    public static final int GET_THUMB                 = 0x100A;
    /** Delete one object — pmca is RO-ONLY, returns NOT_SUPPORTED. */
    public static final int DELETE_OBJECT             = 0x100B;
    /** SendObjectInfo — client-to-server data phase, we don't support. */
    public static final int SEND_OBJECT_INFO          = 0x100C;
    /** SendObject — client-to-server data phase, we don't support. */
    public static final int SEND_OBJECT               = 0x100D;
    /** Format storage — not supported (PIMA 15740 §10.5.15 = 0x100F). */
    public static final int FORMAT_STORE              = 0x100F;
    /** Reset device — not supported. */
    public static final int RESET_DEVICE              = 0x1010;
    /** Copy object on device — not supported (PIMA 15740 §10.5.25 = 0x101A). */
    public static final int COPY_OBJECT               = 0x101A;
    /** Partial read — same as GetObject but with offset + max bytes. */
    public static final int GET_PARTIAL_OBJECT        = 0x101B;

    // ========================================================================
    // PIMA 15740 §12 — Standard Response Codes
    // (values verified against the standard table; every entry here carries the
    //  number the standard assigns it, no local renumbering)
    // ========================================================================

    public static final int OK                        = 0x2001;
    public static final int GENERAL_ERROR             = 0x2002;
    /** Client tried to operate before OpenSession or after CloseSession. */
    public static final int SESSION_NOT_OPEN          = 0x2003;
    public static final int INVALID_TRANSACTION_ID     = 0x2004;
    /** Standard opcode not implemented. All vendor opcodes hit this. */
    public static final int OPERATION_NOT_SUPPORTED   = 0x2005;
    /** Client sent wrong parameter count / type for an opcode. */
    public static final int PARAMETER_NOT_SUPPORTED   = 0x2006;
    /** Data phase ended before the declared size arrived. */
    public static final int INCOMPLETE_TRANSFER       = 0x2007;
    /** StorageID does not exist on this responder (0x2008 — NOT 0x200C). */
    public static final int INVALID_STORAGE_ID        = 0x2008;
    /** ObjectHandle does not exist in catalog. */
    public static final int INVALID_OBJECT_HANDLE     = 0x2009;
    public static final int INVALID_OBJECT_FORMAT_CODE = 0x200B;
    /** Storage not present (e.g. DCIM mount failed). */
    public static final int STORE_NOT_AVAILABLE       = 0x2013;
    /** Device is busy with another operation (single-transaction gate). */
    public static final int DEVICE_BUSY               = 0x2019;
    /** A parameter value is outside its valid range (e.g. offset past EOF). */
    public static final int INVALID_PARAMETER         = 0x201D;
    /** A session is already open on this responder (PIMA 15740). */
    public static final int SESSION_ALREADY_OPEN      = 0x201E;
    public static final int TRANSACTION_CANCELLED     = 0x201F;

    // ========================================================================
    // Special ObjectHandle values (PIMA 15740 §5.2.3 / §10.4.7)
    // ========================================================================

    /** Requests root-level objects (files + top-level dirs, flat list). */
    public static final long PARENT_ROOT = 0xFFFFFFFFL; // -1 as UINT32
    /** Requests ALL objects recursively (whole tree flattened). */
    public static final long PARENT_ALL  = 0x00000000L;

    // ========================================================================
    // AssociationType values (PIMA 15740 §5.1.4 ObjectInfo)
    // ========================================================================
    // ObjectInfo has no "ObjectType" field: a folder is identified by its
    // ObjectFormat (0x3001) plus a non-zero AssociationType.

    /** Not an association. */
    public static final int ASSOCIATION_TYPE_NONE     = 0x0000;
    /** Generic folder — the only association type pmca reports. */
    public static final int ASSOCIATION_TYPE_FOLDER   = 0x0001;

    // ========================================================================
    // ObjectFormat — known codes (PIMA 15740 Appendix D)
    // ================================================================

    public static final int FORMAT_UNDEFINED           = 0x3000;
    public static final int FORMAT_ASSOCIATION         = 0x3001; // directory

    // Video (PIMA 15740 §6.3)
    public static final int FORMAT_AVI                 = 0x300A;
    public static final int FORMAT_MPEG                = 0x300B;
    public static final int FORMAT_QUICKTIME           = 0x300D;

    // Standard images (PIMA 15740 §6.3)
    public static final int FORMAT_JPEG                = 0x3801;
    public static final int FORMAT_TIFF_EP             = 0x3802; // TIFF/EP container
    /** BMP is 0x3804; 0x3806 is a reserved code, not BMP. */
    public static final int FORMAT_BMP                 = 0x3804;
    public static final int FORMAT_GIF                 = 0x3807;
    /** PNG is 0x380B, NOT 0x3802 (that's TIFF/EP). */
    public static final int FORMAT_PNG                 = 0x380B;
    /** TIFF is 0x380D; 0x3804 is BMP. */
    public static final int FORMAT_TIFF                = 0x380D;
    public static final int FORMAT_JPEG2000            = 0x380F;
    public static final int FORMAT_JPEG2000_PART2      = 0x3810;
    /** DNG — added after 15740:2000 (§6.3 extension, 0x3811). */
    public static final int FORMAT_DNG                 = 0x3811;
    /** HEIF/HEIC — added after 15740:2000 (§6.3 extension, 0x3812). */
    public static final int FORMAT_HEIF                = 0x3812;

    // Vendor range (bit 15 = 0x8000 set). We know ONE value from real devices.
    /** Sony ARW RAW — verified against fotlab client and real ILCE-7 hardware. */
    public static final int FORMAT_SONY_ARW            = 0xB100;
}
