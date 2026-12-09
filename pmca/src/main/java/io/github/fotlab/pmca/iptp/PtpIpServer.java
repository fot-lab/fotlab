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
 * threads — a reader that consumes every packet and resolves the channel-level
 * packets inline (CANCEL, PROBE), and a worker that executes commands. The
 * reader stays alive while the worker is blocked in
 * {@code DataPhaseSender.stream()}, so CANCEL and PROBE stay reachable during a
 * long transfer. Two write sites therefore exist (worker + reader), and
 * {@link PacketWriter} serialises them per packet so frames never interleave.
 *
 * <p>Packet routing is closed by design: the command/data channel accepts only
 * Command Request, Cancel and Probe Request; the event channel accepts only
 * Cancel and Probe Request. Any other type is a protocol violation and ends the
 * connection rather than being guessed at.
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

    /**
     * How long a freshly accepted TCP connection may stay silent before its
     * first packet. §2.2.3.1 has the initiator send the Init Command Request
     * "immediately" after the TCP connect completes, so anything this quiet is
     * not a PTP/IP peer (port scan, stale socket) and the thread is reclaimed.
     * Once the first packet has been classified the deadline is removed — see
     * {@code run()} and {@link #applySteadyStateSocketOptions(Socket)}.
     */
    private static final int HANDSHAKE_TIMEOUT_MS = 60000;

    /**
     * How many COMMAND_REQUESTs may wait for the worker before the reader stops
     * accepting them.
     *
     * <p>PTP runs one transaction at a time inside a session (§1.6.4), so a
     * conforming initiator never has more than one command outstanding; a deeper
     * backlog means the peer is pipelining, and buffering its work without limit
     * would only turn a protocol misuse into memory growth.
     *
     * <p>The gate must never make the reader wait: PROBE_REQUEST and CANCEL are
     * served on that same thread, and §2.3.13 requires a probe answer even while
     * a transfer is running. So the excess is <em>refused</em> instead of
     * queued — answered `DEVICE_BUSY` (0x2019, a standard response code) and then
     * dropped before it enters the queue. That keeps every TransactionID owed
     * exactly one response: dropping a command after answering it is legal,
     * dropping a queued command unanswered is not.
     *
     * <p>The value is deliberately small: it only absorbs a short burst from a
     * peer that pipelines slightly faster than we drain, it is not a work
     * buffer. The refusal happens before the enqueue, so the queue can never
     * hold more than this — there is no unused headroom above the limit.
     */
    private static final int MAX_PENDING_COMMANDS = 5;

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

    /**
     * Port the accept loop is actually bound to — the number the camera's LCD
     * shows next to "PTP:". Before the socket exists (or after it closed) this
     * reports the configured port, so the UI never has to render "--".
     */
    public int listenPort() {
        ServerSocket ss = serverSocket;
        return ss != null ? ss.getLocalPort() : port;
    }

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

    /**
     * Removes the handshake read deadline from a channel that has been
     * identified as PTP/IP.
     *
     * <p>PTP/IP has no idle timeout. §2.2.3.2 keeps an inactive connection alive
     * with TCP KeepAlive (which this responder enables), and §2.5 only counts a
     * transport timeout <em>inside an active transaction</em> as a lost
     * connection. A session may legitimately say nothing for hours — the
     * initiator probes whichever channel it likes, whenever it likes — so a read
     * deadline would close healthy sessions. Blocking reads still return the
     * moment the peer closes (EOF) or a socket is closed by {@code release()} or
     * by the connection's own shutdown path.
     */
    private static void applySteadyStateSocketOptions(Socket socket) {
        try {
            socket.setSoTimeout(0);
        } catch (IOException ignored) {
            // A socket that refuses the change is still usable; the handshake
            // deadline is the only thing that would remain in effect.
        }
    }

    // ========================================================================
    // Per-connection: reader + worker (CANCEL fix)
    // ========================================================================

    private final class ConnectionRunner implements Runnable {
        private final Socket socket;
        /** Bounded on purpose — see {@link PtpIpServer#MAX_PENDING_COMMANDS}. */
        private final LinkedBlockingQueue<IpPacket> queue =
                new LinkedBlockingQueue<IpPacket>(MAX_PENDING_COMMANDS);
        private volatile PtpCommandHandler handler;
        /** Writer of this connection — shared by the worker and the reader (Probe). */
        private volatile PacketWriter writer;
        private volatile Thread readerThread;
        private volatile Thread workerThread;
        /** Connection Number this runner owns (command connection only; 0 = none). */
        private volatile int connectionNumber;
        /** True once an event connection has been associated with this Connection Number. */
        private boolean eventAttached;
        /**
         * The other TCP channel of the same PTP/IP connection: seen from the
         * command channel it is the event channel, seen from the event channel it
         * is the command channel that claimed it. Null until the pair is made.
         * §2.2.3.3 / §2.5 — the two channels live and die together.
         */
        private volatile ConnectionRunner paired;

        ConnectionRunner(Socket s) { this.socket = s; }

        @Override public void run() {
            final String clientAddr = String.valueOf(socket.getRemoteSocketAddress());
            if (log != null) log.info("PTP", "client connected: " + clientAddr);
            try {
                // §2.2.3.2 — a PTP/IP TCP connection is required to run with
                // KeepAlive on and Nagle disabled: the protocol is a tight
                // request/response exchange, and delayed small packets are the
                // classic reason a camera session appears to stall.
                socket.setKeepAlive(true);
                socket.setTcpNoDelay(true);
                // Only the handshake has a deadline: the initiator must speak
                // first. Once the connection is identified as a PTP/IP channel
                // the deadline goes away (see the call after readPacket below).
                socket.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
                final PacketReader reader = new PacketReader(socket.getInputStream());
                final PacketWriter writer = new PacketWriter(socket.getOutputStream());
                this.writer = writer;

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
                // Steady state from here on: no read deadline. §2.2.3.2 leaves
                // inactivity detection to TCP KeepAlive, and §2.5 counts only a
                // transport timeout inside an active transaction as a loss. A
                // quiet but healthy session is normal — the initiator keeps it
                // alive with Probe Requests, on either channel, and may be busy
                // elsewhere for as long as it likes.
                applySteadyStateSocketOptions(socket);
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
                // Closes this channel and, if one is associated, its partner:
                // a command channel that ends must take the event channel with
                // it, exactly as the event channel already took the command
                // channel (§2.2.3.3 / §2.5).
                shutdown();
                untrack(Thread.currentThread());
                if (readerThread != null) untrack(readerThread);
                if (workerThread != null) untrack(workerThread);
                clients.remove(socket);
                if (log != null) log.info("PTP", "connection closed: " + clientAddr);
            }
        }

        /**
         * Command/data channel: acknowledge the init, then run the reader (which
         * keeps CANCEL and PROBE reachable) plus the worker that executes
         * commands one at a time.
         */
        private void runCommandConnection(final IpPacket initPkt, final PacketReader reader,
                                          PacketWriter writer, String clientAddr) throws IOException {
            // §2.3.1 — Initiator GUID(16) + NUL-terminated friendly name +
            // Protocol Version(4). A payload that cannot hold all three is not
            // an Init Command Request and must be refused, not half-accepted.
            byte[] initPayload = initPkt.payload;
            if (initPayload == null || initPayload.length < 16 + 2 + 4) {
                if (log != null) log.warn("PTP", "malformed init command request ("
                        + (initPayload == null ? 0 : initPayload.length)
                        + " bytes) from " + clientAddr);
                writer.writeInitFail(PtpStd.INIT_FAIL_UNSPECIFIED);
                return;
            }
            // §3 — the version is the LAST field, after the variable-length
            // name, so it is read from the end of the packet; a major version we
            // do not implement means we must not pretend to speak it.
            int peerVersion = readLEInt(initPayload, initPayload.length - 4);
            if ((peerVersion >>> 16) != (PtpStd.PTP_IP_BINARY_PROTOCOL_VERSION >>> 16)) {
                if (log != null) log.warn("PTP", "init from " + clientAddr
                        + ": unsupported PTP/IP version 0x" + Integer.toHexString(peerVersion)
                        + " (this responder speaks 0x00010000)");
                writer.writeInitFail(PtpStd.INIT_FAIL_REJECTED_INITIATOR);
                return;
            }
            String clientName = readInitiatorName(initPayload);
            int number = connectionCounter.incrementAndGet();
            connectionNumber = number;

            handler = new PtpCommandHandler(connectionNumber, provider, catalog, writer, log, store());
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
        private void runEventConnection(final IpPacket initPkt, final PacketReader reader,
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
            // §2.3.3 — the Connection Number associates exactly one event
            // connection with the command connection; a second Init Event
            // Request for the same number is a duplicate and is refused.
            if (!owner.claimEventChannel(this)) {
                if (log != null) log.warn("PTP", "duplicate init event request for connection number "
                        + number + " from " + clientAddr);
                writer.writeInitFail(PtpStd.INIT_FAIL_REJECTED_INITIATOR);
                return;
            }
            try {
                writer.writeInitEventAck();
            } catch (IOException ioe) {
                // The claim must not outlive an ack that never reached the
                // initiator: the Connection Number would stay bound to an event
                // channel that does not exist, and every retry would be refused
                // as a duplicate for the rest of the session.
                owner.releaseEventChannel(this);
                throw ioe;
            }
            if (log != null) log.info("PTP", "event channel established conn=" + number
                    + " from " + clientAddr);

            while (isAcquired() && !Thread.currentThread().isInterrupted()) {
                IpPacket pkt;
                try {
                    pkt = reader.readPacket();
                } catch (ProtocolException pe) {
                    if (log != null) log.error("PTP", "event channel protocol error: " + pe.getMessage());
                    break;
                } catch (IOException ioe) {
                    // No read deadline here (§2.2.3.2): the channel is either
                    // carrying traffic, idle-but-covered-by-KeepAlive, or closed.
                    break;
                }
                if (pkt == null) break;

                if (pkt.type == PtpStd.CANCEL) {
                    int tid = (pkt.payload != null && pkt.payload.length >= 4)
                            ? readLEInt(pkt.payload, 0) : -1;
                    if (log != null) log.info("PTP", "CANCEL received on event channel conn="
                            + number + " tid=" + tid);
                    PtpCommandHandler h = owner.handler;
                    if (h != null) h.cancelCurrentTransaction(tid);
                } else if (pkt.type == PtpStd.PROBE_REQUEST) {
                    // §2.3.13/§2.3.14 — an unanswered probe lets the initiator
                    // conclude the session died.
                    writer.writeProbeResponse();
                } else {
                    if (log != null) log.error("PTP", "unexpected packet type 0x"
                            + Integer.toHexString(pkt.type) + " on event channel — closing");
                    break;
                }
            }

            // §2.2.3.3 / §2.5 — losing either channel ends the PTP/IP connection,
            // so the command connection is torn down with the event channel.
            if (log != null) log.info("PTP", "event channel ended — closing PTP/IP connection conn=" + number);
            owner.shutdown();
        }

        /**
         * §2.3.3 — a Connection Number may own only one event channel. The
         * claim is provisional: it is rolled back by {@link #releaseEventChannel}
         * if the Init Event Ack never reaches the initiator.
         */
        private synchronized boolean claimEventChannel(ConnectionRunner eventRunner) {
            if (eventAttached) return false;
            eventAttached = true;
            paired = eventRunner;
            eventRunner.paired = this;
            return true;
        }

        /** Undo a claim whose Init Event Ack could not be written. */
        private synchronized void releaseEventChannel(ConnectionRunner eventRunner) {
            if (paired != eventRunner) return;      // someone else owns the slot now
            paired = null;
            eventAttached = false;
            eventRunner.paired = null;
        }

        /**
         * §2.2.3.3 / §2.5 — closing one channel ends the whole PTP/IP
         * connection, so the paired channel is closed with it. The pair is
         * dissolved first, which keeps the two runners from shutting each other
         * down in a loop.
         */
        void shutdown() {
            closeSocket();
            ConnectionRunner peer;
            synchronized (this) {
                peer = paired;
                paired = null;
                eventAttached = false;
            }
            if (peer != null) {
                synchronized (peer) {
                    if (peer.paired == this) {
                        peer.paired = null;
                        peer.eventAttached = false;
                    }
                }
                peer.closeSocket();
            }
        }

        /** Reads EVERY packet; CANCEL and PROBE are answered/resolved here, never queued. */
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

                // §2.3.12 — Cancel carries the TransactionID it targets and may
                // travel on either channel; it is consumed here so it is
                // reachable even while the worker is blocked streaming.
                if (pkt.type == PtpStd.CANCEL) {
                    int tid = (pkt.payload != null && pkt.payload.length >= 4)
                            ? readLEInt(pkt.payload, 0) : -1;
                    if (log != null) log.info("PTP", "CANCEL packet received tid=" + tid);
                    PtpCommandHandler h = handler;
                    if (h != null) h.cancelCurrentTransaction(tid);
                    continue;
                }

                // §2.3.13 — a Probe Request must get an immediate Probe Response,
                // including while a data phase is running. PacketWriter serialises
                // this write against the worker's, so frames cannot interleave.
                if (pkt.type == PtpStd.PROBE_REQUEST) {
                    PacketWriter w = writer;
                    if (w != null) {
                        try { w.writeProbeResponse(); }
                        catch (IOException ioe) {
                            if (log != null) log.warn("PTP", "probe response failed: " + ioe.getMessage());
                            break;
                        }
                    }
                    continue;
                }

                // §2.7.2.1 — data packets of a data-out phase we refused with
                // OPERATION_NOT_SUPPORTED must be read and discarded, or the
                // stream would be parsed as commands from then on.
                if (pkt.type == PtpStd.START_DATA
                        || pkt.type == PtpStd.DATA
                        || pkt.type == PtpStd.END_DATA) {
                    if (log != null && pkt.type == PtpStd.END_DATA) {
                        log.debug("PTP", "discarded a refused data-out phase");
                    }
                    continue;
                }

                // §2.3 — the packet-type table is closed: on the command/data
                // channel only a Command Request may arrive here. Anything else
                // is a protocol violation, and guessing past it would desync the
                // stream (§2.5 — a broken channel ends the connection).
                if (pkt.type != PtpStd.COMMAND_REQUEST) {
                    if (log != null) log.error("PTP", "unexpected packet type 0x"
                            + Integer.toHexString(pkt.type) + " on command channel — closing");
                    break;
                }
                // Route gate (this thread is the session's control plane): a
                // COMMAND_REQUEST is handed to the worker without ever waiting
                // here. With the queue full the peer is pipelining past what PTP
                // allows, so the command is answered DEVICE_BUSY and dropped
                // before it is queued — it never becomes work we might not reach,
                // and it does not leave a TransactionID unanswered either.
                if (!queue.offer(pkt)) {
                    if (!refuseBusy(pkt)) break;
                    continue;
                }
            }
            // Tell the worker to stop. A full queue may have no room for the
            // marker, so the interrupt — which is what reaches a worker parked
            // in take() — is what actually ends the loop.
            queue.offer(STOP_PACKET);
            Thread w = workerThread;
            if (w != null) w.interrupt();
        }

        /**
         * Refuses one COMMAND_REQUEST with DEVICE_BUSY (0x2019) and forgets it.
         *
         * <p>Only used for the queue-full gate: the transaction is closed by the
         * response itself, which is what makes dropping the packet legal. It
         * touches no transaction state — no slot, no pending cancel, no active
         * data phase — because the command never became a transaction here.
         *
         * @return false when no response could be built or written, i.e. the
         *         channel itself is unusable and the caller must stop reading.
         */
        private boolean refuseBusy(IpPacket pkt) {
            // §2.3.6 — opcode and TransactionID sit after DataPhaseInfo. Without
            // them there is no response to construct; the packet is malformed
            // rather than merely unwelcome.
            if (pkt.payload == null || pkt.payload.length < 10) {
                if (log != null) log.error("PTP", "COMMAND_REQUEST without opcode/transaction id — closing");
                return false;
            }
            int tid = readLEInt(pkt.payload, 6);
            if (log != null) {
                log.warn("PTP", "command queue full (" + MAX_PENDING_COMMANDS
                        + ") — DEVICE_BUSY to tid=" + tid + ", command dropped");
            }
            PacketWriter w = writer;
            if (w == null) return false;
            try {
                w.writeCommandResponse(PtpStd.DEVICE_BUSY, tid);
            } catch (IOException ioe) {
                if (log != null) log.warn("PTP", "DEVICE_BUSY response failed: " + ioe.getMessage());
                return false;
            }
            return true;
        }

        /** The ONLY writer of responses/data. Commands execute one at a time, in order. */
        private void workerLoop() {
            PtpCommandHandler h = handler;
            if (h == null) return;
            while (isAcquired() && !Thread.currentThread().isInterrupted()) {
                IpPacket pkt;
                try { pkt = queue.take(); }
                catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                if (pkt == STOP_PACKET) break;
                if (!dispatchCommand(pkt, h)) break;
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
     * variable length, so it must be scanned, never assumed. The version is
     * validated separately, from the tail of the packet.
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
     *
     * @return false when the packet is malformed, which is a protocol violation:
     *         the caller stops the worker and the connection is closed instead
     *         of leaving the initiator waiting for a response that cannot name
     *         a transaction.
     */
    private boolean dispatchCommand(IpPacket pkt, PtpCommandHandler handler) {
        byte[] payload = pkt.payload;
        if (payload == null || payload.length < 10) {
            if (log != null) log.error("PTP", "malformed COMMAND_REQUEST (" +
                    (payload == null ? 0 : payload.length) + " bytes) — closing connection");
            return false;
        }
        int dataPhaseInfo = readLEInt(payload, 0);
        int opcode = (payload[4] & 0xFF) | ((payload[5] & 0xFF) << 8);
        int tid = readLEInt(payload, 6);

        int extra = (payload.length - 10) % 4;
        if (extra != 0 && log != null) {
            log.warn("PTP", "COMMAND_REQUEST carries " + extra
                    + " trailing byte(s) that are not a whole parameter — ignored");
        }

        java.util.ArrayList<Long> params = new java.util.ArrayList<Long>();
        for (int off = 10; off + 4 <= payload.length; off += 4) {
            params.add(Long.valueOf(readLEInt(payload, off) & 0xFFFFFFFFL));
        }
        long[] arr = new long[params.size()];
        for (int i = 0; i < params.size(); i++) arr[i] = params.get(i).longValue();

        if (log != null) log.debug("PTP", "opcode=0x" + Integer.toHexString(opcode)
                + " tid=" + tid + " dataPhase=" + dataPhaseInfo);
        handler.handle(opcode, tid, arr, dataPhaseInfo);
        return true;
    }

    /** Reads one little-endian UINT32 at {@code off}. */
    private static int readLEInt(byte[] buf, int off) {
        return (buf[off] & 0xFF)
                | ((buf[off + 1] & 0xFF) << 8)
                | ((buf[off + 2] & 0xFF) << 16)
                | ((buf[off + 3] & 0xFF) << 24);
    }
}
