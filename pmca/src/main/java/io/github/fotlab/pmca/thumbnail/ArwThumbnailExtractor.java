package io.github.fotlab.pmca.thumbnail;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;

import io.github.fotlab.pmca.server.ServerLog;

/**
 * Extracts the embedded thumbnail JPEG out of a Sony ARW file — by reading the
 * TIFF directory structure directly, with no avindex, no ContentResolver and no
 * firmware image decoder.
 *
 * <h3>Two entry points, one selection</h3>
 * <ul>
 *   <li>{@link #probe(File, ServerLog)} answers "is there a thumbnail, how big,
 *       which size" — this is what {@code GetObjectInfo} needs, and it never
 *       loads the JPEG payload itself.</li>
 *   <li>{@link #read(File, ServerLog)} answers with the JPEG bytes, for
 *       {@code GetThumb}.</li>
 * </ul>
 * Both run the identical candidate ladder and ranking, so the size reported in
 * {@code ObjectInfo.ThumbCompressedSize} is exactly the number of bytes
 * {@code GetThumb} will deliver. That equality is the whole point: a client
 * that pre-allocates from the dataset must not be surprised by the payload.
 *
 * <h3>Why the TIFF structure and not a byte scan</h3>
 * ARW is a TIFF container. The thumbnail is referenced by a directory entry
 * ({@code 0x0201} offset + {@code 0x0202} length), never by a searchable
 * pattern. Scanning the whole file for {@code FF D8 FF} produces false
 * positives inside MakerNote and inside uncompressed sensor data, and it costs
 * a full-file read. So: read the header, walk the IFD chain, use the declared
 * offset/length.
 *
 * <h3>The two candidate sources, in priority order</h3>
 * <ol>
 *   <li><b>Standard IFD</b> — {@code 0x0201}/{@code 0x0202} in IFD0, then in
 *       IFD1 (the next-IFD pointer at the tail of IFD0). This is the TIFF/EXIF
 *       standard location and needs no Sony knowledge.</li>
 *   <li><b>Sony MakerNote</b> — {@code 0x927C} in the ExifIFD points at the
 *       MakerNote blob; inside it, tag {@code 0xB028} is a sub-IFD whose
 *       {@code 0x0088}/{@code 0x0089} hold another thumbnail pointer.
 *       Upstream evidence for the tag pair: {@code
 *       external/RawTherapee/rtengine/libraw/src/metadata/sony.cpp:1539-1546}
 *       ({@code thumb_offset = get4() + base}, {@code thumb_length = get4()}) —
 *       note that it yields offset and length ONLY, never a pixel size, which is
 *       exactly why this class reads the size from the JPEG SOF instead of
 *       assuming one.</li>
 * </ol>
 *
 * <h3>Ambiguity is resolved by probing, not by guessing</h3>
 * The MakerNote offsets may be relative to the MakerNote start, to the TIFF
 * base, or absolute — Sony has used more than one convention across models.
 * Instead of hardcoding one, every candidate base is tried and the resulting
 * pointer is accepted only if the bytes it names actually start with the JPEG
 * magic. A wrong base produces a non-JPEG and is discarded.
 *
 * <p>All reads are small {@code RandomAccessFile} seeks — the whole file is
 * never loaded, and the pixel data is never touched.
 */
public final class ArwThumbnailExtractor {

    /** Log source tag shared with {@link ThumbnailProvider}. */
    static final String LOG_SRC = "THUMB";

    /** Hard ceiling on one thumbnail payload; anything bigger is not a thumbnail. */
    static final int MAX_THUMB_BYTES = 2 * 1024 * 1024;
    /** MakerNote blobs are trusted up to this size when probing. */
    private static final int MAX_MAKER_NOTE_BYTES = 64 * 1024;
    /** A TIFF directory with more entries than this is not a directory we understand. */
    private static final int MAX_IFD_ENTRIES = 512;
    /**
     * How much of a candidate is read for the magic + SOF check. An embedded
     * thumbnail is a few KB, so this normally covers the whole JPEG; a candidate
     * larger than this is still delivered when {@code GetThumb} runs, but its SOF
     * may lie past the window and then the dimensions stay unknown.
     */
    private static final int SOF_PROBE_BYTES = 16 * 1024;

    /**
     * The DCF-preferred thumbnail record: "160 x 120 pixel image record with a 4:3
     * aspect ratio" (DCF v1.0, restated in PIMA 15740 §6.1.1). It is only a
     * <em>preferred</em> size — plenty of bodies write something else, which is why
     * a miss on this number falls through to the full ladder instead of failing.
     *
     * <p>When IFD1 does carry exactly this, it is the cheapest possible answer:
     * the walk stops before the MakerNote is even read.
     */
    private static final int DCF_THUMB_WIDTH = 160;
    private static final int DCF_THUMB_HEIGHT = 120;

