package io.github.fotlab.pmca.dcim;

import io.github.fotlab.pmca.iptp.command.opcodes.PtpStd;

/**
 * File extension → PTP ObjectFormatCode mapping, plus MIME-type fallback.
 *
 * <p>PIMA 15740 Appendix D defines standard ObjectFormatCodes in the range
 * 0x3000–0x3FFF (bit 11 = image flag 0x0800). RAW formats are NOT in that
 * range — each vendor allocates codes in the 0xB000–0xBFFF vendor block.
 * We know ONE RAW code from real hardware testing: Sony ARW = 0xB100.
 * Everything else falls back to 0x3000 (Undefined).
 *
 * <p>This class is stateless — all data lives in static lookup tables.
 * Compatibility: Java 6 (HashMaps of explicit Integer/Integer).
 */
public final class FileTypeMapper {

    private FileTypeMapper() { /* non-instantiable */ }

    /** Extension → PTP ObjectFormatCode (lowercase keys). */
    private static final java.util.HashMap<String, Integer> FORMAT_MAP;
    /** Extension → MIME type (lowercase keys). */
    private static final java.util.HashMap<String, String> MIME_MAP;

    static {
        FORMAT_MAP = new java.util.HashMap<String, Integer>();
        MIME_MAP = new java.util.HashMap<String, String>();

        // ——— Standard formats (PIMA 15740 Appendix D) ———
        add("jpg",  PtpStd.FORMAT_JPEG,      "image/jpeg");
        add("jpeg", PtpStd.FORMAT_JPEG,      "image/jpeg");
        add("tif",  PtpStd.FORMAT_TIFF,      "image/tiff");
        add("tiff", PtpStd.FORMAT_TIFF,      "image/tiff");
        add("bmp",  PtpStd.FORMAT_BMP,       "image/bmp");
        add("gif",  PtpStd.FORMAT_GIF,       "image/gif");
        add("png",  PtpStd.FORMAT_PNG,       "image/png");
        add("heic", PtpStd.FORMAT_HEIF,      "image/heic");
        add("heif", PtpStd.FORMAT_HEIF,      "image/heif");
        add("jp2",  PtpStd.FORMAT_JPEG2000,  "image/jpeg2000");
        add("jpx",  PtpStd.FORMAT_JPEG2000_PART2, "image/jpeg2000");

        // Video (0x300D = QuickTime/ISO-BMFF family; MP4 is that container)
        add("mp4",  PtpStd.FORMAT_QUICKTIME, "video/mp4");
        add("mov",  PtpStd.FORMAT_QUICKTIME, "video/quicktime");

        // DNG — its own format code (0x3811) since the PTP extension registered it
        add("dng",  PtpStd.FORMAT_DNG,       "image/tiff");

        // ——— Vendor RAW formats (0xB000–0xBFFF) ———
        add("arw",  PtpStd.FORMAT_SONY_ARW,  "image/x-sony-arw");     // verified
        add("sr2",  PtpStd.FORMAT_SONY_ARW,  "image/x-sony-sr2");     // same container family

        // Other RAWs — no verified ObjectFormatCode; leave as Undefined
        MIME_MAP.put("cr2",  "image/x-canon-cr2");
        MIME_MAP.put("cr3",  "image/x-canon-cr3");
        MIME_MAP.put("nef",  "image/x-nikon-nef");
        MIME_MAP.put("nrw",  "image/x-nikon-nrw");
        MIME_MAP.put("raf",  "image/x-fuji-raf");
        MIME_MAP.put("rw2",  "image/x-panasonic-rw2");
        MIME_MAP.put("orf",  "image/x-olympus-orf");
    }

    private static void add(String ext, int format, String mime) {
        FORMAT_MAP.put(ext, format);
        MIME_MAP.put(ext, mime);
    }

    /** Returns PTP ObjectFormatCode for a file, falling back to 0x3000 Undefined. */
    public static int objectFormatOf(String filename) {
        String ext = lowerExt(filename);
        Integer code = FORMAT_MAP.get(ext);
        return (code == null) ? PtpStd.FORMAT_UNDEFINED : code.intValue();
    }

    /** Returns MIME type for a file, falling back to "application/octet-stream". */
    public static String mimeTypeOf(String filename) {
        String ext = lowerExt(filename);
        String mime = MIME_MAP.get(ext);
        return (mime == null) ? "application/octet-stream" : mime;
    }

    /** Extracts extension (lowercase) from filename. Returns "" if none. */
    private static String lowerExt(String filename) {
        if (filename == null) return "";
        int dot = filename.lastIndexOf('.');
        if (dot < 0 || dot == filename.length() - 1) return "";
        return filename.substring(dot + 1).toLowerCase();
    }
}
