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
 * PTR   _ptp._tcp.local. → PMCA-iPTP._ptp._tcp.local.   (TTL 120s, shared: no cache-flush)
 * SRV   PMCA-iPTP._ptp._tcp.local. → fotlab-pmca.local.:15740 (TTL 120s, cache-flush)
 * A     fotlab-pmca.local. → 192.168.x.x             (TTL 120s, cache-flush)
 * </pre>
 *
 * <p>Each record has a Type (PTR=12, SRV=33, A=1), Class (IN=1, plus the
 * RFC 6762 cache-flush bit on the UNIQUE records only), TTL (120s), and the
 * record-specific RDATA. The TTL is short because the advertised address moves
 * between AP (192.168.122.1) and STA (whatever DHCP assigned).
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
     * <p>PTR is a SHARED record: RFC 6762 §10.2 forbids the cache-flush bit on
     * it, and setting it (as an earlier revision did) makes conforming caches
     * discard every other instance of the same service. SRV/A are unique to
     * this host and keep the bit.
     *
     * @param serviceName e.g. "_ptp._tcp.local."
     * @param target      e.g. "PMCA-iPTP._ptp._tcp.local."
     * @param ttl         seconds (use 120 for addresses that can change)
     */
    public static byte[] encodePtr(String serviceName, String target, int ttl) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        // NAME
        out.write(DnsCodec.encodeName(serviceName));
        // TYPE (PTR = 12, big-endian uint16)
        writeBEUShort(out, DnsCodec.TYPE_PTR);
        // CLASS (IN — deliberately NO cache-flush on a shared record)
        writeBEUShort(out, DnsCodec.CLASS_IN);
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
     * @param hostname e.g. "fotlab-pmca.local."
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
    // Answer packet (PTR + SRV + A) — sent only in reply to a query
    // ========================================================================

    /**
     * Builds one mDNS answer packet containing our PTR → SRV → A chain.
     * It is only ever sent as the answer to a query that named one of our
     * records; nothing in this project broadcasts it unsolicited.
     *
     * @param instanceName instance name for the service (e.g. "PMCA-iPTP")
     * @param hostname     A-record target, with or without the ".local." suffix
     * @param port         PTP/IP port (always 15740 for CIPA standard)
     * @param ip           current IPv4 address of this device on the link
     */
    public static byte[] buildResponse(String instanceName, String hostname,
                                       int port, String ip) throws IOException {
        return buildResponse(instanceName, hostname, port, ip, 120);
    }

    public static byte[] buildResponse(String instanceName, String hostname,
                                       int port, String ip, int ttl) throws IOException {
        String ptrService = "_ptp._tcp.local.";
        // PTR target is the service instance; SRV target must be a fully
        // qualified host name — a bare label is not resolvable by a real mDNS
        // client, even though a lenient parser may accept it.
        String fullPtrTarget = instanceName + "._ptp._tcp.local.";
        String host = qualify(hostname);

        ByteArrayOutputStream out = new ByteArrayOutputStream(512);

        // 12-byte header: QR=1 + AA=1, and ID MUST be 0 in mDNS. A fixed
        // non-zero ID (0xDEAD in an earlier revision) makes strict resolvers
        // drop the packet as an unrelated DNS response.
        byte[] header = DnsCodec.encodeHeader(0, 0x8400, 0, 3, 0, 0);
        out.write(header);

        // Record 1: PTR
        out.write(encodePtr(ptrService, fullPtrTarget, ttl));
        // Record 2: SRV — uses full instance name + service as owner
        out.write(encodeSrv(fullPtrTarget, 0, 0, port, host, ttl));
        // Record 3: A
        out.write(encodeA(host, ip, ttl));

        return out.toByteArray();
    }

    /** {@code fotlab-pmca} → {@code fotlab-pmca.local.} (idempotent). */
    private static String qualify(String hostname) {
        if (hostname == null || hostname.length() == 0) return "fotlab-pmca.local.";
        String n = hostname;
        if (n.endsWith(".")) n = n.substring(0, n.length() - 1);
        if (!n.toLowerCase(java.util.Locale.US).endsWith(".local")) n = n + ".local";
        return n + ".";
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
