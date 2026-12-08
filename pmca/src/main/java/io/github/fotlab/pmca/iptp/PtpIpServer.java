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
 * PTP/IP responder (CIPA DC-X005) — an explicit {@link Resource}.
 *
 * <p>Connection model: every accepted TCP connection is classified by its
 * first packet. {@code INIT_COMMAND_REQUEST} opens the command/data channel;
 * {@code INIT_EVENT_REQUEST} opens the event channel for a Connection Number
 * already handed out on a command channel. Both listen on the same port, as
 * the standard requires.
 *
 * <p>Resource contract (fixes audit A1): the ServerSocket is a FIELD, not a
 * local variable. {@link #release()} closes it, which is the only operation
 * that unblocks a thread parked in {@code ServerSocket.accept()}; interrupt
 * alone never did. All accepted client sockets are tracked and closed too.
 *
 * <p>Concurrency contract (fixes audit A2): the command connection has TWO
 * threads — a reader that consumes every packet and handles CANCEL inline, and
 * a worker that executes commands. The reader stays alive while the worker is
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

    /**
     * DC-X005 §2.3.2/§2.3.3 — every PTP/IP session is identified by a
     * Connection Number the responder hands out in the Init Command Ack and the
     * initiator echoes back in the Init Event Request. This map is how an
     * incoming event connection is matched to the command connection that owns
     * the session (and to the handler whose transaction a CANCEL aborts).
     */
    private final java.util.concurrent.ConcurrentHashMap<Integer, ConnectionRunner> connections =
            new java.util.concurrent.ConcurrentHashMap<Integer, ConnectionRunner>();
    /** Monotonic Connection Number allocator; 0x00000000 is never handed out. */
    private final java.util.concurrent.atomic.AtomicInteger connectionCounter =
            new java.util.concurrent.atomic.AtomicInteger(0);

    /** Responder friendly name, shown on the initiator's UI. DC-X005 caps it at 40 bytes. */
    private static final String RESPONDER_NAME = "FotLab PMCA Bridge";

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
        /** Connection Number this runner owns (command connection only; 0 = none). */
        private volatile int connectionNumber;

        ConnectionRunner(Socket s) { this.socket = s; }

        @Override public void run() {
            final String clientAddr = String.valueOf(socket.getRemoteSocketAddress());
            if (log != null) log.info("PTP", "client connected: " + clientAddr);
            try {
                socket.setSoTimeout(120000);
                final PacketReader reader = new PacketReader(socket.getInputStream());
                final PacketWriter writer = new PacketWriter(socket.getOutputStream());

                // DC-X005 §2.2: the first packet on a freshly accepted TCP
                // connection decides what the connection is for. Init Command
                // Request → command/data channel; Init Event Request → event
                // channel. Anything else is a protocol violation.
                IpPacket first;
                try {
                    first = reader.readPacket();
                } catch (IOException ioe) {
                    first = null;
                }
                if (first == null) {
                    if (log != null) log.warn("PTP", "no init packet from " + clientAddr);
                    return;
                }
                if (first.type == PtpStd.INIT_COMMAND_REQUEST) {
                    runCommandConnection(first, reader, writer, clientAddr);
                } else if (first.type == PtpStd.INIT_EVENT_REQUEST) {
                    runEventConnection(first, reader, writer, clientAddr);
                } else if (log != null) {
                    log.warn("PTP", "unexpected first packet type 0x"
                            + Integer.toHexString(first.type) + " from " + clientAddr);
                }
            } catch (Throwable t) {
                if (log != null) log.error("PTP", "handler crashed: " + t.getMessage());
            } finally {
                PtpCommandHandler h = handler;
                if (h != null) h.releaseSessionIfOwner();
                int owned = connectionNumber;
                if (owned != 0) connections.remove(Integer.valueOf(owned));
                closeSocket();
                untrack(Thread.currentThread());
                if (readerThread != null) untrack(readerThread);
                if (workerThread != null) untrack(workerThread);
                clients.remove(socket);
                if (log != null) log.info("PTP", "connection closed: " + clientAddr);
            }
        }

        /**
         * Command/data channel: acknowledge the init, then run the reader (which
         * keeps CANCEL reachable) plus the single-writer worker loop.
         */
        private void runCommandConnection(IpPacket initPkt, PacketReader reader,
                                          PacketWriter writer, String clientAddr) throws IOException {
            String clientName = readInitiatorName(initPkt.payload);
            int number = connectionCounter.incrementAndGet();
            connectionNumber = number;

            handler = new PtpCommandHandler(provider, catalog, writer, log, store());
            // Register BEFORE the ack goes out: the initiator opens the event
            // connection the instant it reads the ack, and that connection looks
            // this number up.
            connections.put(Integer.valueOf(number), this);

            writer.writeInitCommandAck(number, OUR_GUID, RESPONDER_NAME);
            if (log != null) {
                log.info("PTP", "init handshake OK (type-12) conn=" + number
                        + " initiator=\"" + clientName + "\" from " + clientAddr);
            }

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
        }

        /**
         * Event channel: validate the Connection Number, acknowledge (§2.3.4),
         * then stay resident. The initiator probes this connection and may send
         * CANCEL here instead of on the command channel (§2.7), so both are
         * handled inline. pmca pushes no events of its own.
         */
        private void runEventConnection(IpPacket initPkt, PacketReader reader,
                                        PacketWriter writer, String clientAddr) throws IOException {
            if (initPkt.payload.length < 4) {
                if (log != null) log.warn("PTP", "short init event request from " + clientAddr);
                writer.writeInitFail(PtpStd.INIT_FAIL_UNSPECIFIED);
                return;
            }
            int number = readLEInt(initPkt.payload, 0);
            ConnectionRunner owner = connections.get(Integer.valueOf(number));
            if (owner == null) {
                if (log != null) log.warn("PTP", "init event request for unknown connection number "
                        + number + " from " + clientAddr);
                writer.writeInitFail(PtpStd.INIT_FAIL_REJECTED_INITIATOR);
                return;
            }
            writer.writeInitEventAck();
            if (log != null) log.info("PTP", "event channel established conn=" + number
                    + " from " + clientAddr);

            while (isAcquired() && !Thread.currentThread().isInterrupted()) {
                IpPacket pkt;
                try {
                    pkt = reader.readPacket();
                } catch (java.net.SocketTimeoutException ste) {
                    continue;           // idle event channel — normal
                } catch (ProtocolException pe) {
                    if (log != null) log.error("PTP", "event channel protocol error: " + pe.getMessage());
                    break;
                } catch (IOException ioe) {
                    break;
                }
                if (pkt == null) break;

                if (pkt.type == PtpStd.CANCEL) {
                    if (log != null) log.info("PTP", "CANCEL received on event channel conn=" + number);
                    PtpCommandHandler h = owner.handler;
                    if (h != null) h.cancelCurrentTransaction();
                } else if (pkt.type == PtpStd.PROBE_REQUEST) {
                    // §2.3.13/§2.3.14 — an unanswered probe lets the initiator
                    // conclude the session died.
                    writer.writeProbeResponse();
                } else if (log != null) {
                    log.debug("PTP", "ignored event-channel packet type 0x"
                            + Integer.toHexString(pkt.type));
                }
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

    /**
     * Reads the Initiator Friendly Name out of an Init Command Request payload
     * (CIPA DC-X005 §2.3.1): 16-byte GUID, then a NULL-terminated UTF-16LE name,
     * then the UINT32 protocol version. Used for logging only — the name is
     * variable length, so it must be scanned, never assumed.
     */
    private String readInitiatorName(byte[] payload) {
        if (payload == null || payload.length <= 16) return "";
        StringBuilder name = new StringBuilder();
        int off = 16;
        while (off + 1 < payload.length && name.length() < 20) {
            int unit = (payload[off] & 0xFF) | ((payload[off + 1] & 0xFF) << 8);
            off += 2;
            if (unit == 0) break;
            name.append((char) unit);
        }
        // §2.3.1 — the version follows the terminator; a different major version
        // is a compatibility problem worth flagging, but not worth refusing.
        if (log != null && off + 4 <= payload.length) {
            int peerVersion = readLEInt(payload, off);
            if (peerVersion != 0 && (peerVersion >>> 16) != (PtpStd.PTP_IP_BINARY_PROTOCOL_VERSION >>> 16)) {
                log.warn("PTP", "init request: peer PTP/IP version 0x"
                        + Integer.toHexString(peerVersion) + " (we speak 0x00010000)");
            }
        }
        return name.toString();
    }

    /**
     * Splits a COMMAND_REQUEST payload exactly as CIPA DC-X005 §2.3.6 lays it
     * out — the DataPhaseInfo comes FIRST, then the operation code, then the
     * transaction id:
     * <pre>
     *   0  4  Data Phase Info (UINT32)
     *   4  2  Operation Code  (UINT16)
     *   6  4  TransactionID   (UINT32)
     *  10  n  Parameter 1..5  (UINT32 each)
     * </pre>
     * Treating offset 0 as the transaction id (and the low half of the real id
     * as a data-phase flag) made every first transaction look like a data-out
     * request and answered OPERATION_NOT_SUPPORTED.
     */
    private void dispatchCommand(IpPacket pkt, PtpCommandHandler handler) {
        byte[] payload = pkt.payload;
        if (payload == null || payload.length < 10) {
            if (log != null) log.error("PTP", "short COMMAND_REQUEST (" +
                    (payload == null ? 0 : payload.length) + " bytes)");
            return;
        }
        int dataPhaseInfo = readLEInt(payload, 0);
        int opcode = (payload[4] & 0xFF) | ((payload[5] & 0xFF) << 8);
        int tid = readLEInt(payload, 6);

        java.util.ArrayList<Long> params = new java.util.ArrayList<Long>();
        for (int off = 10; off + 4 <= payload.length; off += 4) {
            params.add(Long.valueOf(readLEInt(payload, off) & 0xFFFFFFFFL));
        }
        long[] arr = new long[params.size()];
        for (int i = 0; i < params.size(); i++) arr[i] = params.get(i).longValue();

        if (log != null) log.debug("PTP", "opcode=0x" + Integer.toHexString(opcode)
                + " tid=" + tid + " dataPhase=" + dataPhaseInfo);
        handler.handle(opcode, tid, arr, dataPhaseInfo);
    }

    /** Reads one little-endian UINT32 at {@code off}. */
    private static int readLEInt(byte[] buf, int off) {
        return (buf[off] & 0xFF)
                | ((buf[off + 1] & 0xFF) << 8)
                | ((buf[off + 2] & 0xFF) << 16)
                | ((buf[off + 3] & 0xFF) << 24);
    }
}