    private static final int TYPE_SHORT = 3;

    private static final int TAG_JPEG_OFFSET = 0x0201;
    private static final int TAG_JPEG_LENGTH = 0x0202;
    private static final int TAG_EXIF_IFD = 0x8769;
    private static final int TAG_MAKER_NOTE = 0x927C;

    private static final int TAG_SONY_SUB_IFD = 0xB028;
    private static final int TAG_SONY_THUMB_OFFSET = 0x0088;
    private static final int TAG_SONY_THUMB_LENGTH = 0x0089;

    private ArwThumbnailExtractor() { /* non-instantiable */ }

    /**
     * Runs the whole ladder and returns the thumbnail bytes, for {@code GetThumb}.
     *
     * @param file ARW file (must be readable)
     * @param log  SystemLog sink; null is tolerated
     * @return {@link ThumbnailResult#OK} with JPEG bytes, or a failure status
     */
    public static ThumbnailResult read(File file, ServerLog log) {
        RandomAccessFile raf = null;
        String name = (file == null) ? "?" : file.getName();
        try {
            raf = new RandomAccessFile(file, "r");
            long fileLen = raf.length();

            TiffHeader tiff = openTiff(raf, fileLen, log, name);
            if (!tiff.ok()) {
                return ThumbnailResult.fail(ThumbnailResult.IO_ERROR, tiff.failDetail);
            }

            // Layer 1: IFD1 alone. Nothing of IFD0 is read except the two fields
            // needed to locate IFD1 (its entry count and its next-IFD pointer).
            Candidate fast = fastIfd1(raf, tiff, fileLen, log, name);
            if (fast != null) {
                byte[] bytes = readAt(raf, fast.offset, fast.length, fileLen);
                if (bytes != null && JpegSofParser.looksLikeJpeg(bytes)) {
                    return ThumbnailResult.ok(bytes, DCF_THUMB_WIDTH, DCF_THUMB_HEIGHT, true,
                            ThumbnailResult.SOURCE_IFD, "IFD1-fast");
                }
                // The payload moved or the file changed under us; the full ladder
                // re-validates every candidate from scratch, so just fall through.
                info(log, name + ": IFD1 fast candidate unreadable on re-read — "
                        + "falling back to the full ladder");
            }

            Walk walk = walk(raf, tiff, fileLen, log, name);
            if (walk.failed()) {
                return ThumbnailResult.fail(walk.failStatus, walk.failDetail);
            }

            if (walk.cands.isEmpty()) {
                return ThumbnailResult.fail(ThumbnailResult.NO_THUMBNAIL,
                        "no thumbnail pointer in IFD or MakerNote");
            }

            Selection sel = select(walk.cands, raf, fileLen, log, name);
            if (sel.best == null) {
                return ThumbnailResult.fail(ThumbnailResult.NO_THUMBNAIL, sel.failDetail);
            }

            byte[] bytes = readAt(raf, sel.best.offset, sel.best.length, fileLen);
            if (bytes == null || !JpegSofParser.looksLikeJpeg(bytes)) {
                info(log, name + ": selected " + sel.best.source + "/" + sel.best.where
                        + " became unreadable between probe and read");
                return ThumbnailResult.fail(ThumbnailResult.IO_ERROR, "re-read failed");
            }
            return ThumbnailResult.ok(bytes, sel.w, sel.h, sel.hasSof, sel.best.source,
                    sel.best.source + "/" + sel.best.where);

        } catch (IOException ioe) {
            info(log, name + ": read failed — " + ioe.getMessage());
            return ThumbnailResult.fail(ThumbnailResult.IO_ERROR, String.valueOf(ioe.getMessage()));
        } catch (Throwable t) {
            // A malformed file must never take the PTP command thread down.
            info(log, name + ": unexpected " + t.getClass().getSimpleName()
                    + " — " + t.getMessage());
            return ThumbnailResult.fail(ThumbnailResult.IO_ERROR, t.getClass().getSimpleName());
        } finally {
            close(raf);
        }
    }

