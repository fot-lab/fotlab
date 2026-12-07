package io.github.fotlab.pmca.mdns;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketException;

import io.github.fotlab.pmca.lifecycle.Resource;
import io.github.fotlab.pmca.server.ServerLog;

/**
 * mDNS responder for _ptp._tcp.local. on UDP/5353 — an explicit {@link Resource}.
 *
 * <p>Fix A5: the listener takes a LOCAL snapshot of the socket and never
 * holds {@code synchronized(this)} while blocked in {@code receive()}.
 * {@link #release()} closes the socket first (the only thing that wakes a
 * blocking receive), then interrupts and joins the listener. No lock is
 * held across IO, so stop() cannot deadlock against the listener.
 *
 * <p>Fix A3: start is split into {@link #configure} (data only) and
 * {@link #acquire()} (IO only), so the state machine decides WHEN to start
 * and the resource just obeys.
 *
 * <p>Java 6 / API 10.
 */
public class MdnsAnnouncer implements Resource {

    public static final int MDNS_PORT = 5353;
    public static final String MDNS_GROUP = "224.0.0.251";
    public static final int MAX_PACKET = 535;

    /** Callback feeding real IO outcomes back into StateStore. */
    public interface MdnsCallback {
        void onStarted();
        void onStopped();
    }

    private volatile DatagramSocket socket;
    private volatile Thread listenerThread;
    private volatile boolean running;
    private volatile MdnsCallback callback;

    private byte[] announcementPacket;
    private String instanceName;
    private String hostname;
    private int port;
    private String ip;

    private ServerLog log;
    public void setLog(ServerLog log) { this.log = log; }
    public void setCallback(MdnsCallback cb) { this.callback = cb; }

    /** Data-only configuration — safe to call before acquire(). */
    public synchronized void configure(String instanceName, String hostname, int port, String ip) {
        this.instanceName = instanceName;
        this.hostname = hostname;
        this.port = port;
        this.ip = ip;
    }

    // ========================================================================
    // Resource contract
    // ========================================================================

    public synchronized void acquire() {
        if (running) return;
        if (ip == null) {
            if (log != null) log.error("mDNS", "acquire() refused: no IP configured");
            return;
        }
        try {
            announcementPacket = MdnsRecords.buildAnnouncement(instanceName, hostname, port, ip);
        } catch (IOException ioe) {
            if (log != null) log.error("mDNS", "failed to build announcement: " + ioe.getMessage());
            return;
        }
        final DatagramSocket local;
        try {
            // SO_REUSEADDR must be set BEFORE bind — a Sony responder may
            // already hold UDP/5353.
            local = new DatagramSocket(null);
            local.setReuseAddress(true);
            local.bind(new InetSocketAddress(MDNS_PORT));
            local.setBroadcast(true);
        } catch (SocketException ioe) {
            if (log != null) log.error("mDNS", "failed to bind UDP/" + MDNS_PORT + ": " + ioe.getMessage());
            return;
        }
        socket = local;
        running = true;
        if (log != null) log.info("mDNS", "UDP/" + MDNS_PORT + " bound, PTR=" + instanceName
                + "._ptp._tcp.local. target=" + hostname + " port=" + port + " ip=" + ip);

        sendAnnouncement(local);
        listenerThread = new Thread(new Runnable() {
            @Override public void run() { listenerLoop(local); }
        }, "mDNS-listener");
        listenerThread.setDaemon(true);
        listenerThread.start();
        MdnsCallback cb = callback;
        if (cb != null) cb.onStarted();
    }

    public void release() {
        DatagramSocket local;
        Thread listener;
        synchronized (this) {
            if (!running) return;
            running = false;
            local = socket;
            socket = null;
            listener = listenerThread;
            listenerThread = null;
        }
        // close() unblocks a receive() immediately — interrupt alone never did.
        if (local != null) { try { local.close(); } catch (Exception ignored) {} }
        if (listener != null) {
            listener.interrupt();
            try { listener.join(1500); }
            catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        }
        if (log != null) log.info("mDNS", "stopped");
        MdnsCallback cb = callback;
        if (cb != null) cb.onStopped();
    }

    public synchronized boolean isAcquired() { return running; }

    public synchronized void reannounce() {
        if (!running) return;
        if (log != null) log.info("mDNS", "re-announcing");
        sendAnnouncement(socket);
    }

    // ========================================================================
    // IO — always works on a local socket snapshot, never while holding lock
    // ========================================================================

    private void sendAnnouncement(DatagramSocket s) {
        if (announcementPacket == null || s == null) return;
        try {
            InetAddress group = InetAddress.getByName(MDNS_GROUP);
            DatagramPacket p = new DatagramPacket(announcementPacket, announcementPacket.length,
                    group, MDNS_PORT);
            s.send(p);
            if (log != null) log.debug("mDNS", "announcement sent (" + announcementPacket.length + " bytes)");
        } catch (IOException ioe) {
            if (log != null) log.warn("mDNS", "announcement send failed: " + ioe.getMessage());
        }
    }

    private void listenerLoop(final DatagramSocket local) {
        byte[] buf = new byte[MAX_PACKET];
        while (running && !Thread.currentThread().isInterrupted()) {
            try {
                local.setSoTimeout(1000); // periodic shutdown check, no shared lock
                DatagramPacket dp = new DatagramPacket(buf, buf.length);
                local.receive(dp);
                int n = dp.getLength();
                if (n < 12) continue;
                byte[] received = new byte[n];
                System.arraycopy(buf, 0, received, 0, n);
                handleIncoming(received, dp.getAddress(), dp.getPort(), local);
            } catch (SocketException se) {
                if (!running) break;
            } catch (IOException ioe) {
                if (!running) break;
            }
        }
    }

    private void handleIncoming(byte[] data, InetAddress from, int fromPort, DatagramSocket local) {
        try {
            DnsCodec.Header h = DnsCodec.decodeHeader(data);
            if ((h.flags & 0x8000) != 0) return; // response, not query
            if (h.qdCount <= 0) return;
            byte[] replyPacket = announcementPacket;
            if (replyPacket == null) return;
            DatagramPacket reply = new DatagramPacket(replyPacket, replyPacket.length, from, fromPort);
            local.send(reply);
        } catch (IOException ignored) {
            // UDP best-effort.
        }
    }
}
