package io.github.fotlab.pmca.iptp;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;

import io.github.fotlab.pmca.dcim.DcimProvider;
import io.github.fotlab.pmca.dcim.PtpObjectCatalog;
import io.github.fotlab.pmca.iptp.command.PtpCommandHandler;
import io.github.fotlab.pmca.iptp.command.opcodes.PtpStd;
import io.github.fotlab.pmca.iptp.command.transfer.PacketReader;
import io.github.fotlab.pmca.iptp.command.transfer.PacketReader.IpPacket;
import io.github.fotlab.pmca.iptp.command.transfer.PacketReader.ProtocolException;
import io.github.fotlab.pmca.iptp.command.transfer.PacketWriter;
import io.github.fotlab.pmca.server.ServerLog;
import io.github.fotlab.pmca.util.HexDump;

/**
 * PTP/IP type-12 (single-socket) server. Listens on port 15740, accepts one
 * TCP connection, performs a 46-byte init handshake, then enters the
 * command-dispatch loop where every COMMAND_REQUEST packet is dispatched
 * through {@link PtpCommandHandler}.
 *
 * <p>Protocol reference: CIPA DC-X005 (PTP over IP). This is a type-12
 * server — it uses one TCP socket for BOTH commands AND data phases
 * (CIPA DC-X005 §2.3, Figure 7). The alternative is type-13 (separate
 * command + event sockets) which pmca doesn't implement — clients must
 * therefore use type-12.
 *
 * <p>Thread model: one accept loop (main thread); when a client connects we
 * spawn a handler thread and keep accepting (so concurrent clients work,
 * though pmca is designed for one at a time).
 *
 * <p>This class is intentionally small — only orchestration lives here.
 * Command dispatch lives in PtpCommandHandler; packet I/O lives in
 * PacketReader/PacketWriter; data streaming lives in DataPhaseSender.
 *
 * <p>Compatibility: Java 6, Android 2.3.7.
 */
public class PtpIpServer {

    /** CIPA DC-X005 registered PTP/IP port. */
    public static final int PTP_PORT = 15740;

    /** Our 16-byte GUID — fixed for now; consider making it unique per device later. */
    private static final byte[] OUR_GUID = new byte[16];
    static {
        // 1F + 12 zeros + 345678 — simple, just needs to differ from peer's
        OUR_GUID[0] = 0x1F;
        OUR_GUID[1] = 0x00;
        OUR_GUID[2] = 0x00;
        OUR_GUID[3] = 0x00;
        OUR_GUID[13] = 0x34;
        OUR_GUID[14] = 0x56;
        OUR_GUID[15] = 0x78;
    }

    private final DcimProvider provider;
    private final PtpObjectCatalog catalog;
    private final int port;
    private final ServerLog log;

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

    /**
     * Blocks until {@link #stop()} is called or accept loop exits.
     * Intended to run in a dedicated thread (never on main).
     */
    public void serveForever() {
        ServerSocket ss;
        try {
            ss = new ServerSocket(port);
        } catch (IOException ioe) {
            if (log != null) log.error("PTP", "failed to bind TCP/" + port + ": " + ioe.getMessage());
            return;
        }
        if (log != null) log.info("PTP", "listening on TCP/" + port);
        try {
            while (!Thread.currentThread().isInterrupted()) {
                Socket client;
                try {
                    client = ss.accept();
                } catch (IOException ioe) {
                    if (Thread.currentThread().isInterrupted()) break;
                    continue;
                }
                Thread handler = new Thread(new ConnectionHandler(client));
                handler.setName("PTP/IP-" + client.getRemoteSocketAddress());
                handler.setDaemon(true);
                handler.start();
            }
        } catch (Throwable t) {
            // defensive — nothing should crash the accept loop
        } finally {
            try { ss.close(); } catch (IOException ignored) {}
        }
        if (log != null) log.info("PTP", "server stopped");
    }

    // ========================================================================

    private final class ConnectionHandler implements Runnable {
        private final Socket socket;
        ConnectionHandler(Socket s) { this.socket = s; }

