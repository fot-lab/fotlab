package io.github.fotlab.pmca.mdns;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.Enumeration;
import java.util.Locale;

import io.github.fotlab.pmca.lifecycle.Resource;
import io.github.fotlab.pmca.server.ServerLog;

/**
 * mDNS responder for {@code _ptp._tcp.local.} on UDP/5353 — an explicit
 * {@link Resource} whose ENDPOINT, not its WiFi mode, decides when it runs.
 *
 * <p>PURELY REACTIVE: NO UNSOLICITED ANNOUNCEMENT
 * This class never broadcasts. It binds 5353, joins the group and answers the
 * queries that name us ({@code _ptp._tcp.local.},
 * {@code PMCA-iPTP._ptp._tcp.local.}, {@code fotlab-pmca.local.}).
 * Advertising on a timer was pointless here: the AP comes up long before a
 * phone attaches (seconds to minutes), so every announcement would be sent to
 * an empty link, and a client that arrives later has to ask anyway. One
 * answer per query is also what CIPA discovery actually needs, and it removes
 * the whole "first send fails with network unreachable" class of bugs — there
 * is no send until a client exists.
 *
 * <p>WHAT A CLIENT GETS BACK
 * PTR {@code _ptp._tcp.local. → PMCA-iPTP._ptp._tcp.local.},
 * SRV {@code PMCA-iPTP._ptp._tcp.local. → fotlab-pmca.local.:15740},
 * A {@code fotlab-pmca.local. → <endpoint ip>}.
 * The SRV port is the PTP/IP port ({@link #port}, 15740 by default) — never the
 * mDNS port 5353, which is only where the question itself arrived.
 *
 * <p>WHY THE ENDPOINT IS THE ONLY INPUT
 * <pre>
 *   AP  mode : Sony DirectManager GO → 192.168.122.1
 *   STA mode : DHCP                   → whatever the router handed out
 * </pre>
 * Both produce exactly one fact the responder needs — "answer with this IPv4
 * address on the interface that owns it". The state machine already models
 * that as {@code MDNS_START(ip)} on the WiFi-ready transition; this class never
 * looks at {@code WifiPhase}, so wiring STA later needs no change here.
 *
 * <p>WHY MULTICAST MEMBERSHIP (AND NOTHING ELSE)
 * A plain {@link java.net.DatagramSocket} bound to 5353 does not subscribe to
 * 224.0.0.251, so it hears no query at all — the "mDNS is broken but the IP on
 * screen works" symptom. Membership therefore IS the fix.
 *
 * <p>NO ANDROID FRAMEWORK COMPONENT
 * This class imports {@code java.*} only — no {@code android.net.*},
 * {@code android.content.*} or {@code android.os.*}. {@code WifiManager} exists
 * on the camera (PMCADemo uses it), but {@code MulticastLock} and
 * {@code CHANGE_WIFI_MULTICAST_STATE} have no precedent in
 * {@code pmca/agents/struct/PMCADEMO-API-INVENTORY.md}, and on the AP side the
 * camera IS the access point — power-save multicast filtering is a station-side
 * behaviour. So endpoint + group membership is the whole contract.
 *
 * <p>Thread model: the listener owns its own thread and works on a local
 * socket snapshot, never while holding {@code synchronized(this)}. The only
 * outbound traffic is a reply written from that listener thread.
 * Java 6 / API 10.
 */
public class MdnsAnnouncer implements Resource {

    public static final int MDNS_PORT = 5353;
    public static final String MDNS_GROUP = "224.0.0.251";
    /** mDNS messages may exceed 512 bytes; 9000 is the upper bound the spec allows. */
    public static final int MAX_PACKET = 9000;

    /** RFC 6762 recommends 120s for records that may move (we do move: AP ↔ STA). */
    private static final int RECORD_TTL_SECONDS = 120;

    /** CIPA DC-X005: PTP/IP listens on 15740. Never advertise anything else. */
    private static final int DEFAULT_PTP_PORT = 15740;

    /** Callback feeding real IO outcomes back into StateStore. */
    public interface MdnsCallback {
        void onStarted();
        void onStopped();
        /** Socket setup failed — surfaced as {@code MdnsPhase.FAILED}. */
        void onFailed(String reason);
    }