    /**
     * Runs the same ladder but returns only the facts — no payload bytes.
     *
     * <p>This is the {@code GetObjectInfo} path: it costs a handful of seeks and
     * at most one 16 KB read per candidate, so listing a folder of RAWs stays
     * affordable. Never throws: a probe failure is reported as
     * {@link ThumbnailFacts#absent(String)}.
     */
    public static ThumbnailFacts probe(File file, ServerLog log) {
        RandomAccessFile raf = null;
        String name = (file == null) ? "?" : file.getName();
        try {
            raf = new RandomAccessFile(file, "r");
            long fileLen = raf.length();

            TiffHeader tiff = openTiff(raf, fileLen, log, name);
            if (!tiff.ok()) {
                return ThumbnailFacts.absent("io-error: " + tiff.failDetail);
            }

            // Same single-pointer answer as read(), so the ObjectInfo size and the
            // GetThumb payload keep coming from one and the same location.
            Candidate fast = fastIfd1(raf, tiff, fileLen, log, name);
            if (fast != null) {
                return ThumbnailFacts.present(ThumbnailFacts.PTP_FORMAT_JPEG, fast.length,
                        DCF_THUMB_WIDTH, DCF_THUMB_HEIGHT, "ifd/IFD1-fast");
            }

            Walk walk = walk(raf, tiff, fileLen, log, name);
            if (walk.failed()) {
                return ThumbnailFacts.absent(statusName(walk.failStatus) + ": " + walk.failDetail);
            }

            if (walk.cands.isEmpty()) {
                return ThumbnailFacts.absent("no pointer in IFD or MakerNote");
            }

            Selection sel = select(walk.cands, raf, fileLen, log, name);
            if (sel.best == null) {
                return ThumbnailFacts.absent(sel.failDetail);
            }
            return ThumbnailFacts.present(ThumbnailFacts.PTP_FORMAT_JPEG, sel.best.length,
                    sel.w, sel.h, sel.best.source + "/" + sel.best.where);

        } catch (IOException ioe) {
            return ThumbnailFacts.absent("read failed: " + ioe.getMessage());
        } catch (Throwable t) {
            return ThumbnailFacts.absent(t.getClass().getSimpleName());
        } finally {
            close(raf);
        }
    }

    private static void close(RandomAccessFile raf) {
        if (raf == null) return;
        try { raf.close(); } catch (IOException ignored) { }
    }

    // ========================================================================
    // TIFF container header
    // ========================================================================

    /**
     * What the first 16 bytes tell us: byte order and where IFD0 starts. Shared by
     * the fast path and the full ladder so the header is read once.
     */
    private static final class TiffHeader {
        boolean le;
        long ifd0Offset;
        /** Non-null → the file is not a usable TIFF container. */
        String failDetail;

        boolean ok() { return failDetail == null; }
    }

    private static TiffHeader openTiff(RandomAccessFile raf, long fileLen,
                                       ServerLog log, String fileName) throws IOException {
        TiffHeader t = new TiffHeader();

        byte[] head = readAt(raf, 0, 16, fileLen);
        if (head == null) {
            t.failDetail = "file shorter than TIFF header";
            return t;
        }
        if ((head[0] & 0xFF) == 'I' && (head[1] & 0xFF) == 'I') {
            t.le = true;
        } else if ((head[0] & 0xFF) == 'M' && (head[1] & 0xFF) == 'M') {
            t.le = false;
        } else {
            info(log, fileName + ": no TIFF byte-order mark ("
                    + hex(head, 2) + ") — not an ARW container");
            t.failDetail = "not a TIFF container";
            return t;
        }

        int magic = u16(head, 2, t.le);
        if (magic != 42) {
            info(log, fileName + ": TIFF magic " + magic + " != 42");
            t.failDetail = "bad TIFF magic";
            return t;
        }

        t.ifd0Offset = u32(head, 4, t.le);
        if (t.ifd0Offset <= 0 || t.ifd0Offset >= fileLen) {
            info(log, fileName + ": IFD0 offset " + t.ifd0Offset + " outside file");
            t.failDetail = "IFD0 offset out of range";
            return t;
        }
        return t;
    }

    /**
     * Reads IFD0's entry count and, from the directory tail, the next-IFD pointer
     * — the only two things IFD1's position depends on.
     *
     * <p>TIFF has no fixed offset for IFD1: the address lives in the 4 bytes after
     * IFD0's last entry. So IFD0's <em>frame</em> cannot be skipped, only its
     * <em>contents</em>: this reads 2 bytes at the head and 4 bytes at the tail,
     * never the entry array (which on an ARW is 40–60 entries, i.e. hundreds of
     * bytes) and never its tags.
     *
     * @return absolute IFD1 offset, or 0 when there is none
     */
    private static long ifd1Pointer(RandomAccessFile raf, TiffHeader t, long fileLen)
            throws IOException {
        byte[] cnt = readAt(raf, t.ifd0Offset, 2, fileLen);
        if (cnt == null) return 0;
        int n = u16(cnt, 0, t.le);
        if (n <= 0 || n > MAX_IFD_ENTRIES) return 0;

        byte[] nxt = readAt(raf, t.ifd0Offset + 2 + (long) n * 12, 4, fileLen);
        if (nxt == null) return 0;
        long next = u32(nxt, 0, t.le);
        return (next > 0 && next < fileLen) ? next : 0;
    }