        @Override public void run() {
            String clientAddr = socket.getRemoteSocketAddress().toString();
            if (log != null) log.info("PTP", "client connected: " + clientAddr);
            try {
                socket.setSoTimeout(120_000); // 2 min idle per-command timeout

                InputStream is = socket.getInputStream();
                OutputStream os = socket.getOutputStream();

                PacketReader reader = new PacketReader(is);
                PacketWriter writer = new PacketWriter(os);

                // --- Init handshake ---
                if (!doInitHandshake(reader, writer)) {
                    if (log != null) log.warn("PTP", "init handshake failed from " + clientAddr);
                    socket.close();
                    return;
                }
                if (log != null) log.info("PTP", "init handshake OK (type-12)");

                // --- Command loop ---
                PtpCommandHandler handler = new PtpCommandHandler(provider, catalog, writer, log);
                while (!Thread.currentThread().isInterrupted()) {
                    IpPacket pkt;
                    try {
                        pkt = reader.readPacket();
                    } catch (ProtocolException pe) {
                        if (log != null) log.error("PTP", "protocol error: " + pe.getMessage());
                        break;
                    } catch (java.io.EOFException eof) {
                        if (log != null) log.info("PTP", "peer disconnected cleanly");
                        break;
                    } catch (IOException ioe) {
                        if (log != null) log.warn("PTP", "read error: " + ioe.getMessage());
                        break;
                    }

                    if (pkt == null) break; // clean EOF at boundary

                    switch (pkt.type) {
                        case PtpStd.COMMAND_REQUEST:
                            dispatchCommand(pkt, handler);
                            break;
                        case PtpStd.CANCEL:
                            if (log != null) log.debug("PTP", "received CANCEL");
                            break;
                        default:
                            if (log != null) log.debug("PTP", "unexpected packet type 0x" +
                                    Integer.toHexString(pkt.type));
                    }
                }
            } catch (Throwable t) {
                if (log != null) log.error("PTP", "handler crashed: " + t.getMessage());
            } finally {
                try { socket.close(); } catch (IOException ignored) {}
                if (log != null) log.info("PTP", "connection closed: " + clientAddr);
            }
        }

        /**
         * CIPA DC-X005 §2.3.2 type-12 init handshake — client sends 46 bytes,
         * server replies 64 bytes (INIT_COMMAND_ACK).
         */
        private boolean doInitHandshake(PacketReader reader, PacketWriter writer) {
            IpPacket pkt;
            try {
                pkt = reader.readPacket();
            } catch (IOException ioe) {
                return false;
            }
            if (pkt == null || pkt.type != PtpStd.INIT_COMMAND_REQUEST) {
                return false;
            }
            writer.writeInitCommandAck(1, OUR_GUID, "FotLab PMCA Bridge");
            return true;
        }

        private void dispatchCommand(IpPacket pkt, PtpCommandHandler handler) {
            java.io.ByteArrayInputStream bis = new java.io.ByteArrayInputStream(pkt.payload);
            io.github.fotlab.pmca.util.LittleEndianDataInputStream hdr =
                    new io.github.fotlab.pmca.util.LittleEndianDataInputStream(bis);
            try {
                int hasDataPhase = hdr.readLEInt();       // unused for server-side dispatch
                int opcode = hdr.readLEUShort();
                int tid = hdr.readLEInt();
                // Remaining bytes: UINT32[] params (0–5)
                java.util.ArrayList<Long> params = new java.util.ArrayList<Long>();
                while (hdr.available() >= 4) {
                    params.add(hdr.readLEUInt());
                }
                long[] arr = new long[params.size()];
                for (int i = 0; i < params.size(); i++) arr[i] = params.get(i);
                if (log != null) log.debug("PTP", "opcode=0x" + Integer.toHexString(opcode) +
                        " tid=" + tid + " params=" + params.size());
                handler.handle(opcode, tid, arr);
            } catch (IOException ioe) {
                if (log != null) log.error("PTP", "command parse error: " + ioe.getMessage());
            }
        }
    }
}