    // ========================================================================
    // Runtime state
    // ========================================================================
    private volatile MulticastSocket socket;
    private volatile Thread listenerThread;
    private volatile boolean running;
    /** True between acquire() and release(); guards a release that races a starting socket. */
    private volatile boolean acquireRequested;
    private volatile MdnsCallback callback;

    /** Interface that actually owns the advertised address — null until resolvable. */
    private NetworkInterface boundInterface;
    private InetAddress boundAddress;

    // ========================================================================
    // Configuration — data only
    // ========================================================================
    /**
     * The answer packet: PTR + SRV + A. Built on configure(), sent only in
     * response to a query — never unsolicited.
     */
    private byte[] responsePacket;
    private String instanceName = "PMCA-iPTP";
    private String hostname = "fotlab-pmca.local.";
    private int port = 15740;
    private String ip;

    private ServerLog log;
    public void setLog(ServerLog log) { this.log = log; }
    public void setCallback(MdnsCallback cb) { this.callback = cb; }

    public MdnsAnnouncer() {
    }

    /**
     * Data-only configuration — safe to call before {@link #acquire()}.
     *
     * <p>Nothing is sent here. The responder is purely reactive: a client that
     * wants us asks, and that answer is what this packet is for. Calling it
     * again while running is how an ADDRESS CHANGE is handled (STA re-connect,
     * DHCP renew, AP → STA switch): the packet is rebuilt and the socket is
     * re-subscribed on the new interface, without a STOPPED/STARTED pair.
     */
    public void configure(String instanceName, String hostname, int port, String ip) {
        boolean stopNow = false;
        boolean rebind = false;

        // The SRV record must carry the PTP/IP port the client will dial. 5353
        // (or anything else nonsensical) here would advertise the mDNS port
        // itself, which no client can connect to — refuse instead of shipping it.
        int advertisedPort = port;
        if (advertisedPort <= 0 || advertisedPort == MDNS_PORT) {
            advertisedPort = DEFAULT_PTP_PORT;
            if (log != null) {
                log.error("mDNS", "refusing to advertise port " + port
                        + " as the PTP port — using " + DEFAULT_PTP_PORT);
            }
        }

        synchronized (this) {
            boolean changed = !equalsSafe(this.ip, ip)
                    || !equalsSafe(this.instanceName, instanceName)
                    || !equalsSafe(this.hostname, hostname)
                    || this.port != advertisedPort;

            this.instanceName = instanceName;
            this.hostname = hostname;
            this.port = advertisedPort;
            this.ip = ip;

            if (!changed) return;
            if (ip == null) {
                // Endpoint withdrawn (network down): stop answering rather than
                // keep publishing a record that no longer resolves.
                stopNow = running;
            } else {
                try {
                    responsePacket = MdnsRecords.buildResponse(
                            instanceName, hostname, advertisedPort, ip, RECORD_TTL_SECONDS);
                } catch (IOException ioe) {
                    if (log != null) log.error("mDNS", "failed to build the answer: " + ioe.getMessage());
                    return;
                }
                rebind = running;
            }
        }

        // Both paths do IO (group leave/join, thread join), so they run outside
        // the lock and outside the caller's synchronized(configure) contract.
        if (stopNow) { release(); return; }
        if (rebind) rebindEndpoint(ip);
    }

    // ========================================================================
    // Resource contract
    // ========================================================================

    public void acquire() {
        boolean alreadyRunning;
        String endpoint;
        String instance;
        String host;
        int servicePort;

        synchronized (this) {
            alreadyRunning = running;
            if (alreadyRunning) {
                // Already answering: a repeated MDNS_START (endpoint refresh)
                // has nothing to do — configure() already swapped the packet.
                if (log != null) log.debug("mDNS", "already serving — MDNS_START ignored");
                return;
            }
            if (ip == null) {
                // Legitimate: the Activity acquires this Resource with the
                // rest of the scope in onResume, before any AP/STA endpoint
                // exists. log at info — this is not an error.
                if (log != null) log.info("mDNS", "no endpoint yet — waiting for AP/STA");
                return;
            }
            endpoint = ip;
            instance = instanceName;
            host = hostname;
            servicePort = port;
            acquireRequested = true;
        }

        byte[] packet;
        try {
            packet = MdnsRecords.buildResponse(instance, host, servicePort, endpoint,
                    RECORD_TTL_SECONDS);
        } catch (IOException ioe) {
            synchronized (this) { acquireRequested = false; }
            fail("build the answer packet: " + ioe.getMessage());
            return;
        }
        synchronized (this) {
            if (!acquireRequested) return;   // release() raced us
            responsePacket = packet;
        }
        startResponder();
    }

