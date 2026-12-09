package io.github.fotlab.pmca.thumbnail;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;

import io.github.fotlab.pmca.server.ServerLog;

/**
 * The mechanism behind every embedded-thumbnail answer: the IFD1 fast path and
 * the full ladder, for any container that carries an Exif/TIFF structure.
 *
 * <h3>Why a "TIFF base" instead of plain file offsets</h3>
 * ARW is a TIFF container whose header <em>is</em> the file header, so an IFD
 * offset is a file offset. A JPEG is not: its Exif block is an APP1 segment that
 * holds a complete TIFF structure, and every offset inside that structure is
 * measured from the TIFF header <em>inside the segment</em>. Both read the same
 * way once the base is a parameter; the two file families differ only in how
 * they find it, which is what {@link ContainerProfile} isolates
 * ({@link ArwThumbnailExtractor}: always 0; {@link JpegThumbnailExtractor}: walk
 * the APPn chain).
 *
 * <p>Every offset this class handles internally is <em>relative to the base</em>.
 * That is what makes the JPG case a parameter change rather than a second
 * implementation, and it is also why a MakerNote that stores a file-absolute
 * offset cannot be honoured from a non-zero base: the value lands
 * {@code base} bytes late, the bytes there are not {@code FF D8 FF}, and the
 * candidate is discarded by validation instead of producing garbage.
 *
 * <h3>Two entry points, one selection</h3>
 * <ul>
 *   <li>{@link #probe(File, ContainerProfile, ServerLog)} answers "is there a
 *       thumbnail, how big, which size" — what {@code GetObjectInfo} needs; it
 *       never loads the JPEG payload itself.</li>
 *   <li>{@link #read(File, ContainerProfile, ServerLog)} answers with the JPEG
 *       bytes, for {@code GetThumb}.</li>
 * </ul>
 * Both run the identical fast path + ladder + ranking, so the size reported in
 * {@code ObjectInfo.ThumbCompressedSize} is exactly the number of bytes
 * {@code GetThumb} will deliver.
 *
 * <h3>Layer 1 (fast path) and layer 2 (ladder) are independent</h3>
 * The fast path reads the TIFF header, IFD0's 2-byte entry count and its 4-byte
 * tail pointer — never IFD0's entry array — then IFD1's {@code 0x0201}/{@code
 * 0x0202} and one ≤16 KB head. A hit returns immediately. A miss does
 * <em>not</em> shorten the ladder: the ladder re-reads IFD0 in full, then IFD1,
 * then — for the ARW family only — ExifIFD and MakerNote, and ranks every
 * candidate it finds.
 *
 * <p>All reads are small {@code RandomAccessFile} seeks — the whole file is
 * never loaded, and the pixel data is never touched.
 */
final class TiffThumbnailReader {

    /** Log source tag shared by every class in this package. */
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

    /**
     * What one file family looks like to this reader — the <em>only</em> thing a
     * container has to answer.
     *
     * <p>Two questions, deliberately kept together so a new container cannot
     * answer one and forget the other:
     * <ul>
     *   <li>{@link #locate}: where the TIFF header sits (ARW: 0; JPEG: inside the
     *       Exif APP1 segment).</li>
     *   <li>{@link #makerNote}: whether the Sony MakerNote stage of the ladder
     *       applies at all (ARW: yes; JPEG: no, see below).</li>
     * </ul>
     */
    interface ContainerProfile {
        /**
         * @return absolute file offset of the TIFF header, or a negative value when
         *         this file has no TIFF structure of the expected shape
         */
        long locate(RandomAccessFile raf, long fileLen, ServerLog log, String name)
                throws IOException;

        /**
         * Whether {@code walk()} should run the {@code 0x927C → 0xB028 →
         * 0x0088/0x0089} stage for this family.
         *
         * <p>ARW answers true: that route is an ARW-family structure and it is one
         * of the two places a thumbnail pointer lives there.
         *
         * <p>JPEG answers false, for two reasons that both point the same way.
         * First, cost: the stage reads up to 64 KB of MakerNote per object, and
         * {@code GetObjectInfo} runs per object, so paying it on every JPEG for a
         * route that the Exif 1st IFD already covers is the wrong trade. Second,
         * correctness: a MakerNote pointer written as a file-absolute offset is
         * meaningless inside an APP1 segment, where every offset is relative to the
         * segment's TIFF header — honouring it would read the wrong bytes.
         *
         * <p>This is a decision, not a structural impossibility: if a real Sony JPEG
         * turns out to carry its only thumbnail behind {@code 0xB028}, flip this to
         * true for that sample and re-rank. Nothing else has to change.
         */
        boolean makerNote();
    }