    // ========================================================================
    // Layer 1 — the IFD1 fast path
    // ========================================================================

    /**
     * Tries IFD1 alone, before anything else is read.
     *
     * <p>Why IFD1 and not IFD0: on this camera family the DCF record lives in
     * IFD1, and IFD1 is a single small directory, whereas the full ladder pulls in
     * IFD0's entries, the ExifIFD and the MakerNote (up to 64 KB). Sequential
     * cost on a hit: 16 B header → 2 B count → 4 B next pointer → IFD1 entries →
     * one ≤16 KB head read. IFD0's entry array is never touched.
     *
     * @return the candidate when IFD1's SOF is exactly 160×120, else null
     */
    private static Candidate fastIfd1(RandomAccessFile raf, TiffHeader t, long fileLen,
                                      ServerLog log, String fileName) throws IOException {
        long ifd1 = ifd1Pointer(raf, t, fileLen);
        if (ifd1 <= 0) {
            debug(log, fileName + ": no IFD1 pointer — full ladder will run");
            return null;
        }

        Ifd dir = readIfd(raf, t.le, ifd1, fileLen);
        if (dir == null) {
            debug(log, fileName + ": IFD1 at " + ifd1 + " unreadable — full ladder will run");
            return null;
        }

        long offset = -1;
        long length = -1;
        for (int i = 0; i < dir.count; i++) {
            int o = i * 12;
            int tag = u16(dir.entries, o, t.le);
            if (tag != TAG_JPEG_OFFSET && tag != TAG_JPEG_LENGTH) continue;
            int type = u16(dir.entries, o + 2, t.le);
            long count = u32(dir.entries, o + 4, t.le);
            long raw = u32(dir.entries, o + 8, t.le);
            long value = (type == TYPE_SHORT && count == 1) ? u16(dir.entries, o + 8, t.le) : raw;
            if (tag == TAG_JPEG_OFFSET) offset = value;
            else length = value;
        }
        if (offset <= 0 || length <= 0) {
            debug(log, fileName + ": IFD1 has no 0x0201/0x0202 — full ladder will run");
            return null;
        }
        if (length > MAX_THUMB_BYTES || offset + length > fileLen) {
            debug(log, fileName + ": IFD1 pointer " + offset + "+" + length
                    + " out of range — full ladder will run");
            return null;
        }

        int probeLen = (int) Math.min(length, SOF_PROBE_BYTES);
        byte[] head = readAt(raf, offset, probeLen, fileLen);
        if (head == null || !JpegSofParser.looksLikeJpeg(head)) {
            debug(log, fileName + ": IFD1 payload is not a JPEG — full ladder will run");
            return null;
        }
        int[] wh = JpegSofParser.readSize(head);
        if (wh == null || wh[0] <= 0 || wh[1] <= 0) {
            debug(log, fileName + ": IFD1 candidate has no parsable SOF in the first "
                    + probeLen + "B — full ladder will run");
            return null;
        }
        if (wh[0] != DCF_THUMB_WIDTH || wh[1] != DCF_THUMB_HEIGHT) {
            debug(log, fileName + ": IFD1 thumb " + wh[0] + "x" + wh[1] + " is not "
                    + DCF_THUMB_WIDTH + "x" + DCF_THUMB_HEIGHT
                    + " — full ladder will run");
            return null;
        }

        debug(log, fileName + ": IFD1 fast hit " + wh[0] + "x" + wh[1] + " len=" + length
                + " — IFD0 entries and MakerNote not read");
        return new Candidate(offset, (int) length, ThumbnailResult.SOURCE_IFD, "IFD1-fast");
    }

    // ========================================================================
    // The ladder: header → IFD0 → IFD1 → ExifIFD → MakerNote
    // ========================================================================

    /** Outcome of the ladder: either a failure, or the pointers it collected. */
    private static final class Walk {
        /** {@link ThumbnailResult#OK} while the walk is still healthy. */
        int failStatus = ThumbnailResult.OK;
        String failDetail;
        final List<Candidate> cands = new ArrayList<Candidate>();

        boolean failed() { return failStatus != ThumbnailResult.OK; }
    }

