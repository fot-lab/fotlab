package io.github.fotlab.pmca.iptp;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.fotlab.pmca.dcim.DcimProvider;
import io.github.fotlab.pmca.dcim.PtpObjectCatalog;
import io.github.fotlab.pmca.iptp.command.PtpCommandHandler;
import io.github.fotlab.pmca.iptp.command.opcodes.PtpStd;
import io.github.fotlab.pmca.iptp.command.transfer.PacketReader;
import io.github.fotlab.pmca.iptp.command.transfer.PacketReader.IpPacket;
import io.github.fotlab.pmca.iptp.command.transfer.PacketReader.ProtocolException;
import io.github.fotlab.pmca.iptp.command.transfer.PacketWriter;
import io.github.fotlab.pmca.lifecycle.Resource;
import io.github.fotlab.pmca.server.ServerLog;
import io.github.fotlab.pmca.state.StateStore;

/**
 * PTP/IP type-12 (single-socket) server — now an explicit {@link Resource}.
 *
 * <p>Resource contract (fixes audit A1): the ServerSocket is a FIELD, not a
 * local variable. {@link #release()} closes it, which is the only operation
 * that unblocks a thread parked in {@code ServerSocket.accept()}; interrupt
 * alone never did. All accepted client sockets are tracked and closed too.
 *
 * <p>Concurrency contract (fixes audit A2): one connection has TWO threads —
 * a reader that consumes every packet and handles CANCEL inline, and a
 * worker that executes commands. The reader stays alive while the worker is
 * blocked in {@code DataPhaseSender.stream()}, so CANCEL is no longer
 * unreachable. Only the worker writes to the socket (single writer).
 *
 * <p>Java 6 / API 10 compatible.
 */
public class PtpIpServer implements Resource {

    public static final int PTP_PORT = 15740;

    /** Callback used by the owner to feed lifecycle events into StateStore. */
    public interface ServerCallback {
        void onListening();
        void onStopped();
    }

    private static final IpPacket STOP_PACKET = new IpPacket(0, -1, new byte[0]);

    private static final byte[] OUR_GUID = new byte[16];
    static {
        OUR_GUID[0] = 0x1F;
        OUR_GUID[13] = 0x34;
        OUR_GUID[14] = 0x56;
        OUR_GUID[15] = 0x78;
    }

    private final DcimProvider provider;
    private final PtpObjectCatalog catalog;
    private final int port;
    private final ServerLog log;

    /** Injected by the owner (Service) — handlers dispatch session/txn events into it. */
    private volatile StateStore store;

    private volatile ServerCallback callback;
    private volatile boolean acquired = false;
    private final AtomicBoolean stopNotified = new AtomicBoolean(false);

    private volatile ServerSocket serverSocket;
    private volatile Thread acceptThread;
    /** All live client sockets — closed on release to unblock readers/workers. */
    private final List<Socket> clients = Collections.synchronizedList(new ArrayList<Socket>());
    /** All connection threads — interrupted on release. */
    private final List<Thread> connectionThreads = Collections.synchronizedList(new ArrayList<Thread>());

    public PtpIpServer(DcimProvider provider, PtpObjectCatalog catalog) {
        this(provider, catalog, PTP_PORT, null);
    }
    public PtpIpServer(DcimProvider provider, PtpObjectCatalog catalog, int port) {
        this(provider, catalog, port, null);
    }
    public PtpIpServer(DcimProvider provider, PtpObjectCatalog catalog, ServerLog log) {
        this(provider, catalog, PTP_PORT, log);
    }
    public PtpIpServer(DcimProvider provider, PtpObjectCatalog catalog, int port, ServerLog log) {
        this.provider = provider;
        this.catalog = catalog;
        this.port = port;
        this.log = log;
    }

    public void setCallback(ServerCallback cb) { this.callback = cb; }

    /** Called once by the owner before {@link #acquire()}; handlers need the store. */
    public void setStore(StateStore store) { this.store = store; }

    private StateStore store() {
        StateStore s = store;
        // Process-wide instance is the established singleton (Service,
        // receivers); the fallback only guards a missing owner injection.
        return s != null ? s : StateStore.getInstance();
    }

    // ========================================================================
    // Resource contract
    // ========================================================================

