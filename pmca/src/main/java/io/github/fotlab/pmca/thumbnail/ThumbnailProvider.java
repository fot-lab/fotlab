package io.github.fotlab.pmca.thumbnail;

import java.io.File;
import java.util.Iterator;
import java.util.LinkedHashMap;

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

    /**
     * Bounded facts cache. {@code GetObjectInfo} runs once per object on every
     * listing, and a folder of a few hundred RAWs is normal, so a re-probe per
     * request would mean hundreds of file opens per scroll. Keyed by path and
     * invalidated by (mtime, length); each entry is a few dozen bytes, so the
     * bound is entries, not bytes.
     */
    private static final int FACTS_CACHE_ENTRIES = 512;

    private final ServerLog log;

    /** Access-ordered so the eldest (least recently used) entry falls out first. */
    private final LinkedHashMap<String, CachedFacts> factsCache =
            new LinkedHashMap<String, CachedFacts>(64, 0.75f, true);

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

        // Layer-1 router: the extension, which costs no IO at all. MIME is only a
        // cross-check (either one saying "jpeg" is enough to refuse, because
        // refusing a JPEG is the safe direction). No file is opened before this
        // decision is made.
        boolean jpeg = hasExt(name, "jpg") || hasExt(name, "jpeg") || looksJpeg(mimeType);
        boolean arw = hasExt(name, "arw") || hasExt(name, "sr2") || looksArw(mimeType);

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
    // ObjectInfo facts — what the dataset should claim about the thumbnail
    // ========================================================================

    /**
     * Answers the {@code ObjectInfo} question: can this object serve a thumbnail,
     * and of what size?
     *
     * <p>Why this exists at all: PIMA 15740 §5.5.2 says {@code ThumbFormat} and
     * {@code ThumbCompressedSize} should be 0 only for non-image objects, and
     * §10.4.8 makes that dataset the input an initiator uses to decide whether to
     * issue {@code GetThumb}. Reporting 0 for an ARW that does own a thumbnail
     * therefore means the request is never sent — the thumbnail code would be
     * correct and still never run.
     *
     * <p>Cost control: the probe reads TIFF directories and at most 16 KB per
     * candidate; the payload is never loaded here (that is {@link #getThumbnail}'s
     * job). Results are cached per path and invalidated by (mtime, length).
     * {@code GetObjectHandles} deliberately does no probing at all — only objects
     * the client actually asks about are inspected.
     *
     * <p>Never throws and never returns null.
     */
    public ThumbnailFacts facts(String path, String name, String mimeType) {
        if (path == null || name == null) {
            return ThumbnailFacts.NONE;
        }

        // Same layer-1 router as getThumbnail(): extension first, no IO, MIME as
        // cross-check. JPEG and "other" are answered without touching the file.
        boolean jpeg = hasExt(name, "jpg") || hasExt(name, "jpeg") || looksJpeg(mimeType);
        boolean arw = hasExt(name, "arw") || hasExt(name, "sr2") || looksArw(mimeType);

        if (jpeg) {
            // Policy: a JPEG is served whole through GetObject; it offers no
            // separate thumbnail, so the dataset honestly says so.
            debug(name + ": jpeg — ObjectInfo claims no thumbnail (policy)");
            return ThumbnailFacts.NONE;
        }
        if (!arw) {
            debug(name + ": format not covered (mime=" + mimeType + ") — ObjectInfo claims none");
            return ThumbnailFacts.NONE;
        }

        File file = new File(path);
        if (!file.isFile() || !file.canRead()) {
            info(name + ": unreadable at " + path + " — ObjectInfo claims no thumbnail");
            return ThumbnailFacts.absent("unreadable");
        }

        long mtime = file.lastModified();
        long length = file.length();

        synchronized (this) {
            CachedFacts hit = factsCache.get(path);
            if (hit != null && hit.lastModified == mtime && hit.length == length) {
                debug(name + ": thumb facts from cache — " + hit.facts);
                return hit.facts;
            }
        }

        long t0 = System.currentTimeMillis();
        ThumbnailFacts f;
        try {
            f = ArwThumbnailExtractor.probe(file, log);
        } catch (Throwable t) {
            f = ThumbnailFacts.absent(t.getClass().getSimpleName());
        }
        long dt = System.currentTimeMillis() - t0;

        synchronized (this) {
            factsCache.put(path, new CachedFacts(mtime, length, f));
            if (factsCache.size() > FACTS_CACHE_ENTRIES) {
                Iterator<String> eldest = factsCache.keySet().iterator();
                if (eldest.hasNext()) {
                    eldest.next();
                    eldest.remove();
                }
            }
        }

        if (f.present) {
            debug(name + ": ObjectInfo thumb " + f.byteSize + "B"
                    + (f.width > 0 ? " " + f.width + "x" + f.height : " size?")
                    + " from " + f.detail + " (" + dt + "ms)");
        } else {
            // Absence is worth INFO: it is the difference between "client never
            // asked" and "client asked and we had nothing", which is exactly what
            // a field report has to distinguish.
            info(name + ": ObjectInfo claims no thumbnail — " + f.detail + " (" + dt + "ms)");
        }
        return f;
    }

    /** One cached answer, keyed by path and invalidated by (mtime, length). */
    private static final class CachedFacts {
        final long lastModified;
        final long length;
        final ThumbnailFacts facts;

        CachedFacts(long lastModified, long length, ThumbnailFacts facts) {
            this.lastModified = lastModified;
            this.length = length;
            this.facts = facts;
        }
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