    public void release() {
        MulticastSocket local;
        Thread listener;
        NetworkInterface oldInterface;
        boolean wasActive;

        acquireRequested = false;
        synchronized (this) {
            wasActive = running || socket != null;
            running = false;
            local = socket;
            socket = null;
            listener = listenerThread;
            listenerThread = null;
            oldInterface = boundInterface;
            boundInterface = null;
            boundAddress = null;
            // The endpoint belongs to the link that just went away. Dropping it
            // means a later LifecycleScope.acquire() (onResume, radio still off)
            // cannot resurrect a responder for a stale address — the next
            // MDNS_START(ip) is what arms it again.
            ip = null;
            responsePacket = null;
        }

        if (local != null) {
            // Leave on the interface we actually joined — boundInterface is
            // already null by now, so pass the captured value explicitly.
            leaveGroupQuietly(local, oldInterface);
            // close() is the only thing that unblocks receive() immediately.
            try { local.close(); } catch (Throwable ignored) {}
        }
        if (listener != null) {
            listener.interrupt();
            try { listener.join(1500); }
            catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        }
        if (!wasActive) return;              // never started — no callback to echo
        if (log != null) log.info("mDNS", "stopped");
        MdnsCallback cb = callback;
        if (cb != null) cb.onStopped();
    }

    public synchronized boolean isAcquired() { return running; }

    // ========================================================================
    // Start / stop plumbing
    // ========================================================================

    private void startResponder() {
        MulticastSocket local = null;

        try {
            local = new MulticastSocket(null);
            // SO_REUSEADDR must be set BEFORE bind: another responder (Sony's
            // own mDNS service) may already hold UDP/5353.
            local.setReuseAddress(true);
            local.bind(new InetSocketAddress(MDNS_PORT));
            local.setTimeToLive(255);
        } catch (Throwable bindError) {
            if (local != null) { try { local.close(); } catch (Throwable ignored) {} }
            // Degraded but still useful: an ephemeral source port can still
            // receive and answer a direct query, and the log says so plainly.
            try {
                local = new MulticastSocket();
                local.setReuseAddress(true);
                local.setTimeToLive(255);
                if (log != null) log.warn("mDNS", "UDP/" + MDNS_PORT + " busy ("
                        + bindError.getMessage() + ") — answering from port "
                        + local.getLocalPort() + " (degraded)");
            } catch (Throwable fatal) {
                if (local != null) { try { local.close(); } catch (Throwable ignored) {} }
                fail("bind UDP/" + MDNS_PORT + ": " + fatal.getMessage());
                return;
            }
        }

        boolean cancelled = false;
        synchronized (this) {
            if (!acquireRequested) {
                cancelled = true;
            } else {
                socket = local;
                running = true;
            }
        }
        if (cancelled) {
            // release() landed while we were opening the socket.
            if (local != null) { try { local.close(); } catch (Throwable ignored) {} }
            MdnsCallback cb = callback;
            if (cb != null) cb.onStopped();
            return;
        }

        // Join the group and start listening. Nothing is sent here: the
        // responder speaks only after a client asks (see handleIncoming).
        ensureInterface(local);

        listenerThread = new Thread(new Runnable() {
            @Override public void run() { listenerLoop(); }
        }, "mDNS-listener");
        listenerThread.setDaemon(true);
        listenerThread.start();

        if (log != null) {
            log.info("mDNS", "listening on UDP/" + local.getLocalPort()
                    + ", PTR=" + instanceName + "._ptp._tcp.local."
                    + " target=" + hostname + " port=" + port + " ip=" + ip);
        }
        MdnsCallback cb = callback;
        if (cb != null) cb.onStarted();
    }

    private void fail(String reason) {
        if (log != null) log.error("mDNS", reason);
        MdnsCallback cb = callback;
        if (cb != null) cb.onFailed(reason);
    }

    // ========================================================================
    // Interface binding — lazy, because the address may not exist yet
    // ========================================================================

