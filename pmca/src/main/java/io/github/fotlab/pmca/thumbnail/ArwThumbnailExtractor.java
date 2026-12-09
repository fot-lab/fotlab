package io.github.fotlab.pmca.thumbnail;

import java.io.File;
import java.io.RandomAccessFile;

import io.github.fotlab.pmca.server.ServerLog;

/**
 * ARW / SR2 entry point of the thumbnail module.
 *
 * <p>An ARW <em>is</em> a TIFF container: the file header is the TIFF header, so
 * every IFD offset in it is already a file offset and the reader's base is
 * simply 0. That single fact is all this class contributes — the IFD1 fast path,
 * the full ladder (IFD0 → IFD1 → ExifIFD → Sony MakerNote {@code 0xB028}), the
 * candidate validation and the ranking all live in
 * {@link TiffThumbnailReader}, shared with {@link JpegThumbnailExtractor}.
 *
 * <h3>Two entry points, one selection</h3>
 * <ul>
 *   <li>{@link #probe(File, ServerLog)} answers "is there a thumbnail, how big,
 *       which size" — this is what {@code GetObjectInfo} needs, and it never
 *       loads the JPEG payload itself.</li>
 *   <li>{@link #read(File, ServerLog)} answers with the JPEG bytes, for
 *       {@code GetThumb}.</li>
 * </ul>
 * Both share the identical selection, so {@code ObjectInfo.ThumbCompressedSize}
 * is exactly the number of bytes {@code GetThumb} delivers.
 *
 * <p>Neither method throws: a malformed file is a failed status / absent facts,
 * never an exception into the PTP command thread.
 */
public final class ArwThumbnailExtractor {

    /**
     * An ARW/SR2 file: the TIFF header starts at file offset 0 (nothing to search
     * for), and the Sony MakerNote {@code 0xB028} stage applies — it is an
     * ARW-family structure and one of the two places a thumbnail pointer lives
     * there.
     */
    private static final TiffThumbnailReader.ContainerProfile ARW_PROFILE =
            new TiffThumbnailReader.ContainerProfile() {
                @Override
                public long locate(RandomAccessFile raf, long fileLen, ServerLog log, String name) {
                    return 0L;
                }

                @Override
                public boolean makerNote() {
                    return true;
                }
            };

    private ArwThumbnailExtractor() { /* non-instantiable */ }

    /**
     * Runs the fast path + full ladder and returns the thumbnail bytes, for
     * {@code GetThumb}.
     *
     * @param file ARW file (must be readable)
     * @param log  SystemLog sink; null is tolerated
     * @return {@link ThumbnailResult#OK} with JPEG bytes, or a failure status
     */
    public static ThumbnailResult read(File file, ServerLog log) {
        return TiffThumbnailReader.read(file, ARW_PROFILE, log);
    }

    /**
     * Runs the same selection but returns only the facts — no payload bytes — for
     * {@code GetObjectInfo}.
     *
     * @return never null; a probe failure is {@link ThumbnailFacts#absent(String)}
     */
    public static ThumbnailFacts probe(File file, ServerLog log) {
        return TiffThumbnailReader.probe(file, ARW_PROFILE, log);
    }
}