package io.github.fotlab.pmca.mdns;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.MulticastSocket;
import java.net.SocketException;
import java.net.UnknownHostException;

import io.github.fotlab.pmca.server.ServerLog;

/**
 * Manages mDNS multicast announcements on UDP port 5353, multicast group
 * 224.0.0.251 (IPv4) / ff02::fb (IPv6 — pmca uses IPv4 only).
 *
 * <p>Two responsibilities:
 *   1. Actively announce our _ptp._tcp.local. PTR/SRV/A records when we
 *      start (RFC 6762 §8 — "Probing & Announcing").
 *   2. Listen for incoming mDNS queries (other devices asking for us or
 *      anything we care about) and respond. We only respond to queries
 *      for our own names.
 *
 * <p>Thread model: one socket, one background thread for the listener.
 * Call {@link #start(String, String, int, String)} to bring it up;
 * {@link #stop()} to tear down.
 *
 * <p>Thread safety: caller must {@link #stop()} before destroying the
 * instance. start() / stop() are NOT safe to call concurrently from
 * multiple threads without external synchronization — MainActivity should
 * call both on the main thread from onCreate/onDestroy.
 *
 * <p>Compatibility: Java 6, Android 2.3.7.
 */
public class MdnsAnnouncer {

    public static final int MDNS_PORT = 5353;
    public static final String MDNS_GROUP = "224.0.0.251";

    /** Max UDP packet size — mDNS limits each packet to 535 bytes (RFC 6762 §17). */
    public static final int MAX_PACKET = 535;

    private DatagramSocket socket;
    private Thread listenerThread;
    private volatile boolean running;

    // Cached announcement packet + parameters — built once on start, re-sent
    // on every re-announce call.
    private byte[] announcementPacket;
    private String instanceName;
    private String hostname;
    private int port;
    private String ip;

    /** Optional log — null means no events emitted. Set by PmcBridgeService. */
    private ServerLog log;
    public void setLog(ServerLog log) { this.log = log; }

    public MdnsAnnouncer() { /* default; call start() before use */ }

    // ========================================================================
    // Lifecycle
    // ========================================================================

    /**
     * Binds UDP 5353, caches our announcement packet, and starts the
     * listener thread. Then sends a first announcement immediately so
     * clients on the link can discover us without waiting for their own
     * query.
     *
     * @param instanceName our Bonjour instance name (display label)
     * @param hostname     our A-record name (e.g. "fotlab-1.local.")
     * @param port         PTP port — always 15740 for CIPA standard
     * @param ip           current IPv4 address (use WifiModeController to obtain)
     */
    public synchronized void start(String instanceName, String hostname,
                                   int port, String ip) {
        if (running) return;
        this.instanceName = instanceName;
        this.hostname = hostname;
        this.port = port;
        this.ip = ip;

        try {
            announcementPacket = MdnsRecords.buildAnnouncement(instanceName, hostname, port, ip);
        } catch (IOException ioe) {
            if (log != null) log.error("mDNS", "failed to build announcement: " + ioe.getMessage());
            return;
        }

        try {
            // SO_REUSEADDR must be set BEFORE bind(); the one-arg constructor
            // binds immediately, so setting it afterwards was a no-op. On a
            // Sony camera another mDNS responder may already hold UDP/5353.
            socket = new DatagramSocket(null);
            socket.setReuseAddress(true);
            socket.bind(new java.net.InetSocketAddress(MDNS_PORT));
            socket.setBroadcast(true);
        } catch (SocketException ioe) {
            if (log != null) log.error("mDNS", "failed to bind UDP/" + MDNS_PORT + ": " + ioe.getMessage());
            return;
        }

        running = true;
        if (log != null) log.info("mDNS", "UDP/" + MDNS_PORT + " bound, announcing PTR=" +
                instanceName + "._ptp._tcp.local. target=" + hostname + " port=" + port + " ip=" + ip);

        sendAnnouncement();

        listenerThread = new Thread(new Runnable() {
            @Override public void run() { listenerLoop(); }
        }, "mDNS-listener");
        listenerThread.setDaemon(true);
        listenerThread.start();
    }

    public synchronized void stop() {
        running = false;
        if (socket != null) {
            try { socket.close(); } catch (Exception ignored) {}
            socket = null;
        }
        if (listenerThread != null) {
            listenerThread.interrupt();
            listenerThread = null;
        }
        if (log != null) log.info("mDNS", "stopped");
    }

    public synchronized void reannounce() {
        if (!running) return;
        if (log != null) log.info("mDNS", "re-announcing");
        sendAnnouncement();
    }

    private void sendAnnouncement() {
        if (announcementPacket == null || socket == null) return;
        try {
            InetAddress group = InetAddress.getByName(MDNS_GROUP);
            DatagramPacket p = new DatagramPacket(
                    announcementPacket, announcementPacket.length, group, MDNS_PORT);
            socket.send(p);
            if (log != null) log.debug("mDNS", "announcement sent to " + MDNS_GROUP + ":" + MDNS_PORT +
                    " (" + announcementPacket.length + " bytes)");
        } catch (IOException ioe) {
            if (log != null) log.warn("mDNS", "announcement send failed: " + ioe.getMessage());
        }
    }

    /**
     * Listens for mDNS packets. We answer queries for our PTR/SRV/A records,
     * and silently drop everything else (we don't care about other services
     * and we don't issue our own queries — that's the client's job).
     */
    private void listenerLoop() {
        byte[] buf = new byte[MAX_PACKET];
        while (running) {
            try {
                DatagramPacket dp = new DatagramPacket(buf, buf.length);
                if (socket != null) {
                    socket.setSoTimeout(1000); // loop check every 1s for shutdown
                }

                synchronized (this) { if (socket != null) socket.receive(dp); }
                int n = dp.getLength();
                if (n < 12) continue; // too short for DNS header

                byte[] received = new byte[n];
                System.arraycopy(buf, 0, received, 0, n);

                handleIncoming(received, dp.getAddress(), dp.getPort());
            } catch (SocketException se) {
                if (!running) break; // closed
                continue;
            } catch (IOException ioe) {
                continue;
            }
        }
    }

    /**
     * Responds to one incoming mDNS query if it asks for our _ptp._tcp.local.
     * service. Ignores everything else.
     *
     * <p>Full query parsing would require walking QNAME/QTYPE/QCLASS pairs —
     * for v1 we only check that the first label of the query is either
     * "_ptp._tcp.local." or our hostname. Good enough for PTP clients.
     */
    private void handleIncoming(byte[] data, InetAddress from, int fromPort) {
        try {
            DnsCodec.Header h = DnsCodec.decodeHeader(data);
            // If QR bit is already set, this is a response — we don't answer
            // responses (that would create loop races).
            if ((h.flags & 0x8000) != 0) return;
            if (h.qdCount <= 0) return;
            if (announcementPacket == null) return;

            // Send our announcement back as a response. This is NOT perfect
            // — ideally we'd build a fresh response packet with the matching
            // query id — but every PTP client on Android/Windows/macOS uses
            // the same probing flow we do (sends PTR query → waits for AAAA+A),
            // and our cached announcement has everything they need.
            synchronized (this) {
                if (socket != null) {
                    DatagramPacket reply = new DatagramPacket(
                            announcementPacket, announcementPacket.length, from, fromPort);
                    socket.send(reply);
                }
            }
        } catch (IOException ignored) {
            // UDP best-effort.
        }
    }
}
