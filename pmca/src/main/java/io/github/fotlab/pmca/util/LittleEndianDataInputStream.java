package io.github.fotlab.pmca.util;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * DataInputStream wrapper that forces little-endian reads.
 *
 * Java's native DataInputStream is big-endian (network byte order), but
 * PTP/IP and PIMA 15740 packets are all little-endian. We could use
 * ByteBuffer + ByteOrder.LITTLE_ENDIAN everywhere, but that adds allocation
 * overhead. For low-level protocol parsing this wrapper is cheaper.
 *
 * <p>This is intentionally a decorator (extends DataInputStream) so it can
 * be dropped anywhere a DataInputStream is expected. All methods that read
 * multi-byte values are overridden; single-byte methods (read, readByte, etc.)
 * are inherited as-is.
 *
 * <p>Compatibility: Java 6 (no try-with-resources, no @Override on bridge
 * methods — all overrides are on concrete public methods).
 */
public class LittleEndianDataInputStream extends DataInputStream {

    public LittleEndianDataInputStream(InputStream in) {
        super(in);
    }

    /** Reads 2 bytes and interprets them as a little-endian signed short. */
    public short readLEShort() throws IOException {
        int b1 = in.read();
        int b2 = in.read();
        if ((b1 | b2) < 0) throw new java.io.EOFException();
        return (short) ((b2 << 8) | b1);
    }

    /** Reads 2 bytes and interprets them as a little-endian unsigned short. */
    public int readLEUShort() throws IOException {
        return readLEShort() & 0xFFFF;
    }

    /** Reads 4 bytes and interprets them as a little-endian signed int. */
    public int readLEInt() throws IOException {
        int b1 = in.read();
        int b2 = in.read();
        int b3 = in.read();
        int b4 = in.read();
        if ((b1 | b2 | b3 | b4) < 0) throw new java.io.EOFException();
        return (b4 << 24) | (b3 << 16) | (b2 << 8) | b1;
    }

    /** Reads 4 bytes and interprets them as a little-endian unsigned int. */
    public long readLEUInt() throws IOException {
        return readLEInt() & 0xFFFFFFFFL;
    }

    /** Reads 8 bytes and interprets them as a little-endian signed long. */
    public long readLELong() throws IOException {
        long b = 0;
        for (int i = 0; i < 8; i++) {
            int x = in.read();
            if (x < 0) throw new java.io.EOFException();
            b |= ((long) x) << (i * 8);
        }
        return b;
    }

    /**
     * Reads the exact number of bytes into a new byte array.
     * Throws EOFException if the stream ends before all bytes are available.
     */
    public byte[] readFully(int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) throw new java.io.EOFException();
            off += n;
        }
        return buf;
    }
}
