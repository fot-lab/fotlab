package io.github.fotlab.pmca.thumbnail;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

import io.github.fotlab.pmca.server.ServerLog;

/**
 * JPEG entry point of the thumbnail module: the embedded Exif thumbnail of a
 * camera JPEG, served from the file itself.
 *
 * <h3>Where the TIFF structure is</h3>
 * A JPEG has no top-level TIFF container — it is {@code SOI + APPn… + scan}.
 * The thumbnail lives in the Exif APP1 segment, whose payload begins with the
 * {@code "Exif\0\0"} identifier followed by a complete TIFF structure (byte
 * order mark, 0th IFD, 1st IFD). The 1st IFD carries the same
 * {@code 0x0201} / {@code 0x0202} pair ARW uses, and
 * {@code Compression = 6}; the difference from ARW is only that the container is
 * one segment deep.
 *
 * <p>So this class does exactly one container-specific thing — walk the marker
 * chain to find that TIFF base — and then defers to
 * {@link TiffThumbnailReader}: the same IFD1 fast path, the same ladder
 * (IFD0 → IFD1), the same ranking. Nothing about the extraction is duplicated for
 * JPEG, and the ladder's MakerNote stage is switched off for this profile (see
 * {@code makerNote()} below).
 *
 * <h3>Why it is worth doing at all</h3>
 * Exif makes the thumbnail <em>optional</em> ("It is optional to record
 * thumbnails but it is recommended that they be recorded if possible", §4.5.8),
 * while a DCF-conformant thumbnail, when present, is a fixed 160×120 / 4:3 /
 * 4:2:2 record. Camera-written JPEGs therefore normally carry one, and it is
 * already on the card: serving it costs a few seeks, whereas reporting "no
 * thumbnail" leaves PIMA 15740 §5.5.2's image-object expectation unmet and makes
 * the initiator fall back to pulling the whole frame.
 *
 * <p>Neither method throws: a JPEG without Exif APP1, or with an Exif APP1 that
 * has no 1st IFD, is a failed status / absent facts.
 */
public final class JpegThumbnailExtractor {

    private static final int MARKER_SOI = 0xD8;
    private static final int MARKER_EOI = 0xD9;
    private static final int MARKER_SOS = 0xDA;
    private static final int MARKER_TEM = 0x01;
    private static final int MARKER_APP1 = 0xE1;

    /** The segment identifier that marks an Exif APP1 ("Exif\0\0"). */
    private static final String EXIF_ID = "Exif\u0000\u0000";

    /** Segment-chain guard: Exif APP1 must precede the scan, so this is ample. */
    private static final int MAX_SEGMENTS = 64;

    /**
     * A TIFF-based JPEG: the TIFF header sits inside the first Exif APP1 segment,
     * so it has to be located before anything can be read.
     *
     * <p>{@code makerNote()} answers <b>false</b>: the ladder stops after IFD0/IFD1
     * for JPEGs. The {@code 0xB028} route is an ARW-family structure, the
     * MakerNote read costs up to 64 KB per object on a per-object
     * {@code GetObjectInfo} path, and a pointer written as a file-absolute offset
     * cannot be honoured inside an APP1 segment anyway. If a real sample is ever
     * found whose only thumbnail hides behind {@code 0xB028}, flip this one method
     * — the ladder itself needs no change.
     */
    private static final TiffThumbnailReader.ContainerProfile JPEG_PROFILE =
            new TiffThumbnailReader.ContainerProfile() {
                @Override
                public long locate(RandomAccessFile raf, long fileLen, ServerLog log, String name)
                        throws IOException {
                    return findExifTiffBase(raf, fileLen, log, name);
                }

                @Override
                public boolean makerNote() {
                    return false;
                }
            };

    private JpegThumbnailExtractor() { /* non-instantiable */ }

    /**
     * Returns the embedded thumbnail bytes of one JPEG, for {@code GetThumb}.
     *
     * @param file JPEG file (must be readable)
     * @param log  SystemLog sink; null is tolerated
     * @return {@link ThumbnailResult#OK} with JPEG bytes, or a failure status
     */
    public static ThumbnailResult read(File file, ServerLog log) {
        return TiffThumbnailReader.read(file, JPEG_PROFILE, log);
    }

