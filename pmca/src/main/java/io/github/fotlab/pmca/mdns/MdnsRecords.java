package io.github.fotlab.pmca.mdns;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * Constructs the mDNS records (PTR → SRV → A) that pmca publishes to
 * advertise itself as a PTP/IP service on the local network.
 *
 * <p>mDNS PTP discovery (per CIPA DC-X005 §2.3.1) uses:
 *
 * <pre>
 * PTR   _ptp._tcp.local. → pmca-bridge.local.       (TTL 3600s)
 * SRV   pmca-bridge.local. → port 15740 target       (TTL 3600s)
 * A     pmca-bridge.local. → 192.168.x.x            (TTL 3600s)
 * </pre>
 *
 * <p>Each record has a Type (PTR=12, SRV=33, A=1), Class (IN=1 + cache-flush
 * bit), TTL (3600), and the record-specific RDATA. The RFC 6762 cache-flush
 * bit (0x8000) is set in the CLASS field to make caches know this is the
 * authoritative address for that name.
 *
 * <p>Static methods — no state, all parameters passed in. Thread safe.
 * Compatibility: Java 6.
 */
public final class MdnsRecords {

    private MdnsRecords() { /* non-instantiable */ }

    // ========================================================================
    // PTR record
    // ========================================================================

    /**
     * Encodes a PTR record pointing {@code serviceName} → {@code target}.
     *
     * @param serviceName e.g. "_ptp._tcp.local."
     * @param target      e.g. "pmca-bridge.local."
     * @param ttl         seconds (use 3600 for stable addresses)
     */
    public static byte[] encodePtr(String serviceName, String target, int ttl) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        // NAME
        out.write(DnsCodec.encodeName(serviceName));
        // TYPE (PTR = 12, big-endian uint16)
        writeBEUShort(out, DnsCodec.TYPE_PTR);
        // CLASS (IN with cache-flush)
        writeBEUShort(out, DnsCodec.CLASS_IN_FLUSH);
        // TTL (uint32)
        writeBEUInt(out, ttl);

        // RDLENGTH + RDATA: just the target name
        byte[] targetName = DnsCodec.encodeName(target);
        writeBEUShort(out, targetName.length);
        out.write(targetName);

        return out.toByteArray();
    }

    // ========================================================================
    // SRV record
    // ========================================================================

    /**
     * Encodes an SRV record.
     *
     * <pre>
     * RDATA = Priority(2) | Weight(2) | Port(2) | Target (variable name)
     * </pre>
     */
    public static byte[] encodeSrv(String srvName, int priority, int weight,
                                   int port, String target, int ttl) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        out.write(DnsCodec.encodeName(srvName));
        writeBEUShort(out, DnsCodec.TYPE_SRV);
        writeBEUShort(out, DnsCodec.CLASS_IN_FLUSH);
        writeBEUInt(out, ttl);

        // RDATA: priority + weight + port + target
        byte[] targetName = DnsCodec.encodeName(target);
        int rdataLen = 6 + targetName.length;
        writeBEUShort(out, rdataLen);
        writeBEUShort(out, priority);
        writeBEUShort(out, weight);
        writeBEUShort(out, port);
        out.write(targetName);

        return out.toByteArray();
    }

    // ========================================================================
    // A record
    // ========================================================================

    /**
     * Encodes an A record.
     *
     * @param hostname e.g. "pmca-bridge.local."
     * @param ip       IPv4 address (dotted quad, e.g. "192.168.43.1")
     */
    public static byte[] encodeA(String hostname, String ip, int ttl) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(128);
        out.write(DnsCodec.encodeName(hostname));
        writeBEUShort(out, DnsCodec.TYPE_A);
        writeBEUShort(out, DnsCodec.CLASS_IN_FLUSH);
        writeBEUInt(out, ttl);

        byte[] ipBytes = parseIpv4(ip);
        if (ipBytes == null) {
            throw new IOException("Invalid IPv4 address: " + ip);
        }
        writeBEUShort(out, 4);
        out.write(ipBytes);
        return out.toByteArray();
    }

    // ========================================================================
    // Full announcement packet
    // ========================================================================

    /**
     * Builds one mDNS announcement packet containing our PTR → SRV → A chain.
     * This is what we send out on UDP 5353 when the bridge comes up.
     *
     * @param instanceName instance name for the service (e.g. "FotLab")
     * @param hostname     A-record target (e.g. "fotlab-1.local.")
     * @param port         PTP/IP port (always 15740 for CIPA standard)
     * @param ip           current IPv4 address of this device on the link
     */
    public static byte[] buildAnnouncement(String instanceName, String hostname,
                                           int port, String ip) throws IOException {
        String ptrService = "_ptp._tcp.local.";
        // instance + "_ptp._tcp.local." for full PTR target; just hostname
        // for SRV target name (per Bonjour convention).
        String fullPtrTarget = instanceName + "._ptp._tcp.local.";

        ByteArrayOutputStream out = new ByteArrayOutputStream(512);

        // 12-byte header: response bit set, NO ZRCODE, one answer of each type
        // (we put all 3 records in ANCOUNT).
        // mDNS flags: top 2 bits = QR (response=1) + OPCODE (0) + AA (authoritative=1)
        // + TC=0 + RD=0 + RA=0 + Z=0 + RCODE=0 → 0x8400
        byte[] header = DnsCodec.encodeHeader(0xDEAD, 0x8400, 0, 3, 0, 0);
        out.write(header);

        // Record 1: PTR
        out.write(encodePtr(ptrService, fullPtrTarget, 3600));
        // Record 2: SRV — uses full instance name + service as owner
        out.write(encodeSrv(fullPtrTarget, 0, 0, port, hostname, 3600));
        // Record 3: A
        out.write(encodeA(hostname, ip, 3600));

        return out.toByteArray();
    }

    // ========================================================================
    // Helpers
    // ========================================================================

    private static void writeBEUShort(ByteArrayOutputStream out, int v) {
        out.write((v >> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static void writeBEUInt(ByteArrayOutputStream out, int v) {
        out.write((v >> 24) & 0xFF);
        out.write((v >> 16) & 0xFF);
        out.write((v >> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    /** Parses "192.168.43.1" → [192, 168, 43, 1]. Returns null on bad input. */
    private static byte[] parseIpv4(String ip) {
        try {
            InetAddress addr = InetAddress.getByName(ip);
            byte[] raw = addr.getAddress();
            if (raw.length != 4) return null;
            return raw;
        } catch (UnknownHostException e) {
            return null;
        }
    }
}
