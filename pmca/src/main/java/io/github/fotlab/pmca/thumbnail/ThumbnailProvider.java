package io.github.fotlab.pmca.thumbnail;

import java.io.File;

import io.github.fotlab.pmca.server.ServerLog;

/**
 * Entry point of the thumbnail module — the only class the PTP stack needs to
 * know about. It applies the format policy and the size-threshold logging, then
 * delegates the actual extraction to {@link ArwThumbnailExtractor}.
 *
 * <h3>Format policy (deliberate, not a limitation of the extractor)</h3>
 * <table>
 *   <tr><th>Object</th><th>GetThumb answer</th><th>Why</th></tr>
 *   <tr><td>JPEG</td><td>{@code OPERATION_NOT_SUPPORTED}</td>
 *       <td>a JPEG's own pixels are already small enough for a client to pull
 *           directly; producing a second encoding of it buys nothing and costs
 *           a decode + re-encode on a 2012-era camera SoC</td></tr>
 *   <tr><td>ARW</td><td>embedded JPEG, verbatim</td>
 *       <td>the only form of the image obtainable cheaply</td></tr>
 *   <tr><td>anything else</td><td>{@code OPERATION_NOT_SUPPORTED}</td>
 *       <td>out of scope</td></tr>
 * </table>
 *
 * <h3>No re-encoding, ever</h3>
 * The embedded JPEG is transmitted byte-for-byte. Its size is NOT normalised —
 * a 160×120 and a 1616×1080 thumbnail both go out unchanged, because PTP
 * {@code GetThumb} carries no size negotiation (the only parameter is the
 * ObjectHandle), so the client would scale it anyway. The long-edge threshold
 * below is a <b>logging</b> threshold, not a transformation trigger.
 *
 * <p>Thread safety: stateless apart from the log sink — one instance may be
 * shared by every PTP connection.
 */
public final class ThumbnailProvider {

    /** Above this long edge the passthrough is logged at INFO instead of DEBUG. */
    public static final int LONG_EDGE_INFO_THRESHOLD = 1920;

    private final ServerLog log;

    public ThumbnailProvider(ServerLog log) {
        this.log = log;
    }

    /**
     * Produces the thumbnail for one DCIM object.
     *
     * @param path     absolute file path (PTP stack always has a java.io.File)
     * @param name     filename, used for the extension fallback
     * @param mimeType MIME from {@code FileTypeMapper.mimeTypeOf(name)}, may be null
     */
    public ThumbnailResult getThumbnail(String path, String name, String mimeType) {
        if (path == null || name == null) {
            info("null path/name — treated as unsupported format");
            return ThumbnailResult.fail(ThumbnailResult.UNSUPPORTED_FORMAT, "null path/name");
        }

        // Extension is the primary discriminator (it is what the file system
        // actually named), MIME is the cross-check. Either one saying "jpeg" is
        // enough to refuse, because refusing a JPEG is the safe direction.
        boolean jpeg = looksJpeg(mimeType) || hasExt(name, "jpg") || hasExt(name, "jpeg");
        boolean arw = looksArw(mimeType) || hasExt(name, "arw") || hasExt(name, "sr2");

        if (jpeg) {
            info(name + ": JPEG — thumbnail request answered with 0x2005 by policy "
                    + "(full image is served through GetObject)");
            return ThumbnailResult.fail(ThumbnailResult.UNSUPPORTED_JPEG, "jpeg-not-thumbnailed");
        }
        if (!arw) {
            info(name + ": format not covered (mime=" + mimeType + ") — 0x2005");
            return ThumbnailResult.fail(ThumbnailResult.UNSUPPORTED_FORMAT,
                    "unsupported:" + mimeType);
        }

        File file = new File(path);
        if (!file.isFile() || !file.canRead()) {
            info(name + ": file missing or unreadable at " + path);
            return ThumbnailResult.fail(ThumbnailResult.IO_ERROR, "unreadable");
        }

        long t0 = System.currentTimeMillis();
        ThumbnailResult r = ArwThumbnailExtractor.read(file, log);
        long dt = System.currentTimeMillis() - t0;

        if (!r.isOk()) {
            info(name + ": no thumbnail (status=" + r.status + ", " + r.detail
                    + ") in " + dt + "ms — PTP answers 0x2005");
            return r;
        }

        // Size threshold only decides the log level — the bytes are never touched.
        if (!r.dimsFromSof) {
            info(name + ": thumbnail " + r.size() + "B from " + r.detail
                    + ", SOF unparsed so long edge unknown — passthrough as-is (" + dt + "ms)");
        } else if (r.longEdge() > LONG_EDGE_INFO_THRESHOLD) {
            info(name + ": thumbnail " + r.width + "x" + r.height + " (" + r.size() + "B, "
                    + r.detail + ") long edge " + r.longEdge() + " > "
                    + LONG_EDGE_INFO_THRESHOLD + " — passthrough as-is, not re-encoded ("
                    + dt + "ms)");
        } else {
            debug(name + ": thumbnail " + r.width + "x" + r.height + " (" + r.size() + "B, "
                    + r.detail + ") long edge " + r.longEdge() + " <= "
                    + LONG_EDGE_INFO_THRESHOLD + " — passthrough (" + dt + "ms)");
        }
        return r;
    }

    // ========================================================================
    // Format classification
    // ========================================================================

    private static boolean looksJpeg(String mime) {
        return mime != null && mime.toLowerCase().indexOf("jpeg") >= 0;
    }

    private static boolean looksArw(String mime) {
        if (mime == null) return false;
        String m = mime.toLowerCase();
        return m.indexOf("sony-arw") >= 0 || m.indexOf("sony-sr2") >= 0;
    }

    private static boolean hasExt(String name, String ext) {
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return false;
        return name.substring(dot + 1).equalsIgnoreCase(ext);
    }

    private void debug(String m) { if (log != null) log.debug(ArwThumbnailExtractor.LOG_SRC, m); }
    private void info(String m)  { if (log != null) log.info(ArwThumbnailExtractor.LOG_SRC, m); }
}