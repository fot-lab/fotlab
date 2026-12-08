package io.github.fotlab.pmca.thumbnail;

/**
 * Reads the pixel size out of a JPEG's SOF (Start Of Frame) segment — without
 * decoding pixels.
 *
 * <p>Why not {@code BitmapFactory} with {@code inJustDecodeBounds}: that would
 * allocate a {@code BitmapFactory.Options} and run the platform decoder for
 * every candidate. A {@code GetObjectInfo} for 100 objects would then touch the
 * decoder 100 times. The SOF segment carries width/height at a fixed offset and
 * needs ~8 segment skips.
 *
 * <p>Method: walk the marker chain from SOI, skipping every segment by its
 * declared length, until a SOF marker appears. SOF0 (0xE0 baseline), SOF1
 * (extended sequential) and SOF2 (progressive) all share the layout
 * {@code FF Cn | len(2) | precision(1) | height(2) | width(2)}.
 *
 * <p>Java 6 / Android 2.3 compatible: no java.nio.file, no ByteBuffer needed.
 */
public final class JpegSofParser {

    private JpegSofParser() { /* non-instantiable */ }

    /** Baseline DCT. */
    private static final int SOF0 = 0xC0;
    /** Extended sequential DCT. */
    private static final int SOF1 = 0xC1;
    /** Progressive DCT — what most camera JPEGs use. */
    private static final int SOF2 = 0xC2;
    /** Differential frames (rare, but same layout). */
    private static final int SOF5 = 0xC5;
    private static final int SOF6 = 0xC6;
    private static final int SOF7 = 0xC7;
    private static final int SOF9 = 0xC9;
    private static final int SOF10 = 0xCA;
    private static final int SOF11 = 0xCB;
    private static final int SOF13 = 0xCD;
    private static final int SOF14 = 0xCE;
    private static final int SOF15 = 0xCF;

    /** Markers that carry no length field (besides SOI/EOI). */
    private static final int RST0 = 0xD0;
    private static final int RST7 = 0xD7;
    private static final int TEM = 0x01;

    /**
     * True when the buffer starts with the JPEG SOI magic {@code FF D8 FF}.
     * The third byte is part of the check on purpose: a bare {@code FFD8} pair
     * appears by chance inside raw sensor data far too often.
     */
    public static boolean looksLikeJpeg(byte[] b) {
        return b != null && b.length >= 4
                && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8
                && (b[2] & 0xFF) == 0xFF;
    }

    /**
     * Returns {@code {width, height}} read from the first SOF segment, or null
     * when the marker chain is malformed / ends before any SOF.
     *
     * <p>Caller must have checked {@link #looksLikeJpeg(byte[])} first, but this
     * method re-checks SOI so it is safe to call on any buffer.
     */
    public static int[] readSize(byte[] b) {
        if (b == null || b.length < 4) return null;
        if ((b[0] & 0xFF) != 0xFF || (b[1] & 0xFF) != 0xD8) return null;

        int p = 2;
        int guard = 0;
        while (p + 3 < b.length && guard++ < 4096) {
            // Resync to the next marker: JPEG allows fill bytes before a marker.
            if ((b[p] & 0xFF) != 0xFF) { p++; continue; }
            int marker = b[p + 1] & 0xFF;
            if (marker == 0xFF) { p++; continue; }          // fill byte
            if (marker == 0x00) { p += 2; continue; }        // stuffed byte in entropy data
            if (marker == 0xD8 || marker == 0xD9) { p += 2; continue; }
            if (marker >= RST0 && marker <= RST7) { p += 2; continue; }
            if (marker == TEM) { p += 2; continue; }

            if (p + 4 > b.length) return null;
            int segLen = ((b[p + 2] & 0xFF) << 8) | (b[p + 3] & 0xFF);
            if (segLen < 2) return null;

            if (isSof(marker)) {
                // layout: FF Cn len(2) precision(1) height(2) width(2) components(1)
                if (p + 9 > b.length) return null;
                int h = ((b[p + 5] & 0xFF) << 8) | (b[p + 6] & 0xFF);
                int w = ((b[p + 7] & 0xFF) << 8) | (b[p + 8] & 0xFF);
                if (w <= 0 || h <= 0) return null;
                return new int[]{w, h};
            }

            p += 2 + segLen;
        }
        return null;
    }

    private static boolean isSof(int m) {
        return m == SOF0 || m == SOF1 || m == SOF2 || m == SOF5 || m == SOF6 || m == SOF7
                || m == SOF9 || m == SOF10 || m == SOF11 || m == SOF13 || m == SOF14 || m == SOF15;
    }
}