    /**
     * The full ladder, run only when the IFD1 fast path missed. Here IFD0 is read
     * in full — its entries are scanned for 0x0201/0x0202 and for the 0x8769/0x927C
     * chain — because that is what a non-DCF file needs.
     */
    private static Walk walk(RandomAccessFile raf, TiffHeader t, long fileLen,
                             ServerLog log, String fileName) throws IOException {
        Walk out = new Walk();
        boolean le = t.le;
        long ifd0Offset = t.ifd0Offset;

        TiffState state = new TiffState();

        // ---- Source 1: standard IFD0 / IFD1 ------------------------------
        Ifd ifd0 = readIfd(raf, le, ifd0Offset, fileLen);
        if (ifd0 == null) {
            info(log, fileName + ": IFD0 at " + ifd0Offset + " unreadable");
        } else {
            scanIfd(ifd0, le, "IFD0", out.cands, state);
            debug(log, fileName + ": IFD0 " + ifd0.count + " entries, "
                    + out.cands.size() + " thumbnail pointer(s)");
            if (ifd0.next > 0) {
                Ifd ifd1 = readIfd(raf, le, ifd1Offset(ifd0), fileLen);
                if (ifd1 == null) {
                    info(log, fileName + ": IFD1 chain pointer " + ifd0.next + " unreadable");
                } else {
                    scanIfd(ifd1, le, "IFD1", out.cands, state);
                    debug(log, fileName + ": IFD1 " + ifd1.count + " entries, "
                            + out.cands.size() + " thumbnail pointer(s)");
                }
            }
        }
        if (out.cands.isEmpty()) {
            info(log, fileName + ": no 0x0201/0x0202 in IFD0/IFD1");
        }

        // ---- Source 2: Sony MakerNote ------------------------------------
        // 0x927C lives in the ExifIFD, which IFD0 pointed at via 0x8769.
        if (state.exifIfd > 0 && state.makerNoteOffset <= 0) {
            Ifd exif = readIfd(raf, le, state.exifIfd, fileLen);
            if (exif == null) {
                info(log, fileName + ": ExifIFD at " + state.exifIfd + " unreadable");
            } else {
                scanExifForMakerNote(exif, le, state);
            }
        }
        scanMakerNote(raf, le, state, fileLen, out.cands, log, fileName);

        if (out.cands.isEmpty()) {
            info(log, fileName + ": MakerNote yielded no thumbnail pointer either");
        }
        return out;
    }

    // ========================================================================
    // Candidate selection
    // ========================================================================

    /** What the ranking settled on, or why nothing was usable. */
    private static final class Selection {
        Candidate best;
        int w;
        int h;
        boolean hasSof;
        String failDetail;
    }

    /**
     * Validates every candidate and picks one.
     *
     * <p>Ranking rules (in order):
     * <ol>
     *   <li>a candidate whose SOF could be parsed beats one whose SOF could not;</li>
     *   <li>among candidates WITH a SOF, the smallest long edge wins — the
     *       point of a thumbnail is that it is small;</li>
     *   <li>ties keep the earlier candidate, so the standard IFD wins over the
     *       MakerNote.</li>
     * </ol>
     *
     * <p>Validation reads at most {@link #SOF_PROBE_BYTES} per candidate: the
     * JPEG magic and the SOF are both near the start, and the payload length
     * comes from the IFD, not from the bytes. That is what lets
     * {@link #probe(File, ServerLog)} answer {@code GetObjectInfo} without
     * paying for 2 MB per photo.
     *
     * <p>A candidate without a parsable SOF is still deliverable: the bytes are a
     * valid JPEG, only the dimension probe failed. It is used when nothing better
     * exists, and it is logged at INFO so the gap is visible in the field.
     */
    private static Selection select(List<Candidate> candidates, RandomAccessFile raf,
                                    long fileLen, ServerLog log, String fileName)
            throws IOException {
        Selection sel = new Selection();

        Candidate best = null;
        int bestW = 0, bestH = 0;
        boolean bestSof = false;
        int bestEdge = Integer.MAX_VALUE;

        for (int i = 0; i < candidates.size(); i++) {
            Candidate c = candidates.get(i);
            String label = c.source + "/" + c.where;

            if (c.length <= 0 || c.length > MAX_THUMB_BYTES) {
                info(log, fileName + ": " + label + " length " + c.length
                        + " outside 1.." + MAX_THUMB_BYTES + ", skipped");
                continue;
            }
            if (c.offset < 0 || c.offset + c.length > fileLen) {
                info(log, fileName + ": " + label + " range " + c.offset + "+" + c.length
                        + " exceeds file length " + fileLen + ", skipped");
                continue;
            }

            int probeLen = Math.min(c.length, SOF_PROBE_BYTES);
            byte[] head = readAt(raf, c.offset, probeLen, fileLen);
            if (head == null) {
                info(log, fileName + ": " + label + " unreadable at " + c.offset);
                continue;
            }
            if (!JpegSofParser.looksLikeJpeg(head)) {
                info(log, fileName + ": " + label + " does not start with FFD8FF ("
                        + hex(head, 3) + "), skipped");
                continue;
            }

            int[] wh = JpegSofParser.readSize(head);
            boolean hasSof = wh != null && wh[0] > 0 && wh[1] > 0;
            int edge = hasSof ? Math.max(wh[0], wh[1]) : Integer.MAX_VALUE;

            debug(log, fileName + ": candidate " + label + " len=" + c.length
                    + (hasSof ? " sof=" + wh[0] + "x" + wh[1] + " longEdge=" + edge
                              : " sof=" + (probeLen < c.length ? "not in first " + probeLen + "B"
                                                              : "MISSING")));

            boolean take;
            if (best == null) {
                take = true;
            } else if (hasSof && !bestSof) {
                take = true;                       // SOF beats no-SOF
            } else if (hasSof && bestSof && edge < bestEdge) {
                take = true;                       // smaller long edge wins
            } else {
                take = false;                      // keep the earlier one on a tie
            }

            if (take) {
                best = c;
                bestSof = hasSof;
                bestW = hasSof ? wh[0] : 0;
                bestH = hasSof ? wh[1] : 0;
                bestEdge = edge;
            }
        }

        if (best == null) {
            sel.failDetail = "no usable JPEG candidate";
            return sel;
        }
        if (!bestSof) {
            info(log, fileName + ": selected " + best.source + "/" + best.where
                    + " but SOF could not be parsed — dimensions unknown");
        }
        sel.best = best;
        sel.w = bestW;
        sel.h = bestH;
        sel.hasSof = bestSof;
        return sel;
    }

