package io.github.fotlab.pmca.mdns;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Full DNS wire-format codec — decode inbound mDNS queries and encode our
 * mDNS announcement records. This is intentionally a zero-dependency codec;
 * pmca does not pull in any third-party DNS library (NanoHTTPD handles HTTP,
 * not DNS).
 *
 * <p>DNS name encoding per RFC 1035 §3.1: each label is a length byte
 * followed by that many bytes, terminated by a 0x00 byte. For multi-packet
 * responses the compression-pointer format (offset ← 0xC000 | 14-bit offset)
 * may appear; we only decode incoming queries so compression read support is
 * required, but we never write compression pointers ourselves.
 *
 * <p>Thread safety: all methods are static, safe to call from multiple
 * threads. Compatibility: Java 6.
 */
public final class DnsCodec {

    private DnsCodec() { /* non-instantiable */ }

    // ========================================================================
    // Encode helpers
    // ========================================================================

    /**
     * Encodes a domain name into DNS wire format.
     * Example: "io.github.fotlab.pmca.local." →
     *   02 69 6f 06 67 69 74 68 75 62 → ... 05 6c 6f 63 61 6c 00
     *   (length-prefixed labels + null terminator).
     *
     * @param name Fully qualified DNS name (dot-separated). May or may not
     *             have a trailing dot — both accepted.
     */
    public static byte[] encodeName(String name) throws IOException {
        if (name == null || name.length() == 0) {
            return new byte[]{0};
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(64);
        String trimmed = name.endsWith(".") ? name.substring(0, name.length() - 1) : name;
        for (String label : trimmed.split("\\.")) {
            if (label.length() > 63) {
                throw new IOException("DNS label too long (>63): " + label);
            }
            byte[] bytes = label.getBytes("UTF-8");
            out.write(bytes.length);
            out.write(bytes);
        }
        out.write(0); // null terminator
        return out.toByteArray();
    }

    // ========================================================================
    // Decode helpers
    // ========================================================================

    /**
     * Decodes a DNS name starting at {@code offset} in {@code buf}, following
     * compression pointers if present. Returns both the decoded string and
     * the NEW offset (after this name + any pointers we chased). Useful when
     * a compressed name jumps to a later position in the packet — we need
     * to keep parsing from where we left off.
     */
    public static DecodedName decodeName(byte[] buf, int offset) throws IOException {
        if (buf == null || offset < 0 || offset >= buf.length) {
            throw new IOException("DNS name offset out of range: " + offset);
        }
        StringBuilder sb = new StringBuilder(128);
        int pos = offset;
        boolean firstRead = true;
        boolean jumped = false;
        int origPosAfter = pos; // where we'd be if no compression pointer
        int guard = 0;          // a pointer loop must not hang the listener

        while (pos < buf.length) {
            if (++guard > 128) {
                throw new IOException("DNS name compression loop at offset " + offset);
            }
            int len = buf[pos] & 0xFF;
            if (len == 0) {
                if (firstRead) {
                    // Zero-length name → empty label (root or empty).
                    origPosAfter = pos + 1;
                }
                break;
            }
            // Compression pointer?
            if ((len & 0xC0) == 0xC0) {
                if (pos + 1 >= buf.length) {
                    throw new IOException("Truncated compression pointer at offset " + pos);
                }
                if (!jumped) origPosAfter = pos + 2;
                int pointer = ((len & 0x3F) << 8) | (buf[pos + 1] & 0xFF);
                pos = pointer;
                jumped = true;
                continue;
            }
            // Regular label
            if (pos + 1 + len > buf.length) {
                throw new IOException("Malformed DNS name at offset " + offset);
            }
            if (sb.length() > 0) sb.append('.');
            sb.append(new String(buf, pos + 1, len, "UTF-8"));
            pos += 1 + len;
        }
        if (!jumped) origPosAfter = pos + 1;
        return new DecodedName(sb.toString(), origPosAfter);
    }

    public static final class DecodedName {
        public final String name;
        /** Offset after this name (accounting for compression pointer jumps). */
        public final int nextOffset;
        public DecodedName(String name, int nextOffset) {
            this.name = name;
            this.nextOffset = nextOffset;
        }
    }

    // ========================================================================
    // mDNS header (12 bytes) — same as regular DNS
    // ========================================================================

    public static final int DNS_HEADER_SIZE = 12;

    public static byte[] encodeHeader(int transactionId, int flags,
                                      int qdCount, int anCount,
                                      int nsCount, int arCount) {
        byte[] h = new byte[DNS_HEADER_SIZE];
        java.nio.ByteBuffer.wrap(h).order(java.nio.ByteOrder.BIG_ENDIAN)
                .putShort((short) transactionId)
                .putShort((short) flags)
                .putShort((short) qdCount)
                .putShort((short) anCount)
                .putShort((short) nsCount)
                .putShort((short) arCount);
        return h;
    }

    /** Parse header fields; caller handles the rest. mDNS flags differ from
     * regular DNS — see RFC 6762 §18. */
    public static final class Header {
        public int transactionId;
        public int flags;
        public int qdCount;
        public int anCount;
        public int nsCount;
        public int arCount;
    }

    public static Header decodeHeader(byte[] buf) {
        Header h = new Header();
        java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(buf, 0, DNS_HEADER_SIZE)
                .order(java.nio.ByteOrder.BIG_ENDIAN);
        h.transactionId = bb.getShort() & 0xFFFF;
        h.flags = bb.getShort() & 0xFFFF;
        h.qdCount = bb.getShort() & 0xFFFF;
        h.anCount = bb.getShort() & 0xFFFF;
        h.nsCount = bb.getShort() & 0xFFFF;
        h.arCount = bb.getShort() & 0xFFFF;
        return h;
    }

    // ========================================================================
    // Known record types
    // ========================================================================

    public static final int TYPE_A    = 1;   // IPv4 address
    public static final int TYPE_PTR  = 12;  // Reverse pointer
    public static final int TYPE_SRV  = 33;  // Service location
    public static final int TYPE_TXT  = 16;  // TXT record
    public static final int CLASS_IN  = 1;   // Internet class

    // mDNS uses "cache flush" bit in the CLASS field — RFC 6762 §10.2
    public static final int CLASS_IN_FLUSH = 0x8001;
}
