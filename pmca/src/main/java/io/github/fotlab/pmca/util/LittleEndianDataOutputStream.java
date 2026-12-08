package io.github.fotlab.pmca.util;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
 * DataOutputStream wrapper that forces little-endian writes.
 *
 * Mirrors LittleEndianDataInputStream. All multi-byte write methods are
 * overridden; byte-level writes are inherited from DataOutputStream.
 *
 * <p>Compatibility: Java 6.
 */
public class LittleEndianDataOutputStream extends DataOutputStream {

    public LittleEndianDataOutputStream(OutputStream out) {
        super(out);
    }

    /** Writes a little-endian signed short (2 bytes). */
    public void writeLEShort(int v) throws IOException {
        out.write(v & 0xFF);
        out.write((v >> 8) & 0xFF);
        written += 2;
    }

    /** Writes a little-endian unsigned short (2 bytes). */
    public void writeLEUShort(int v) throws IOException {
        writeLEShort(v & 0xFFFF);
    }

    /** Writes a little-endian signed int (4 bytes). */
    public void writeLEInt(int v) throws IOException {
        out.write(v & 0xFF);
        out.write((v >> 8) & 0xFF);
        out.write((v >> 16) & 0xFF);
        out.write((v >> 24) & 0xFF);
        written += 4;
    }

    /** Writes a little-endian unsigned int (4 bytes). */
    public void writeLEUInt(long v) throws IOException {
        writeLEInt((int) (v & 0xFFFFFFFFL));
    }

    /** Writes a little-endian signed long (8 bytes). */
    public void writeLELong(long v) throws IOException {
        for (int i = 0; i < 8; i++) {
            out.write((int) ((v >> (i * 8)) & 0xFF));
        }
        written += 8;
    }

    /**
     * Writes a 0x00-terminated UTF-16LE string padded/truncated to exactly
     * {@code fixedBytes} bytes total.
     *
     * <p>PTP datasets do NOT use fixed-length strings — every string field there
     * is a counted string, see {@link #writePtpString(String)}. This helper only
     * exists for the few genuinely fixed-size string slots outside the datasets.
     */
    public void writeUtf16leFixed(String s, int fixedBytes) throws IOException {
        byte[] raw = (s + "\u0000").getBytes("UTF-16LE");
        if (raw.length > fixedBytes) {
            // Truncate — keep fixedBytes and make sure it ends with null.
            raw = new byte[fixedBytes];
            System.arraycopy(s.getBytes("UTF-16LE"), 0, raw, 0, fixedBytes - 2);
            raw[fixedBytes - 2] = 0;
            raw[fixedBytes - 1] = 0;
        }
        byte[] outBuf = new byte[fixedBytes];
        System.arraycopy(raw, 0, outBuf, 0, raw.length);
        write(outBuf);   // DataOutputStream counts these bytes for us
    }

    /**
     * Writes a PTP string (PIMA 15740 §5.1.1, type "string"): a UINT8 count of
     * UTF-16 code units INCLUDING the terminating 0x0000, followed by exactly
     * that many UTF-16LE code units. The terminator is part of the field, so a
     * 12-character name occupies 1 + 13*2 = 27 bytes.
     *
     * <p>This is the encoding of every dataset string — ObjectInfo filename and
     * dates, StorageInfo description, DeviceInfo manufacturer/model/version/
     * serial. Only VendorExtensionDesc is a fixed 64-byte field.
     */
    public void writePtpString(String s) throws IOException {
        String v = s == null ? "" : s;
        // UINT8 count caps the payload at 255 units including the terminator.
        if (v.length() > 254) v = v.substring(0, 254);
        byte[] body = (v + "\u0000").getBytes("UTF-16LE");
        out.write(body.length / 2);      // count = units incl. terminator
        out.write(body);
        written += 1 + body.length;
    }

    /**
     * Writes a 0x00-terminated ASCII string padded/truncated to exactly
     * {@code fixedBytes} bytes. Only for genuinely fixed-size ASCII slots —
     * dataset strings use {@link #writePtpString(String)}.
     */
    public void writeAsciiFixed(String s, int fixedBytes) throws IOException {
        byte[] raw = (s + "\u0000").getBytes("US-ASCII");
        if (raw.length > fixedBytes) {
            raw = new byte[fixedBytes];
            System.arraycopy(s.getBytes("US-ASCII"), 0, raw, 0, fixedBytes - 1);
            raw[fixedBytes - 1] = 0;
        }
        byte[] outBuf = new byte[fixedBytes];
        System.arraycopy(raw, 0, outBuf, 0, raw.length);
        write(outBuf);   // DataOutputStream counts these bytes for us
    }
}