    // ========================================================================
    // Standard IFD scan
    // ========================================================================

    /** Reads one IFD, recording thumbnail pointers and the 0x8769/0x927C chain. */
    private static void scanIfd(Ifd ifd, boolean le, String where,
                                List<Candidate> out, TiffState state) {
        long thumbOffset = -1;
        long thumbLength = -1;

        for (int i = 0; i < ifd.count; i++) {
            int o = i * 12;
            int tag = u16(ifd.entries, o, le);
            int type = u16(ifd.entries, o + 2, le);
            long count = u32(ifd.entries, o + 4, le);
            long raw = u32(ifd.entries, o + 8, le);
            // A SHORT with count 1 stores its value inline in the first two bytes.
            long value = (type == TYPE_SHORT && count == 1) ? u16(ifd.entries, o + 8, le) : raw;

            if (tag == TAG_JPEG_OFFSET) {
                thumbOffset = value;
            } else if (tag == TAG_JPEG_LENGTH) {
                thumbLength = value;
            } else if (tag == TAG_EXIF_IFD) {
                state.exifIfd = value;
            } else if (tag == TAG_MAKER_NOTE) {
                // UNDEFINED with count > 4 → the value field is an offset.
                state.makerNoteOffset = raw;
                state.makerNoteLength = count;
            }
        }

        if (thumbOffset > 0 && thumbLength > 0) {
            out.add(new Candidate(thumbOffset, (int) Math.min(thumbLength, Integer.MAX_VALUE),
                    ThumbnailResult.SOURCE_IFD, where));
        }
    }

    /** IFD1 lives at the absolute offset stored at the tail of IFD0. */
    private static long ifd1Offset(Ifd ifd0) {
        return ifd0.next;
    }

    /** Pulls 0x927C out of the ExifIFD (IFD0 already gave us 0x8769). */
    private static void scanExifForMakerNote(Ifd exif, boolean le, TiffState state) {
        for (int i = 0; i < exif.count; i++) {
            int o = i * 12;
            int tag = u16(exif.entries, o, le);
            if (tag != TAG_MAKER_NOTE) continue;
            state.makerNoteOffset = u32(exif.entries, o + 8, le);
            state.makerNoteLength = u32(exif.entries, o + 4, le);
            return;
        }
    }

    // ========================================================================
    // MakerNote scan — 0x927C → 0xB028 → 0x0088/0x0089
    // ========================================================================

