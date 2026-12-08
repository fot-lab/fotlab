package io.github.fotlab.pmca.mdns;

import android.os.Handler;
import android.os.Looper;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.Enumeration;
import java.util.Locale;

import io.github.fotlab.pmca.lifecycle.Resource;
import io.github.fotlab.pmca.server.ServerLog;

/**
 * mDNS responder for {@code _ptp._tcp.local.} on UDP/5353 — an explicit
 * {@link Resource} whose ENDPOINT, not its WiFi mode, decides when it runs.
 *
 * <p>WHY THE ENDPOINT IS THE ONLY INPUT
 * <pre>
 *   AP  mode : Sony DirectManager GO → 192.168.122.1
 *   STA mode : WifiManager DHCP       → whatever the router handed out
 * </pre>
 * Both produce exactly one fact the responder needs — "advertise this IPv4
 * address on the interface that owns it". The state machine already models
 * that as {@code MDNS_START(ip)} on the WiFi-ready transition; this class never
 * looks at {@code WifiPhase}, so wiring STA later needs no change here.
 *
 * <p>WHY THE START IS DEFERRED AND RETRIED
 * {@code GROUP_CREATE_SUCCESS} says the group exists — not that the interface
 * already carries 192.168.122.1. Binding at that instant usually succeeds
 * (the socket is wildcard-bound) while {@code send()} still fails with
 * "Network is unreachable", and the one-shot announcement is then lost
 * forever. So the announcement is repeated with the RFC 6762 §8.3 back-off
 * (1s → 2s → … → 60s, then every 60s) and the outgoing interface is resolved
 * lazily, so the first successful send happens as soon as the address is real.
 *
 * <p>WHY MULTICAST MEMBERSHIP (AND NOTHING ELSE)
 * A plain {@link java.net.DatagramSocket} bound to 5353 does not subscribe to
 * 224.0.0.251, so it hears no query at all and discovery depends entirely on
 * the (first, unreliable) announcement — the "mDNS is broken but the IP on
 * screen works" symptom. Membership therefore IS the fix.
 *
 * <p>NO ANDROID FRAMEWORK COMPONENT
 * This class deliberately imports no {@code android.net.*} / {@code android.content.*}
 * symbol: the only runtime requirements are the JDK {@code java.net} classes the
 * platform has shipped since API 1. {@code WifiManager} exists on the camera
 * (PMCADemo uses it), but {@code MulticastLock} and
 * {@code CHANGE_WIFI_MULTICAST_STATE} have no precedent in
 * {@code pmca/agents/struct/PMCADEMO-API-INVENTORY.md}, and on the AP side the
 * camera IS the access point — power-save multicast filtering is a station-side
 * behaviour. So the endpoint + group membership is the whole contract, and the
 * same code path later serves STA without a mode switch.
 *
 * <p>Thread model: the listener owns its own thread and works on a local
 * socket snapshot, never while holding {@code synchronized(this)}. Announcement
 * retries run on the main looper and are cancelled in {@link #release()}.
 * Java 6 / API 10.
 */
public class MdnsAnnouncer implements Resource {

    public static final int MDNS_PORT = 5353;
    public static final String MDNS_GROUP = "224.0.0.251";
    /** mDNS messages may exceed 512 bytes; 9000 is the upper bound the spec allows. */
    public static final int MAX_PACKET = 9000;

    /** RFC 6762 recommends 120s for records that may move (we do move: AP ↔ STA). */
    private static final int RECORD_TTL_SECONDS = 120;

    /** RFC 6762 §8.3 back-off, then every 60s for as long as we are running. */
    private static final long[] ANNOUNCE_DELAYS_MS = {
            1000L, 2000L, 4000L, 8000L, 16000L, 32000L, 60000L
    };

    /** Callback feeding real IO outcomes back into StateStore. */
    public interface MdnsCallback {
        void onStarted();
        void onStopped();
        /** Socket/announcement setup failed — surfaced as {@code MdnsPhase.FAILED}. */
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

    private Handler handler;