    /**
     * Answers the {@code GetObjectInfo} question for one JPEG — present, size,
     * pixels — without loading the thumbnail payload.
     *
     * @return never null; "no Exif APP1 / no 1st IFD" is
     *         {@link ThumbnailFacts#absent(String)}
     */
    public static ThumbnailFacts probe(File file, ServerLog log) {
        return TiffThumbnailReader.probe(file, JPEG_PROFILE, log);
    }

    // ========================================================================
    // APPn segment chain
    // ========================================================================

    /**
     * Walks the marker chain from {@code SOI} and returns the absolute offset of
     * the TIFF header inside the Exif APP1, or -1 when there is none.
     *
     * <p>The walk stops at {@code SOS} on purpose: everything after it is
     * entropy-coded scan data, so an Exif APP1 beyond that point could not be
     * found by a segment walk anyway. A non-Exif APP1 (XMP, ICC) is skipped, not
     * treated as a failure — the Exif segment is usually the first after
     * {@code SOI}, but nothing forbids another one ahead of it.
     */
    private static long findExifTiffBase(RandomAccessFile raf, long fileLen,
                                         ServerLog log, String name) throws IOException {
        byte[] so = TiffThumbnailReader.readAt(raf, 0, 2, fileLen);
        if (so == null || (so[0] & 0xFF) != 0xFF || (so[1] & 0xFF) != MARKER_SOI) {
            TiffThumbnailReader.info(log, name + ": no SOI — not a JPEG stream");
            return -1;
        }

        long pos = 2;
        for (int i = 0; i < MAX_SEGMENTS; i++) {
            byte[] mk = TiffThumbnailReader.readAt(raf, pos, 2, fileLen);
            if (mk == null) return -1;
            if ((mk[0] & 0xFF) != 0xFF) {
                TiffThumbnailReader.info(log, name + ": JPEG marker chain broken at "
                        + pos + " (" + TiffThumbnailReader.hex(mk, 2) + ")");
                return -1;
            }
            int marker = mk[1] & 0xFF;

            if (marker == 0xFF) { pos += 1; continue; }        // fill byte
            if (marker == MARKER_SOI || marker == MARKER_TEM
                    || (marker >= 0xD0 && marker <= 0xD7)) {   // markers without payload
                pos += 2;
                continue;
            }
            if (marker == MARKER_SOS || marker == MARKER_EOI) {
                TiffThumbnailReader.info(log, name + ": reached "
                        + (marker == MARKER_SOS ? "SOS" : "EOI")
                        + " at " + pos + " before any Exif APP1");
                return -1;
            }

            byte[] lenB = TiffThumbnailReader.readAt(raf, pos + 2, 2, fileLen);
            if (lenB == null) return -1;
            int segLen = ((lenB[0] & 0xFF) << 8) | (lenB[1] & 0xFF);
            if (segLen < 2) {
                TiffThumbnailReader.info(log, name + ": segment 0x"
                        + Integer.toHexString(marker) + " at " + pos
                        + " declares length " + segLen);
                return -1;
            }

            long payload = pos + 4;
            int payloadLen = segLen - 2;
            if (marker == MARKER_APP1 && payloadLen >= EXIF_ID.length()) {
                byte[] id = TiffThumbnailReader.readAt(raf, payload, EXIF_ID.length(), fileLen);
                if (id != null && TiffThumbnailReader.startsWith(id, EXIF_ID)) {
                    long tiffBase = payload + EXIF_ID.length();
                    TiffThumbnailReader.info(log, name + ": Exif APP1 at " + pos
                            + ", TIFF base " + tiffBase + " (" + payloadLen + "B payload)");
                    return tiffBase;
                }
            }
            pos = payload + payloadLen;
        }

        TiffThumbnailReader.info(log, name + ": no Exif APP1 within "
                + MAX_SEGMENTS + " segments");
        return -1;
    }
}