    private void ensureInterface(MulticastSocket s) {
        String ipNow;
        NetworkInterface current;
        InetAddress currentAddress;
        synchronized (this) {
            ipNow = ip;
            current = boundInterface;
            currentAddress = boundAddress;
        }
        if (ipNow == null) return;

        InetAddress addr = toAddress(ipNow);
        if (addr == null) return;

        NetworkInterface nif = null;
        boolean owns = false;
        try { nif = NetworkInterface.getByInetAddress(addr); } catch (Throwable ignored) {}
        if (nif != null) owns = true;
        else nif = resolveInterface(addr);          // best effort while the address settles
        if (nif == null) return;

        if (owns) {
            // Bound to the interface that really owns our address — done.
            if (current != null && addr.equals(currentAddress) && nif.equals(current)) return;
        } else {
            // Address not assigned to any interface yet (right after
            // GROUP_CREATE_SUCCESS). Configure once on the first usable link so
            // the socket is not idle, but keep boundAddress empty so the 1 s
            // listener tick retries and upgrades to the owning interface.
            if (current != null && nif.equals(current)) return;
        }

        try { s.setNetworkInterface(nif); } catch (Throwable ignored) {}
        joinGroupQuietly(s, nif);

        synchronized (this) {
            boundInterface = nif;
            boundAddress = owns ? addr : null;
        }
        if (log != null) {
            if (owns) log.info("mDNS", "joined group on " + nif.getName() + " ip=" + ipNow);
            else log.debug("mDNS", "best-effort interface " + nif.getName()
                    + " — " + ipNow + " not assigned yet");
        }
    }

    private void joinGroupQuietly(MulticastSocket s, NetworkInterface nif) {
        InetAddress group = groupAddress();
        if (group == null) return;
        try {
            s.joinGroup(new InetSocketAddress(group, MDNS_PORT), nif);
        } catch (Throwable modern) {
            // API 10 / older runtimes: interface-less joinGroup.
            try { s.joinGroup(group); }
            catch (Throwable legacy) {
                if (log != null) log.warn("mDNS", "joinGroup failed: " + legacy.getMessage());
            }
        }
    }

    private void leaveGroupQuietly(MulticastSocket s, NetworkInterface nif) {
        if (s == null) return;
        InetAddress group = groupAddress();
        if (group == null) return;
        try {
            if (nif != null) s.leaveGroup(new InetSocketAddress(group, MDNS_PORT), nif);
            else s.leaveGroup(group);
        } catch (Throwable ignored) {}
    }