    /** Interface that actually owns the advertised address — null until resolvable. */
    private NetworkInterface boundInterface;
    private InetAddress boundAddress;

    private int announceStep;

    // ========================================================================
    // Configuration — data only
    // ========================================================================
    private byte[] announcementPacket;
    private String instanceName = "FotLab";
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
     * <p>Calling it again while running is how an ADDRESS CHANGE is handled
     * (STA re-connect, DHCP renew, AP → STA switch): the packet is rebuilt and
     * the answer is re-sent on the new interface. The listener keeps running,
     * so the state machine never sees a spurious STOPPED/STARTED pair.
     */
    public synchronized void configure(String instanceName, String hostname, int port, String ip) {
        boolean changed = !equalsSafe(this.ip, ip)
                || !equalsSafe(this.instanceName, instanceName)
                || !equalsSafe(this.hostname, hostname)
                || this.port != port;

        this.instanceName = instanceName;
        this.hostname = hostname;
        this.port = port;
        this.ip = ip;

        if (!changed) return;
        if (ip == null) {
            // Endpoint withdrawn (network down): stop advertising rather than
            // keep publishing a record that no longer resolves.
            if (running) postStopForEndpointLoss();
            return;
        }
        try {
            announcementPacket = MdnsRecords.buildAnnouncement(
                    instanceName, hostname, port, ip, RECORD_TTL_SECONDS);
        } catch (IOException ioe) {
            if (log != null) log.error("mDNS", "failed to build announcement: " + ioe.getMessage());
            return;
        }
        if (running) {
            final String newIp = ip;
            post(new Runnable() {
                @Override public void run() { rebindAndAnnounce(newIp); }
            });
        }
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
                endpoint = null; instance = null; host = null; servicePort = 0;
            } else {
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
        }

        if (alreadyRunning) {
            // A fresh MDNS_START means "make sure the record is on the wire",
            // not "restart the responder".
            reannounce();
            return;
        }

        byte[] packet;
        try {
            packet = MdnsRecords.buildAnnouncement(instance, host, servicePort, endpoint,
                    RECORD_TTL_SECONDS);
        } catch (IOException ioe) {
            synchronized (this) { acquireRequested = false; }
            fail("build announcement: " + ioe.getMessage());
            return;
        }
        synchronized (this) {
            if (!acquireRequested) return;   // release() raced us
            announcementPacket = packet;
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
            announcementPacket = null;
        }

        Handler h = handler;
        if (h != null) h.removeCallbacks(announceTick);
        announceStep = 0;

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

    /** Re-send the current announcement without touching the socket. */
    public void reannounce() {
        MulticastSocket s;
        byte[] packet;
        synchronized (this) {
            if (!running) return;
            s = socket;
            packet = announcementPacket;
        }
        if (s == null || packet == null) return;
        ensureInterface(s);
        sendAnnouncement(s, packet);
        if (log != null) log.debug("mDNS", "re-announced");
    }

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
            // announce and answer direct queries, and the log says so plainly.
            try {
                local = new MulticastSocket();
                local.setReuseAddress(true);
                local.setTimeToLive(255);
                if (log != null) log.warn("mDNS", "UDP/" + MDNS_PORT + " busy ("
                        + bindError.getMessage() + ") — announcing from port "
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
                announceStep = 0;
            }
        }
        if (cancelled) {
            // release() landed while we were opening the socket.
            if (local != null) { try { local.close(); } catch (Throwable ignored) {} }
            MdnsCallback cb = callback;
            if (cb != null) cb.onStopped();
            return;
        }

        ensureInterface(local);
        sendAnnouncement(local, announcementPacketSnapshot());
        scheduleAnnouncements();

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

    private void postStopForEndpointLoss() {
        post(new Runnable() {
            @Override public void run() { release(); }
        });
    }

    // ========================================================================
    // Announcement scheduling
    // ========================================================================

