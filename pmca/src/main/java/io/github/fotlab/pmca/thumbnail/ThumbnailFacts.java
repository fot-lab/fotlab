package io.github.fotlab.pmca.thumbnail;

/**
 * What {@code GetObjectInfo} may say about an object's thumbnail, without
 * carrying the bytes.
 *
 * <p>PIMA 15740 §5.5.2 gives {@code ThumbFormat} and {@code ThumbCompressedSize}
 * a meaning, not just a slot: both "should only be 0x00000000 for the case of
 * non-image objects", because "in order for an object to be referred to as an
 * image, it must be able to produce a thumbnail as the response to a request".
 * An image object that reports zero here tells a conformant initiator that no
 * thumbnail exists, and §10.4.8 makes that dataset the input for deciding
 * whether to issue {@code GetThumb} at all. So a responder that owns a usable
 * thumbnail but reports 0 simply never gets asked.
 *
 * <p>{@code ThumbPixWidth}/{@code ThumbPixHeight} are explicitly optional in the
 * same clause ("If this field is not supported ... the value 0x00000000 shall be
 * used"), so {@code width}/{@code height} may legitimately stay 0 while a
 * thumbnail is present — that happens when the JPEG's SOF could not be parsed.
 */
public final class ThumbnailFacts {

    /** PTP ObjectFormatCode for a JPEG stream (PIMA 15740 Appendix D, 0x3801). */
    public static final int PTP_FORMAT_JPEG = 0x3801;

    /** The "no printable thumbnail" answer — used for folders, other formats, unknowns. */
    public static final ThumbnailFacts NONE =
            new ThumbnailFacts(false, 0, 0, 0, 0, "none");

    /** Thumbnail ObjectFormatCode (PTP), 0 when {@link #present} is false. */
    public final int formatCode;
    /** Thumbnail payload size in bytes, 0 when absent — this is the field clients gate on. */
    public final long byteSize;
    /** Thumbnail width from SOF, 0 when unknown. */
    public final int width;
    /** Thumbnail height from SOF, 0 when unknown. */
    public final int height;
    /** Whether a thumbnail can actually be served right now. */
    public final boolean present;
    /** Short human-readable reason, for the log only. */
    public final String detail;

    private ThumbnailFacts(boolean present, int formatCode, long byteSize,
                           int width, int height, String detail) {
        this.present = present;
        this.formatCode = formatCode;
        this.byteSize = byteSize;
        this.width = width;
        this.height = height;
        this.detail = detail;
    }

    /** A servable thumbnail. {@code formatCode} is normally {@code PtpStd.FORMAT_JPEG}. */
    public static ThumbnailFacts present(int formatCode, long byteSize,
                                         int width, int height, String detail) {
        return new ThumbnailFacts(true, formatCode, byteSize, width, height, detail);
    }

    /** Explicitly absent, with a reason for the log. */
    public static ThumbnailFacts absent(String detail) {
        if (detail == null) return NONE;
        return new ThumbnailFacts(false, 0, 0, 0, 0, detail);
    }

    @Override
    public String toString() {
        return present
                ? "thumb 0x" + Integer.toHexString(formatCode) + " " + byteSize + "B"
                  + (width > 0 && height > 0 ? " " + width + "x" + height : " size?")
                  + " (" + detail + ")"
                : "no thumb (" + detail + ")";
    }
}