    public synchronized void acquire() {
        if (acquired) return;
        acquired = true;
        stopNotified.set(false);
        acceptThread = new Thread(new Runnable() {
            @Override public void run() { acceptLoop(); }
        }, "PTP/IP accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    public void release() {
        Thread accept;
        ServerSocket ss;
        synchronized (this) {
            if (!acquired) return;
            acquired = false;
            accept = acceptThread;
            acceptThread = null;
            ss = serverSocket;
            serverSocket = null;
        }
        // close() is the only reliable way out of accept().
        if (ss != null) { try { ss.close(); } catch (IOException ignored) {} }
        if (accept != null) accept.interrupt();

        synchronized (clients) {
            Iterator<Socket> it = clients.iterator();
            while (it.hasNext()) {
                try { it.next().close(); } catch (IOException ignored) {}
            }
        }
        synchronized (connectionThreads) {
            Iterator<Thread> it = connectionThreads.iterator();
            while (it.hasNext()) it.next().interrupt();
        }
        notifyStopped();
    }

    public synchronized boolean isAcquired() { return acquired; }

    private void notifyStopped() {
        if (!stopNotified.compareAndSet(false, true)) return;
        ServerCallback cb = callback;
        if (cb != null) cb.onStopped();
    }

    // ========================================================================
    // Accept loop
    // ========================================================================

    private void acceptLoop() {
        ServerSocket ss;
        try {
            ss = new ServerSocket();
            // SO_REUSEADDR before bind — same device may have a stale socket.
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(port));
        } catch (IOException ioe) {
            if (log != null) log.error("PTP", "failed to bind TCP/" + port + ": " + ioe.getMessage());
            notifyStopped();
            return;
        }

        synchronized (this) {
            serverSocket = ss;
        }
        if (!isAcquired()) {
            try { ss.close(); } catch (IOException ignored) {}
            notifyStopped();
            return;
        }
        if (log != null) log.info("PTP", "listening on TCP/" + port);
        ServerCallback cb = callback;
        if (cb != null) cb.onListening();

        try {
            while (isAcquired() && !Thread.currentThread().isInterrupted()) {
                Socket client;
                try {
                    client = ss.accept();
                } catch (IOException ioe) {
                    if (!isAcquired() || Thread.currentThread().isInterrupted()) break;
                    continue;
                }
                clients.add(client);
                Thread runner = new Thread(new ConnectionRunner(client),
                        "PTP/IP-" + client.getRemoteSocketAddress());
                runner.setDaemon(true);
                track(runner);
                runner.start();
            }
        } catch (Throwable t) {
            if (log != null) log.error("PTP", "accept loop crashed: " + t.getMessage());
        } finally {
            try { ss.close(); } catch (IOException ignored) {}
            synchronized (this) { if (serverSocket == ss) serverSocket = null; }
            notifyStopped();
        }
    }

    private void track(Thread t) {
        synchronized (connectionThreads) { connectionThreads.add(t); }
    }
    private void untrack(Thread t) {
        synchronized (connectionThreads) { connectionThreads.remove(t); }
    }

    // ========================================================================
    // Per-connection: reader + worker (CANCEL fix)
    // ========================================================================

    private final class ConnectionRunner implements Runnable {
        private final Socket socket;
        private final LinkedBlockingQueue<IpPacket> queue = new LinkedBlockingQueue<IpPacket>();
        private volatile PtpCommandHandler handler;
        private volatile Thread readerThread;
        private volatile Thread workerThread;

        ConnectionRunner(Socket s) { this.socket = s; }

        @Override public void run() {
            final String clientAddr = String.valueOf(socket.getRemoteSocketAddress());
            if (log != null) log.info("PTP", "client connected: " + clientAddr);
            try {
                socket.setSoTimeout(120000);
                final PacketReader reader = new PacketReader(socket.getInputStream());
                final PacketWriter writer = new PacketWriter(socket.getOutputStream());
                if (!doInitHandshake(reader, writer)) {
                    if (log != null) log.warn("PTP", "init handshake failed from " + clientAddr);
                    return;
                }
                if (log != null) log.info("PTP", "init handshake OK (type-12)");
                handler = new PtpCommandHandler(provider, catalog, writer, log, store());

                readerThread = new Thread(new Runnable() {
                    @Override public void run() { readerLoop(reader); }
                }, "PTP/IP-read-" + clientAddr);
                workerThread = new Thread(new Runnable() {
                    @Override public void run() { workerLoop(); }
                }, "PTP/IP-work-" + clientAddr);
                readerThread.setDaemon(true);
                workerThread.setDaemon(true);
                track(readerThread);
                track(workerThread);
                readerThread.start();
                workerThread.start();
                try { workerThread.join(); }
                catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            } catch (Throwable t) {
                if (log != null) log.error("PTP", "handler crashed: " + t.getMessage());
            } finally {
                PtpCommandHandler h = handler;
                if (h != null) h.releaseSessionIfOwner();
                closeSocket();
                untrack(Thread.currentThread());
                if (readerThread != null) untrack(readerThread);
                if (workerThread != null) untrack(workerThread);
                clients.remove(socket);
                if (log != null) log.info("PTP", "connection closed: " + clientAddr);
            }
        }