    private static void scanMakerNote(RandomAccessFile raf, boolean le, TiffState state,
                                      long fileLen, List<Candidate> out,
                                      ServerLog log, String fileName) {
        if (state.makerNoteOffset <= 0 || state.makerNoteLength < 12) {
            debug(log, fileName + ": no MakerNote (0x927C) to scan");
            return;
        }
        if (state.makerNoteOffset + 12 > fileLen) {
            info(log, fileName + ": MakerNote offset " + state.makerNoteOffset
                    + " outside file, skipped");
            return;
        }

        int mnLen = (int) Math.min(state.makerNoteLength, MAX_MAKER_NOTE_BYTES);
        if (state.makerNoteOffset + mnLen > fileLen) {
            mnLen = (int) (fileLen - state.makerNoteOffset);
        }
        byte[] mn;
        try {
            mn = readAt(raf, state.makerNoteOffset, mnLen, fileLen);
        } catch (IOException ioe) {
            info(log, fileName + ": MakerNote read failed — " + ioe.getMessage());
            return;
        }
        if (mn == null) {
            info(log, fileName + ": MakerNote unreadable at " + state.makerNoteOffset);
            return;
        }

        // Sony MakerNote variants all carry a 12-byte text header before the IFD.
        int ifdOffset = 0;
        String header = "bare";
        if (startsWith(mn, "SONY DSC "))      { header = "SONY DSC";      ifdOffset = 12; }
        else if (startsWith(mn, "SONY CAM ")) { header = "SONY CAM";      ifdOffset = 12; }
        else if (startsWith(mn, "SONY MOBILE")) { header = "SONY MOBILE"; ifdOffset = 12; }
        else if (startsWith(mn, "SONY ARW ")) { header = "SONY ARW";      ifdOffset = 12; }
        debug(log, fileName + ": MakerNote header=" + header + " len=" + mnLen);

        long sonySubOffset = findSonySubIfd(mn, ifdOffset, le);
        boolean usedLe = true;
        if (sonySubOffset < 0) {
            // Byte order inside the MakerNote does not always follow the file's.
            sonySubOffset = findSonySubIfd(mn, ifdOffset, !le);
            usedLe = false;
        }
        if (sonySubOffset < 0) {
            info(log, fileName + ": MakerNote has no 0xB028 sub-IFD pointer");
            return;
        }
        debug(log, fileName + ": MakerNote 0xB028 pointer=" + sonySubOffset
                + " (offset base unknown, probing; endian=" + (usedLe ? "file" : "swapped") + ")");

        // Base candidates, most likely first. A wrong base yields a non-JPEG and
        // is discarded by the caller's magic check, so trying several is safe.
        long[] bases = {
                state.makerNoteOffset + ifdOffset,   // relative to MakerNote IFD
                state.makerNoteOffset,               // relative to MakerNote start
                0L,                                  // relative to TIFF base
        };

        for (int b = 0; b < bases.length; b++) {
            long base = bases[b];
            Ifd sub;
            try {
                sub = readIfd(raf, usedLe ? le : !le, base + sonySubOffset, fileLen);
            } catch (IOException ioe) {
                continue;
            }
            if (sub == null) continue;

            long off = -1, len = -1;
            for (int i = 0; i < sub.count; i++) {
                int o = i * 12;
                int tag = u16(sub.entries, o, usedLe ? le : !le);
                int type = u16(sub.entries, o + 2, usedLe ? le : !le);
                long count = u32(sub.entries, o + 4, usedLe ? le : !le);
                long raw = u32(sub.entries, o + 8, usedLe ? le : !le);
                long value = (type == TYPE_SHORT && count == 1)
                        ? u16(sub.entries, o + 8, usedLe ? le : !le) : raw;
                if (tag == TAG_SONY_THUMB_OFFSET) off = value;
                else if (tag == TAG_SONY_THUMB_LENGTH) len = value;
            }
            if (off > 0 && len > 0) {
                // libraw applies the same base to the offset: `get4() + base`.
                out.add(new Candidate(base + off, (int) Math.min(len, Integer.MAX_VALUE),
                        ThumbnailResult.SOURCE_MAKERNOTE, "0xB028"));
                debug(log, fileName + ": MakerNote candidate base=" + base
                        + " offset=" + (base + off) + " len=" + len);
                return;
            }
        }
        info(log, fileName + ": MakerNote 0xB028 sub-IFD had no 0x0088/0x0089 pair");
    }

    /**
     * Finds tag {@code 0xB028} inside the MakerNote IFD and returns its offset
     * value, or -1 when absent / the directory is not parseable.
     */
    private static long findSonySubIfd(byte[] mn, int ifdOffset, boolean le) {
        if (mn == null || ifdOffset + 2 > mn.length) return -1;
        int count = u16(mn, ifdOffset, le);
        if (count <= 0 || count > MAX_IFD_ENTRIES) return -1;
        if (ifdOffset + 2 + count * 12 > mn.length) return -1;

        for (int i = 0; i < count; i++) {
            int o = ifdOffset + 2 + i * 12;
            int tag = u16(mn, o, le);
            if (tag != TAG_SONY_SUB_IFD) continue;
            int type = u16(mn, o + 2, le);
            long n = u32(mn, o + 4, le);
            long raw = u32(mn, o + 8, le);
            if (type == TYPE_SHORT && n == 1) return u16(mn, o + 8, le);
            return raw;
        }
        return -1;
    }