    /**
     * Interface that owns {@code addr}; when the address is not bound yet
     * (right after GROUP_CREATE_SUCCESS) fall back to the first usable
     * non-loopback interface so the socket is at least configured.
     */
    private NetworkInterface resolveInterface(InetAddress addr) {
        try {
            NetworkInterface direct = NetworkInterface.getByInetAddress(addr);
            if (direct != null) return direct;
        } catch (Throwable ignored) {}

        try {
            Enumeration<NetworkInterface> all = NetworkInterface.getNetworkInterfaces();
            while (all != null && all.hasMoreElements()) {
                NetworkInterface nif = all.nextElement();
                if (nif == null || nif.isLoopback()) continue;
                try { if (!nif.isUp()) continue; } catch (Throwable ignored) {}
                Enumeration<InetAddress> addresses = nif.getInetAddresses();
                while (addresses != null && addresses.hasMoreElements()) {
                    InetAddress a = addresses.nextElement();
                    if (a != null && !a.isLoopbackAddress()) return nif;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** Re-subscribe on the interface that now owns {@code expectedIp}; sends nothing. */
    private void rebindEndpoint(String expectedIp) {
        MulticastSocket s;
        NetworkInterface oldInterface;
        synchronized (this) {
            if (!running) return;
            if (!equalsSafe(expectedIp, ip)) return;   // a newer configure() won
            s = socket;
            oldInterface = boundInterface;
            boundInterface = null;                     // force a re-resolve
            boundAddress = null;
        }
        if (s == null) return;
        leaveGroupQuietly(s, oldInterface);
        ensureInterface(s);
        if (log != null) log.info("mDNS", "endpoint changed → re-joined ip=" + expectedIp);
    }

    // ========================================================================
    // IO — always on a local snapshot, never while holding the lock
    // ========================================================================

    private void sendReply(MulticastSocket s, byte[] packet, InetAddress dest, int destPort) {
        if (s == null || packet == null || dest == null) return;
        try {
            s.send(new DatagramPacket(packet, packet.length, dest, destPort));
        } catch (Throwable t) {
            // UDP is best effort; a failed answer is not fatal, the client retries.
            if (log != null) log.debug("mDNS", "answer not sent: " + t.getMessage());
        }
    }

    private void listenerLoop() {
        byte[] buf = new byte[MAX_PACKET];
        while (running && !Thread.currentThread().isInterrupted()) {
            MulticastSocket local;
            synchronized (this) { local = socket; }
            if (local == null) break;
            try {
                // Periodic shutdown check; never held across a lock.
                local.setSoTimeout(1000);
                DatagramPacket dp = new DatagramPacket(buf, buf.length);
                local.receive(dp);
                int n = dp.getLength();
                if (n < DnsCodec.DNS_HEADER_SIZE) continue;
                byte[] received = new byte[n];
                System.arraycopy(buf, 0, received, 0, n);
                handleIncoming(received, dp.getAddress(), dp.getPort());
            } catch (SocketTimeoutException ste) {
                // The 1 s tick doubles as the membership retry: GROUP_CREATE
                // can land before the interface really owns the address, and
                // without this the socket would stay out of the group forever
                // (there is no announcement loop left to try again). A no-op
                // once bound.
                if (!running) break;
                ensureInterface(local);
            } catch (SocketException se) {
                if (!running) break;
            } catch (IOException ioe) {
                if (!running) break;
            }
        }
    }

    /**
     * Answers only queries that name one of OUR records. A responder that
     * replies with the full record set to every packet on the link is both
     * noisy and slow (one answer per unrelated query).
     */
    private void handleIncoming(byte[] data, InetAddress from, int fromPort) {
        try {
            DnsCodec.Header h = DnsCodec.decodeHeader(data);
            if ((h.flags & 0x8000) != 0) return;      // response, not a query
            if (h.qdCount <= 0) return;
            if (!asksForUs(data, h)) return;

            byte[] packet;
            MulticastSocket s;
            synchronized (this) {
                packet = responsePacket;
                s = socket;
            }
            if (packet == null || s == null) return;

            if (fromPort == MDNS_PORT) {
                // A real mDNS querier: the answer belongs on the group.
                InetAddress group = groupAddress();
                if (group != null) sendReply(s, packet, group, MDNS_PORT);
            } else {
                // Legacy / one-shot querier (our own fotlab probe uses an
                // ephemeral port): unicast straight back to its source port.
                sendReply(s, packet, from, fromPort);
            }
            if (log != null) log.info("mDNS", "answered query from " + from + ":" + fromPort
                    + " (SRV port " + port + ")");
        } catch (Throwable ignored) {
            // UDP best-effort; a malformed packet must never kill the listener.
        }
    }

    private boolean asksForUs(byte[] data, DnsCodec.Header h) {
        String service = "_ptp._tcp.local";
        String instance = safeLower(instanceName) + "._ptp._tcp.local";
        String host = safeLower(normalizeHostname(hostname));

        int offset = DnsCodec.DNS_HEADER_SIZE;
        for (int i = 0; i < h.qdCount; i++) {
            DnsCodec.DecodedName dn;
            try {
                dn = DnsCodec.decodeName(data, offset);
            } catch (Throwable t) {
                return false;
            }
            String name = safeLower(dn.name);
            if (service.equals(name) || instance.equals(name) || host.equals(name)) {
                return true;
            }
            // QTYPE + QCLASS follow; skip them and continue with the next question.
            offset = dn.nextOffset + 4;
            if (offset <= DnsCodec.DNS_HEADER_SIZE || offset > data.length) return false;
        }
        return false;
    }

    // ========================================================================
    // Small helpers
    // ========================================================================

    private static InetAddress groupAddress() {
        try { return InetAddress.getByName(MDNS_GROUP); }
        catch (Throwable t) { return null; }
    }

    private static InetAddress toAddress(String literal) {
        try { return InetAddress.getByName(literal); }
        catch (Throwable t) { return null; }
    }

    /** {@code fotlab-pmca} and {@code fotlab-pmca.local} mean the same host. */
    private static String normalizeHostname(String name) {
        if (name == null || name.length() == 0) return "fotlab-pmca.local";
        String n = name;
        if (n.endsWith(".")) n = n.substring(0, n.length() - 1);
        if (!n.toLowerCase(Locale.US).endsWith(".local")) n = n + ".local";
        return n;
    }

    private static String safeLower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.US);
    }

    private static boolean equalsSafe(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }
}