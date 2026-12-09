package io.github.fotlab.pmca.thumbnail;

/**
 * One thumbnail extraction attempt's outcome.
 *
 * <p>Immutable value object. {@link #status} tells the PTP layer what to answer:
 * every non-{@link #OK} status maps to {@code OPERATION_NOT_SUPPORTED (0x2005)}.
 * The distinction between the failure statuses exists only so the SystemLog can
 * say WHY — a client never sees anything but 0x2005.
 */
public final class ThumbnailResult {

    /** A JPEG payload is available; {@link #jpeg} is non-null. */
    public static final int OK = 0;
    // 1 was UNSUPPORTED_JPEG, retired 2026-12-09 when JPEG objects began being
    // served from their own Exif thumbnail. The value is deliberately not reused.
    /** Not a format this module handles at all (PNG/TIFF/DNG/MP4/…). */
    public static final int UNSUPPORTED_FORMAT = 2;
    /**
     * A served container (ARW/SR2, or JPEG) that yielded no usable thumbnail:
     * neither the standard IFD nor the MakerNote had one, or — for JPEG — the file
     * has no Exif APP1 with a 1st IFD.
     */
    public static final int NO_THUMBNAIL = 3;
    /** The file could not be read / is not a TIFF container. */
    public static final int IO_ERROR = 4;

    /** Thumbnail pointer came from the full ladder's IFD0/IFD1 scan. */
    public static final String SOURCE_IFD = "ifd";
    /**
     * Thumbnail came straight from the IFD1 DCF fast path — IFD0 entries and the
     * MakerNote stage were never read. Distinct from {@link #SOURCE_IFD} so callers
     * can log or short-circuit differently.
     */
    public static final String SOURCE_IFD1 = "ifd1";
    /** Thumbnail pointer came from Sony MakerNote 0xB028 / 0x0088+0x0089. */
    public static final String SOURCE_MAKERNOTE = "makernote";

    public final int status;
    /** JPEG bytes, or null when {@link #status} != {@link #OK}. */
    public final byte[] jpeg;
    /** Pixel width from the JPEG SOF segment; 0 when unknown. */
    public final int width;
    /** Pixel height from the JPEG SOF segment; 0 when unknown. */
    public final int height;
    /** True when {@link #width}/{@link #height} were actually read from a SOF segment. */
    public final boolean dimsFromSof;
    /** {@link #SOURCE_IFD}, {@link #SOURCE_IFD1} or {@link #SOURCE_MAKERNOTE}; null on failure. */
    public final String source;
    /** Human-readable location ("IFD0"/"IFD1"/"MakerNote/0xB028") or failure reason. */
    public final String detail;

    private ThumbnailResult(int status, byte[] jpeg, int width, int height,
                            boolean dimsFromSof, String source, String detail) {
        this.status = status;
        this.jpeg = jpeg;
        this.width = width;
        this.height = height;
        this.dimsFromSof = dimsFromSof;
        this.source = source;
        this.detail = detail;
    }

    public static ThumbnailResult ok(byte[] jpeg, int width, int height,
                                     boolean dimsFromSof, String source, String detail) {
        return new ThumbnailResult(OK, jpeg, width, height, dimsFromSof, source, detail);
    }

    public static ThumbnailResult fail(int status, String detail) {
        return new ThumbnailResult(status, null, 0, 0, false, null, detail);
    }

    public boolean isOk() { return status == OK && jpeg != null && jpeg.length > 0; }

    /** Longest side, or 0 when unknown. */
    public int longEdge() { return Math.max(width, height); }

    public int size() { return jpeg == null ? 0 : jpeg.length; }
}