    // ========================================================================
    // TIFF directory reading
    // ========================================================================

    /** One directory: entry count, raw entry bytes (count × 12), next-IFD offset. */
    private static final class Ifd {
        int count;
        byte[] entries;
        long next;
    }

    private static Ifd readIfd(RandomAccessFile raf, boolean le, long ifdPos, long fileLen)
            throws IOException {
        if (ifdPos <= 0 || ifdPos + 2 > fileLen) return null;
        byte[] c = readAt(raf, ifdPos, 2, fileLen);
        if (c == null) return null;
        int n = u16(c, 0, le);
        if (n <= 0 || n > MAX_IFD_ENTRIES) return null;

        byte[] e = readAt(raf, ifdPos + 2, n * 12, fileLen);
        if (e == null) return null;

        Ifd ifd = new Ifd();
        ifd.count = n;
        ifd.entries = e;
        byte[] nb = readAt(raf, ifdPos + 2 + (long) n * 12, 4, fileLen);
        ifd.next = (nb == null) ? 0 : u32(nb, 0, le);
        return ifd;
    }

    /** Bounded positional read. Returns null rather than throwing on a short file. */
    private static byte[] readAt(RandomAccessFile raf, long pos, int len, long fileLen)
            throws IOException {
        if (pos < 0 || len <= 0) return null;
        if (pos + len > fileLen) return null;
        byte[] b = new byte[len];
        raf.seek(pos);
        raf.readFully(b);
        return b;
    }

    private static int u16(byte[] b, int off, boolean le) {
        if (off + 2 > b.length) return 0;
        int b0 = b[off] & 0xFF;
        int b1 = b[off + 1] & 0xFF;
        return le ? (b0 | (b1 << 8)) : ((b0 << 8) | b1);
    }

    private static long u32(byte[] b, int off, boolean le) {
        if (off + 4 > b.length) return 0;
        long b0 = b[off] & 0xFFL;
        long b1 = b[off + 1] & 0xFFL;
        long b2 = b[off + 2] & 0xFFL;
        long b3 = b[off + 3] & 0xFFL;
        return le ? (b0 | (b1 << 8) | (b2 << 16) | (b3 << 24))
                  : ((b0 << 24) | (b1 << 16) | (b2 << 8) | b3);
    }

    // ========================================================================
    // Small helpers
    // ========================================================================

    /** One resolved thumbnail pointer, before validation. */
    private static final class Candidate {
        final long offset;
        final int length;
        final String source;
        final String where;

        Candidate(long offset, int length, String source, String where) {
            this.offset = offset;
            this.length = length;
            this.source = source;
            this.where = where;
        }
    }

    /** What the IFD0 walk discovered about the ExifIFD / MakerNote chain. */
    private static final class TiffState {
        long exifIfd = -1;
        long makerNoteOffset = -1;
        long makerNoteLength = 0;
    }

    private static boolean startsWith(byte[] b, String s) {
        if (b == null || b.length < s.length()) return false;
        for (int i = 0; i < s.length(); i++) {
            if ((b[i] & 0xFF) != (s.charAt(i) & 0xFF)) return false;
        }
        return true;
    }

    private static String hex(byte[] b, int n) {
        if (b == null) return "null";
        int len = Math.min(n, b.length);
        StringBuilder sb = new StringBuilder(len * 2);
        for (int i = 0; i < len; i++) {
            sb.append(Character.forDigit((b[i] >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b[i] & 0xF, 16));
        }
        return sb.toString();
    }

    private static void debug(ServerLog log, String m) { if (log != null) log.debug(LOG_SRC, m); }
    private static void info(ServerLog log, String m)  { if (log != null) log.info(LOG_SRC, m); }

    /** Status constant → short name, for log/detail text only. */
    private static String statusName(int status) {
        if (status == ThumbnailResult.UNSUPPORTED_JPEG)   return "jpeg";
        if (status == ThumbnailResult.UNSUPPORTED_FORMAT) return "format";
        if (status == ThumbnailResult.NO_THUMBNAIL)       return "no-thumbnail";
        if (status == ThumbnailResult.IO_ERROR)           return "io-error";
        return "ok";
    }
}