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
     * {@code fixedBytes} bytes total. PIMA 15740 ObjectInfo and DeviceInfo
     * datasets require fixed-length string fields (e.g. 55-byte ObjectFileName,
     * 15-byte CaptureDate).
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
        write(outBuf);
        written += fixedBytes;
    }

    /**
     * Writes a 0x00-terminated ASCII string padded/truncated to exactly
     * {@code fixedBytes} bytes. Used for CaptureDate / ModificationDate
     * fields in ObjectInfo (those are ASCII, not UTF-16LE).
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
        write(outBuf);
        written += fixedBytes;
    }
}