        /** Reads EVERY packet; CANCEL is consumed here, never queued. */
        private void readerLoop(PacketReader reader) {
            while (isAcquired() && !Thread.currentThread().isInterrupted()) {
                IpPacket pkt;
                try {
                    pkt = reader.readPacket();
                } catch (ProtocolException pe) {
                    if (log != null) log.error("PTP", "protocol error: " + pe.getMessage());
                    break;
                } catch (IOException ioe) {
                    if (isAcquired() && log != null) log.warn("PTP", "read error: " + ioe.getMessage());
                    break;
                }
                if (pkt == null) break;
                if (pkt.type == PtpStd.CANCEL) {
                    if (log != null) log.info("PTP", "CANCEL packet received");
                    PtpCommandHandler h = handler;
                    if (h != null) h.cancelCurrentTransaction();
                    continue;
                }
                try { queue.put(pkt); }
                catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
            }
            queue.offer(STOP_PACKET);
        }

        /** The ONLY writer. Commands execute one at a time, in arrival order. */
        private void workerLoop() {
            PtpCommandHandler h = handler;
            if (h == null) return;
            while (isAcquired() && !Thread.currentThread().isInterrupted()) {
                IpPacket pkt;
                try { pkt = queue.take(); }
                catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                if (pkt == STOP_PACKET) break;
                dispatchCommand(pkt, h);
            }
        }

        private void closeSocket() {
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    // ========================================================================
    // Protocol helpers — pure with respect to our own state (log only)
    // ========================================================================

    private boolean doInitHandshake(PacketReader reader, PacketWriter writer) {
        IpPacket pkt;
        try { pkt = reader.readPacket(); }
        catch (IOException ioe) { return false; }
        if (pkt == null || pkt.type != PtpStd.INIT_COMMAND_REQUEST) return false;

        java.io.ByteArrayInputStream bis = new java.io.ByteArrayInputStream(pkt.payload);
        io.github.fotlab.pmca.util.LittleEndianDataInputStream hdr =
                new io.github.fotlab.pmca.util.LittleEndianDataInputStream(bis);
        try {
            hdr.readLEInt();
            int peerProtoVer = hdr.readLEUShort();
            hdr.read(new byte[16]);
            hdr.read(new byte[16]);
            if (peerProtoVer != 0x0100 && log != null) {
                log.warn("PTP", "init handshake: peer protocol=0x"
                        + Integer.toHexString(peerProtoVer) + " (expected 0x0100)");
            }
        } catch (IOException ioe) {
            if (log != null) log.warn("PTP", "init handshake parse failed: " + ioe.getMessage());
            return false;
        }
        try {
            writer.writeInitCommandAck(1, OUR_GUID, "FotLab PMCA Bridge");
        } catch (IOException ioe) {
            if (log != null) log.warn("PTP", "init handshake ack failed: " + ioe.getMessage());
            return false;
        }
        return true;
    }

    private void dispatchCommand(IpPacket pkt, PtpCommandHandler handler) {
        java.io.ByteArrayInputStream bis = new java.io.ByteArrayInputStream(pkt.payload);
        io.github.fotlab.pmca.util.LittleEndianDataInputStream hdr =
                new io.github.fotlab.pmca.util.LittleEndianDataInputStream(bis);
        try {
            int tid = hdr.readLEInt();
            int opcode = hdr.readLEUShort();
            int hasDataPhaseFlag = hdr.readLEUShort();
            hdr.readLEUShort();

            java.util.ArrayList<Long> params = new java.util.ArrayList<Long>();
            while (hdr.available() >= 4) params.add(hdr.readLEUInt());
            long[] arr = new long[params.size()];
            for (int i = 0; i < params.size(); i++) arr[i] = params.get(i).longValue();

            if (log != null) log.debug("PTP", "opcode=0x" + Integer.toHexString(opcode)
                    + " tid=" + tid + " hasDataPhase=" + hasDataPhaseFlag);
            handler.handle(opcode, tid, arr, hasDataPhaseFlag);
        } catch (IOException ioe) {
            if (log != null) log.error("PTP", "command parse error: " + ioe.getMessage());
        }
    }
}