    private final Runnable announceTick = new Runnable() {
        @Override public void run() {
            MulticastSocket s;
            byte[] packet;
            synchronized (MdnsAnnouncer.this) {
                if (!running) return;
                s = socket;
                packet = announcementPacket;
            }
            if (s == null) return;

            // The interface may only now own the address — this is the retry
            // that turns the first "Network is unreachable" into a real send.
            ensureInterface(s);
            sendAnnouncement(s, packet);

            long delay;
            if (announceStep < ANNOUNCE_DELAYS_MS.length) {
                delay = ANNOUNCE_DELAYS_MS[announceStep++];
            } else {
                delay = ANNOUNCE_DELAYS_MS[ANNOUNCE_DELAYS_MS.length - 1];
            }
            Handler h = handler;
            if (h != null) h.postDelayed(this, delay);
        }
    };

    private void scheduleAnnouncements() {
        Handler h = handler();
        if (h == null) return;
        h.removeCallbacks(announceTick);
        h.postDelayed(announceTick, ANNOUNCE_DELAYS_MS[0]);
    }

    private void post(Runnable r) {
        Handler h = handler();
        if (h != null) h.post(r); else r.run();
    }

    private synchronized Handler handler() {
        if (handler == null) {
            try { handler = new Handler(Looper.getMainLooper()); }
            catch (Throwable t) { handler = null; }
        }
        return handler;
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
        if (current != null && addr.equals(currentAddress)) return;

        NetworkInterface nif = resolveInterface(addr);
        if (nif == null) return;

        try { s.setNetworkInterface(nif); } catch (Throwable ignored) {}
        joinGroupQuietly(s, nif);

        synchronized (this) {
            boundInterface = nif;
            boundAddress = addr;
        }
        if (log != null) log.info("mDNS", "bound to " + nif.getName() + " ip=" + ipNow);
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

    private void rebindAndAnnounce(String expectedIp) {
        MulticastSocket s;
        byte[] packet;
        NetworkInterface oldInterface;
        synchronized (this) {
            if (!running) return;
            if (!equalsSafe(expectedIp, ip)) return;   // a newer configure() won
            s = socket;
            packet = announcementPacket;
            oldInterface = boundInterface;
            boundInterface = null;                     // force a re-resolve
            boundAddress = null;
        }
        if (s == null) return;
        leaveGroupQuietly(s, oldInterface);
        ensureInterface(s);
        sendAnnouncement(s, packet);
        if (log != null) log.info("mDNS", "endpoint changed → re-announced ip=" + expectedIp);
    }

    // ========================================================================
    // IO — always on a local snapshot, never while holding the lock
    // ========================================================================

    private synchronized byte[] announcementPacketSnapshot() { return announcementPacket; }

    private void sendAnnouncement(MulticastSocket s, byte[] packet) {
        if (s == null || packet == null) return;
        InetAddress group = groupAddress();
        if (group == null) return;
        try {
            DatagramPacket p = new DatagramPacket(packet, packet.length, group, MDNS_PORT);
            s.send(p);
            if (log != null) log.debug("mDNS", "announcement sent (" + packet.length + " bytes)");
        } catch (Throwable t) {
            // Best effort: the retry loop is exactly for this case.
            if (log != null) log.debug("mDNS", "announcement not sent yet: " + t.getMessage());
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

            byte[] replyPacket;
            synchronized (this) { replyPacket = announcementPacket; }
            if (replyPacket == null) return;

            if (fromPort == MDNS_PORT) {
                // A real mDNS querier: the answer belongs on the group.
                InetAddress group = groupAddress();
                MulticastSocket s;
                synchronized (this) { s = socket; }
                if (group != null && s != null) {
                    s.send(new DatagramPacket(replyPacket, replyPacket.length, group, MDNS_PORT));
                }
            } else {
                // Legacy / one-shot querier (our own fotlab probe uses an
                // ephemeral port): unicast straight back to its source port.
                MulticastSocket s;
                synchronized (this) { s = socket; }
                if (s != null) {
                    s.send(new DatagramPacket(replyPacket, replyPacket.length, from, fromPort));
                }
            }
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