    private final RandomAccessFile raf;
    private final Container c;
    private final ServerLog log;
    private final String name;

    private TiffThumbnailReader(RandomAccessFile raf, Container c, ServerLog log, String name) {
        this.raf = raf;
        this.c = c;
        this.log = log;
        this.name = name;
    }

    // ========================================================================
    // Entry points
    // ========================================================================

    /**
     * Runs the fast path + full ladder and returns the thumbnail bytes, for
     * {@code GetThumb}.
     *
     * @param file    container file (must be readable)
     * @param profile what this file family looks like
     * @param log     SystemLog sink; null is tolerated
     * @return {@link ThumbnailResult#OK} with JPEG bytes, or a failure status
     */
    static ThumbnailResult read(File file, ContainerProfile profile, ServerLog log) {
        RandomAccessFile raf = null;
        String name = (file == null) ? "?" : file.getName();
        try {
            raf = new RandomAccessFile(file, "r");
            long fileLen = raf.length();

            Container c = open(raf, profile, fileLen, log, name);
            if (!c.ok()) {
                return ThumbnailResult.fail(ThumbnailResult.IO_ERROR, c.failDetail);
            }
            return new TiffThumbnailReader(raf, c, log, name).readThumb();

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
     * Runs the same fast path + ladder but returns only the facts — no payload
     * bytes.
     *
     * <p>This is the {@code GetObjectInfo} path: it costs a handful of seeks and
     * at most one 16 KB read per candidate, so listing a folder stays affordable.
     * Never throws: a failure is reported as {@link ThumbnailFacts#absent(String)}.
     */
    static ThumbnailFacts probe(File file, ContainerProfile profile, ServerLog log) {
        RandomAccessFile raf = null;
        String name = (file == null) ? "?" : file.getName();
        try {
            raf = new RandomAccessFile(file, "r");
            long fileLen = raf.length();

            Container c = open(raf, profile, fileLen, log, name);
            if (!c.ok()) {
                return ThumbnailFacts.absent("io-error: " + c.failDetail);
            }
            return new TiffThumbnailReader(raf, c, log, name).probeThumb();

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
     * What the first 16 bytes at the base tell us: byte order and where IFD0
     * starts (relative to the base). Shared by the fast path and the ladder so the
     * header is read once.
     */
    private static final class Container {
        long base;
        boolean le;
        long ifd0;
        long fileLen;
        /** Whether the ladder's MakerNote stage applies to this family. */
        boolean makerNote;
        /** Non-null → the file is not a usable TIFF structure at this base. */
        String failDetail;

        boolean ok() { return failDetail == null; }
    }

    private static Container open(RandomAccessFile raf, ContainerProfile profile, long fileLen,
                                  ServerLog log, String name) throws IOException {
        Container c = new Container();
        c.fileLen = fileLen;
        c.makerNote = profile.makerNote();

        long base = profile.locate(raf, fileLen, log, name);
        if (base < 0) {
            c.failDetail = "no TIFF header";
            return c;
        }
        c.base = base;

        byte[] head = readAt(raf, base, 16, fileLen);
        if (head == null) {
            c.failDetail = "file shorter than TIFF header";
            return c;
        }
        if ((head[0] & 0xFF) == 'I' && (head[1] & 0xFF) == 'I') {
            c.le = true;
        } else if ((head[0] & 0xFF) == 'M' && (head[1] & 0xFF) == 'M') {
            c.le = false;
        } else {
            info(log, name + ": no TIFF byte-order mark at " + base
                    + " (" + hex(head, 2) + ")");
            c.failDetail = "not a TIFF container";
            return c;
        }

        int magic = u16(head, 2, c.le);
        if (magic != 42) {
            info(log, name + ": TIFF magic " + magic + " != 42 (base " + base + ")");
            c.failDetail = "bad TIFF magic";
            return c;
        }

        c.ifd0 = u32(head, 4, c.le);
        if (c.ifd0 <= 0 || base + c.ifd0 >= fileLen) {
            info(log, name + ": IFD0 offset " + c.ifd0 + " outside file (base " + base + ")");
            c.failDetail = "IFD0 offset out of range";
            return c;
        }
        return c;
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
     * @return IFD1's offset relative to the base, or 0 when there is none
     */
    private long ifd1Pointer() throws IOException {
        byte[] cnt = readRel(c.ifd0, 2);
        if (cnt == null) return 0;
        int n = u16(cnt, 0, c.le);
        if (n <= 0 || n > MAX_IFD_ENTRIES) return 0;

        byte[] nxt = readRel(c.ifd0 + 2 + (long) n * 12, 4);
        if (nxt == null) return 0;
        long next = u32(nxt, 0, c.le);
        return withinFile(next, 2) ? next : 0;
    }

    // ========================================================================
    // GetThumb / GetObjectInfo
    // ========================================================================

    private ThumbnailResult readThumb() throws IOException {
        // Layer 1: IFD1 alone. Nothing of IFD0 is read except the two fields
        // needed to locate IFD1 (its entry count and its next-IFD pointer).
        Candidate fast = fastIfd1();
        if (fast != null) {
            byte[] bytes = readRel(fast.offset, fast.length);
            if (bytes != null && JpegSofParser.looksLikeJpeg(bytes)) {
                return ThumbnailResult.ok(bytes, DCF_THUMB_WIDTH, DCF_THUMB_HEIGHT, true,
                        ThumbnailResult.SOURCE_IFD1, "IFD1-fast");
            }
            // The payload moved or the file changed under us; the full ladder
            // re-validates every candidate from scratch, so just fall through.
            info(name + ": IFD1 fast candidate unreadable on re-read — "
                    + "falling back to the full ladder");
        }

        Walk walk = walk();
        if (walk.failed()) {
            return ThumbnailResult.fail(walk.failStatus, walk.failDetail);
        }
        if (walk.cands.isEmpty()) {
            return ThumbnailResult.fail(ThumbnailResult.NO_THUMBNAIL,
                    "no thumbnail pointer in IFD or MakerNote");
        }

        Selection sel = select(walk.cands);
        if (sel.best == null) {
            return ThumbnailResult.fail(ThumbnailResult.NO_THUMBNAIL, sel.failDetail);
        }

        byte[] bytes = readRel(sel.best.offset, sel.best.length);
        if (bytes == null || !JpegSofParser.looksLikeJpeg(bytes)) {
            info(name + ": selected " + sel.best.source + "/" + sel.best.where
                    + " became unreadable between probe and read");
            return ThumbnailResult.fail(ThumbnailResult.IO_ERROR, "re-read failed");
        }
        return ThumbnailResult.ok(bytes, sel.w, sel.h, sel.hasSof, sel.best.source,
                sel.best.source + "/" + sel.best.where);
    }

    private ThumbnailFacts probeThumb() throws IOException {
        // Same single-pointer answer as readThumb(), so the ObjectInfo size and the
        // GetThumb payload keep coming from one and the same location.
        Candidate fast = fastIfd1();
        if (fast != null) {
            return ThumbnailFacts.present(ThumbnailFacts.PTP_FORMAT_JPEG, fast.length,
                    DCF_THUMB_WIDTH, DCF_THUMB_HEIGHT, "ifd/IFD1-fast");
        }

        Walk walk = walk();
        if (walk.failed()) {
            return ThumbnailFacts.absent(statusName(walk.failStatus) + ": " + walk.failDetail);
        }
        if (walk.cands.isEmpty()) {
            return ThumbnailFacts.absent("no pointer in IFD or MakerNote");
        }

        Selection sel = select(walk.cands);
        if (sel.best == null) {
            return ThumbnailFacts.absent(sel.failDetail);
        }
        return ThumbnailFacts.present(ThumbnailFacts.PTP_FORMAT_JPEG, sel.best.length,
                sel.w, sel.h, sel.best.source + "/" + sel.best.where);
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
    private Candidate fastIfd1() throws IOException {
        long ifd1 = ifd1Pointer();
        if (ifd1 <= 0) {
            debug(name + ": no IFD1 pointer — full ladder will run");
            return null;
        }

        Ifd dir = readIfd(ifd1, c.le);
        if (dir == null) {
            debug(name + ": IFD1 at " + ifd1 + " unreadable — full ladder will run");
            return null;
        }

        long offset = -1;
        long length = -1;
        for (int i = 0; i < dir.count; i++) {
            int o = i * 12;
            int tag = u16(dir.entries, o, c.le);
            if (tag != TAG_JPEG_OFFSET && tag != TAG_JPEG_LENGTH) continue;
            int type = u16(dir.entries, o + 2, c.le);
            long count = u32(dir.entries, o + 4, c.le);
            long raw = u32(dir.entries, o + 8, c.le);
            long value = (type == TYPE_SHORT && count == 1) ? u16(dir.entries, o + 8, c.le) : raw;
            if (tag == TAG_JPEG_OFFSET) offset = value;
            else length = value;
        }
        if (offset <= 0 || length <= 0) {
            debug(name + ": IFD1 has no 0x0201/0x0202 — full ladder will run");
            return null;
        }
        if (length > MAX_THUMB_BYTES || !withinFile(offset, (int) length)) {
            debug(name + ": IFD1 pointer " + offset + "+" + length
                    + " out of range — full ladder will run");
            return null;
        }

        int probeLen = (int) Math.min(length, SOF_PROBE_BYTES);
        byte[] head = readRel(offset, probeLen);
        if (head == null || !JpegSofParser.looksLikeJpeg(head)) {
            debug(name + ": IFD1 payload is not a JPEG — full ladder will run");
            return null;
        }
        int[] wh = JpegSofParser.readSize(head);
        if (wh == null || wh[0] <= 0 || wh[1] <= 0) {
            debug(name + ": IFD1 candidate has no parsable SOF in the first "
                    + probeLen + "B — full ladder will run");
            return null;
        }
        if (wh[0] != DCF_THUMB_WIDTH || wh[1] != DCF_THUMB_HEIGHT) {
            debug(name + ": IFD1 thumb " + wh[0] + "x" + wh[1] + " is not "
                    + DCF_THUMB_WIDTH + "x" + DCF_THUMB_HEIGHT
                    + " — full ladder will run");
            return null;
        }

        debug(name + ": IFD1 fast hit " + wh[0] + "x" + wh[1] + " len=" + length
                + " — IFD0 entries and MakerNote not read");
        return new Candidate(offset, (int) length, ThumbnailResult.SOURCE_IFD1, "IFD1-fast");
    }

    // ========================================================================
    // Layer 2 — the ladder: header → IFD0 → IFD1 → ExifIFD → MakerNote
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
    private Walk walk() throws IOException {
        Walk out = new Walk();
        boolean le = c.le;

        TiffState state = new TiffState();

        // ---- Source 1: standard IFD0 / IFD1 ------------------------------
        Ifd ifd0 = readIfd(c.ifd0, le);
        if (ifd0 == null) {
            info(name + ": IFD0 at " + c.ifd0 + " unreadable (base " + c.base + ")");
        } else {
            scanIfd(ifd0, le, "IFD0", out.cands, state);
            debug(name + ": IFD0 " + ifd0.count + " entries, "
                    + out.cands.size() + " thumbnail pointer(s)");
            if (ifd0.next > 0) {
                Ifd ifd1 = readIfd(ifd0.next, le);
                if (ifd1 == null) {
                    info(name + ": IFD1 chain pointer " + ifd0.next + " unreadable");
                } else {
                    scanIfd(ifd1, le, "IFD1", out.cands, state);
                    debug(name + ": IFD1 " + ifd1.count + " entries, "
                            + out.cands.size() + " thumbnail pointer(s)");
                }
            }
        }
        if (out.cands.isEmpty()) {
            info(name + ": no 0x0201/0x0202 in IFD0/IFD1");
        }

        // ---- Source 2: Sony MakerNote (ARW family only) -------------------
        // The switch is per container, not per file: see ContainerProfile.makerNote().
        // When it is off, the 0x927C indirection is not followed either — a JPEG pays
        // nothing at all for a route it will never use (no ExifIFD read, no 64 KB
        // MakerNote read, no three-base probing).
        if (!c.makerNote) {
            debug(name + ": MakerNote stage off for this container — IFD candidates only");
            return out;
        }

        // 0x927C lives in the ExifIFD, which IFD0 pointed at via 0x8769.
        if (state.exifIfd > 0 && state.makerNoteOffset <= 0) {
            Ifd exif = readIfd(state.exifIfd, le);
            if (exif == null) {
                info(name + ": ExifIFD at " + state.exifIfd + " unreadable");
            } else {
                scanExifForMakerNote(exif, le, state);
            }
        }
        scanMakerNote(le, state, out.cands);

        if (out.cands.isEmpty()) {
            info(name + ": MakerNote yielded no thumbnail pointer either");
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
     * comes from the IFD, not from the bytes.
     */
    private Selection select(List<Candidate> candidates) throws IOException {
        Selection sel = new Selection();

        Candidate best = null;
        int bestW = 0, bestH = 0;
        boolean bestSof = false;
        int bestEdge = Integer.MAX_VALUE;

        for (int i = 0; i < candidates.size(); i++) {
            Candidate cand = candidates.get(i);
            String label = cand.source + "/" + cand.where;

            if (cand.length <= 0 || cand.length > MAX_THUMB_BYTES) {
                info(name + ": " + label + " length " + cand.length
                        + " outside 1.." + MAX_THUMB_BYTES + ", skipped");
                continue;
            }
            if (cand.offset < 0 || !withinFile(cand.offset, cand.length)) {
                info(name + ": " + label + " range " + cand.offset + "+" + cand.length
                        + " exceeds file length " + c.fileLen + " (base " + c.base
                        + "), skipped");
                continue;
            }

            int probeLen = Math.min(cand.length, SOF_PROBE_BYTES);
            byte[] head = readRel(cand.offset, probeLen);
            if (head == null) {
                info(name + ": " + label + " unreadable at " + cand.offset);
                continue;
            }
            if (!JpegSofParser.looksLikeJpeg(head)) {
                info(name + ": " + label + " does not start with FFD8FF ("
                        + hex(head, 3) + "), skipped");
                continue;
            }

            int[] wh = JpegSofParser.readSize(head);
            boolean hasSof = wh != null && wh[0] > 0 && wh[1] > 0;
            int edge = hasSof ? Math.max(wh[0], wh[1]) : Integer.MAX_VALUE;

            debug(name + ": candidate " + label + " len=" + cand.length
                    + (hasSof ? " sof=" + wh[0] + "x" + wh[1] + " longEdge=" + edge
                              : " sof=" + (probeLen < cand.length ? "not in first " + probeLen + "B"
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
                best = cand;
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
            info(name + ": selected " + best.source + "/" + best.where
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
    private void scanIfd(Ifd ifd, boolean le, String where,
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

    private void scanMakerNote(boolean le, TiffState state, List<Candidate> out) {
        if (state.makerNoteOffset <= 0 || state.makerNoteLength < 12) {
            debug(name + ": no MakerNote (0x927C) to scan");
            return;
        }
        if (!withinFile(state.makerNoteOffset, 12)) {
            info(name + ": MakerNote offset " + state.makerNoteOffset
                    + " outside file, skipped");
            return;
        }

        int mnLen = (int) Math.min(state.makerNoteLength, MAX_MAKER_NOTE_BYTES);
        if (!withinFile(state.makerNoteOffset, mnLen)) {
            mnLen = (int) (c.fileLen - (c.base + state.makerNoteOffset));
        }
        byte[] mn;
        try {
            mn = readRel(state.makerNoteOffset, mnLen);
        } catch (IOException ioe) {
            info(name + ": MakerNote read failed — " + ioe.getMessage());
            return;
        }
        if (mn == null) {
            info(name + ": MakerNote unreadable at " + state.makerNoteOffset);
            return;
        }

        // Sony MakerNote variants all carry a 12-byte text header before the IFD.
        int ifdOffset = 0;
        String header = "bare";
        if (startsWith(mn, "SONY DSC "))         { header = "SONY DSC";    ifdOffset = 12; }
        else if (startsWith(mn, "SONY CAM "))    { header = "SONY CAM";    ifdOffset = 12; }
        else if (startsWith(mn, "SONY MOBILE"))  { header = "SONY MOBILE"; ifdOffset = 12; }
        else if (startsWith(mn, "SONY ARW "))    { header = "SONY ARW";    ifdOffset = 12; }
        debug(name + ": MakerNote header=" + header + " len=" + mnLen);

        long sonySubOffset = findSonySubIfd(mn, ifdOffset, le);
        boolean usedLe = true;
        if (sonySubOffset < 0) {
            // Byte order inside the MakerNote does not always follow the file's.
            sonySubOffset = findSonySubIfd(mn, ifdOffset, !le);
            usedLe = false;
        }
        if (sonySubOffset < 0) {
            info(name + ": MakerNote has no 0xB028 sub-IFD pointer");
            return;
        }
        debug(name + ": MakerNote 0xB028 pointer=" + sonySubOffset
                + " (offset base unknown, probing; endian=" + (usedLe ? "file" : "swapped") + ")");

        // Base candidates, most likely first: MakerNote IFD start, MakerNote start,
        // then the TIFF base (relative 0 — the file header for ARW, the APP1
        // segment's TIFF header for JPEG). A wrong base yields a non-JPEG and is
        // discarded by the caller's magic check, so trying several is safe.
        long[] bases = {
                state.makerNoteOffset + ifdOffset,
                state.makerNoteOffset,
                0L,
        };

        boolean subLe = usedLe ? le : !le;
        for (int b = 0; b < bases.length; b++) {
            long base = bases[b];
            Ifd sub;
            try {
                sub = readIfd(base + sonySubOffset, subLe);
            } catch (IOException ioe) {
                continue;
            }
            if (sub == null) continue;

            long off = -1, len = -1;
            for (int i = 0; i < sub.count; i++) {
                int o = i * 12;
                int tag = u16(sub.entries, o, subLe);
                int type = u16(sub.entries, o + 2, subLe);
                long count = u32(sub.entries, o + 4, subLe);
                long raw = u32(sub.entries, o + 8, subLe);
                long value = (type == TYPE_SHORT && count == 1)
                        ? u16(sub.entries, o + 8, subLe) : raw;
                if (tag == TAG_SONY_THUMB_OFFSET) off = value;
                else if (tag == TAG_SONY_THUMB_LENGTH) len = value;
            }
            if (off > 0 && len > 0) {
                // libraw applies the same base to the offset: `get4() + base`.
                out.add(new Candidate(base + off, (int) Math.min(len, Integer.MAX_VALUE),
                        ThumbnailResult.SOURCE_MAKERNOTE, "0xB028"));
                debug(name + ": MakerNote candidate base=" + base
                        + " offset=" + (base + off) + " len=" + len);
                return;
            }
        }
        info(name + ": MakerNote 0xB028 sub-IFD had no 0x0088/0x0089 pair");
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
    // TIFF directory reading (all offsets base-relative)
    // ========================================================================

    /** One directory: entry count, raw entry bytes (count × 12), next-IFD offset. */
    private static final class Ifd {
        int count;
        byte[] entries;
        long next;
    }

    private Ifd readIfd(long ifdPos, boolean le) throws IOException {
        byte[] cb = readRel(ifdPos, 2);
        if (cb == null) return null;
        int n = u16(cb, 0, le);
        if (n <= 0 || n > MAX_IFD_ENTRIES) return null;

        byte[] e = readRel(ifdPos + 2, n * 12);
        if (e == null) return null;

        Ifd ifd = new Ifd();
        ifd.count = n;
        ifd.entries = e;
        byte[] nb = readRel(ifdPos + 2 + (long) n * 12, 4);
        ifd.next = (nb == null) ? 0 : u32(nb, 0, le);
        return ifd;
    }

    /** True when {@code [relOffset, relOffset + len)} lies inside the file. */
    private boolean withinFile(long relOffset, int len) {
        if (relOffset < 0 || len <= 0) return false;
        long abs = c.base + relOffset;
        return abs >= 0 && abs + len <= c.fileLen;
    }

    /** Bounded positional read, addressed relative to the container's TIFF base. */
    private byte[] readRel(long relOffset, int len) throws IOException {
        if (!withinFile(relOffset, len)) return null;
        return readAt(raf, c.base + relOffset, len, c.fileLen);
    }

    /** Bounded absolute read. Returns null rather than throwing on a short file. */
    static byte[] readAt(RandomAccessFile raf, long pos, int len, long fileLen)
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
    // Small helpers — also used by the container adapters
    // ========================================================================

    /** One resolved thumbnail pointer, before validation. Offset is base-relative. */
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

    static boolean startsWith(byte[] b, String s) {
        if (b == null || b.length < s.length()) return false;
        for (int i = 0; i < s.length(); i++) {
            if ((b[i] & 0xFF) != (s.charAt(i) & 0xFF)) return false;
        }
        return true;
    }

    static String hex(byte[] b, int n) {
        if (b == null) return "null";
        int len = Math.min(n, b.length);
        StringBuilder sb = new StringBuilder(len * 2);
        for (int i = 0; i < len; i++) {
            sb.append(Character.forDigit((b[i] >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b[i] & 0xF, 16));
        }
        return sb.toString();
    }

    private void debug(String m) { if (log != null) log.debug(LOG_SRC, m); }
    private void info(String m)  { if (log != null) log.info(LOG_SRC, m); }

    static void info(ServerLog log, String m)  { if (log != null) log.info(LOG_SRC, m); }

    /** Status constant → short name, for log/detail text only. */
    private static String statusName(int status) {
        if (status == ThumbnailResult.UNSUPPORTED_FORMAT) return "format";
        if (status == ThumbnailResult.NO_THUMBNAIL)       return "no-thumbnail";
        if (status == ThumbnailResult.IO_ERROR)           return "io-error";
        return "ok";
    }
}