package io.github.fotlab.pmca.util;

/**
 * Utility for dumping raw byte arrays as hex. Useful for logging PTP/IP
 * packets on both sides (server send and client recv).
 *
 * <p>All methods are static. No dependencies besides java.lang.
 * Compatibility: Java 6.
 */
public final class HexDump {

    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    private HexDump() { /* non-instantiable */ }

    /**
     * Returns {@code len} bytes of {@code data} starting at {@code offset}
     * as a compact hex string, e.g. "46006F0074004C006100620020005000".
     */
    public static String toHex(byte[] data, int offset, int len) {
        StringBuilder sb = new StringBuilder(len * 2);
        for (int i = 0; i < len; i++) {
            int b = data[offset + i] & 0xFF;
            sb.append(HEX[b >> 4]);
            sb.append(HEX[b & 0x0F]);
        }
        return sb.toString();
    }

    /** Convenience overload for the entire array. */
    public static String toHex(byte[] data) {
        return toHex(data, 0, data.length);
    }

    /**
     * Returns a "pretty" hex+ascii dump, 16 bytes per line, with offset.
     * Example line:
     * <pre>0000: 46 00 6F 00 74 00 4C 00  61 00 62 00 20 00 50 00  F . o . t . L . a . b .   P .</pre>
     *
     * @param data the byte array to dump (may be null — returns "(null)")
     * @param max  maximum bytes to dump (0 = dump all)
     */
    public static String prettyHex(byte[] data, int max) {
        if (data == null) return "(null)";
        int len = (max == 0) ? data.length : Math.min(max, data.length);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < len; i += 16) {
            // offset
            sb.append(String.format("%04X: ", i));
            // hex (16 bytes, two columns of 8)
            for (int j = 0; j < 16; j++) {
                int idx = i + j;
                if (j == 8) sb.append(' ');
                if (idx < len) {
                    int b = data[idx] & 0xFF;
                    sb.append(HEX[b >> 4]).append(HEX[b & 0x0F]).append(' ');
                } else {
                    sb.append("   ");
                }
            }
            sb.append(' ');
            // ascii (printable or '.')
            for (int j = 0; j < 16 && (i + j) < len; j++) {
                int b = data[i + j] & 0xFF;
                sb.append((b >= 0x20 && b < 0x7F) ? (char) b : '.');
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    public static String prettyHex(byte[] data) {
        return prettyHex(data, 0);
    }
}
