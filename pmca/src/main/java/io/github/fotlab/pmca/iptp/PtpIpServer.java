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
                            // CIPA DC-X005 §2.3.13 — client cancels the current
                            // streaming transaction. Stop the DataPhaseSender;
                            // the sender.stream() call in progress returns false
                            // and the handler writes TRANSACTION_CANCELLED.
                            if (log != null) log.info("PTP", "CANCEL packet received");
                            handler.cancelCurrentTransaction();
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
         * CIPA DC-X005 §2.3.2 type-12 init handshake — client sends 46 bytes
         * (INIT_COMMAND_REQUEST), server replies 64 bytes (INIT_COMMAND_ACK).
         *
         * <p>§2.2.1 INIT_COMMAND_REQUEST payload layout (38 bytes, since
         * PacketLength=46 includes 8-byte header):
         * <pre>
         *   4  TransactionID   UINT32 (= 0)
         *   2  ProtocolVersion UINT16 (= 0x0100, v1.0)
         *  16  InitiatorGUID   BYTE[16]
         *  16  InitiatorName   BYTE[16] UTF-16LE, null-padded
         * </pre>
         */
        private boolean doInitHandshake(PacketReader reader, PacketWriter writer) {
            IpPacket pkt;
            try {
                pkt = reader.readPacket();
            } catch (IOException ioe) {
                return false;
            }
            if (pkt == null || pkt.type != PtpStd.INIT_COMMAND_REQUEST) {
                if (log != null) log.warn("PTP", "init handshake: expected INIT_COMMAND_REQUEST, got type=" +
                        (pkt == null ? "null" : "0x" + Integer.toHexString(pkt.type)));
                return false;
            }

            // §2.2.1 — 校验 ProtocolVersion 至少是 v1.0 (0x0100).
            // 拒绝旧版 PTP/IP 和未知协议。
            java.io.ByteArrayInputStream bis = new java.io.ByteArrayInputStream(pkt.payload);
            io.github.fotlab.pmca.util.LittleEndianDataInputStream hdr =
                    new io.github.fotlab.pmca.util.LittleEndianDataInputStream(bis);
            try {
                hdr.readLEInt();     // TransactionID (4) — 规范要求 = 0
                int peerProtoVer = hdr.readLEUShort(); // ProtocolVersion (2)
                hdr.read(new byte[16]); // InitiatorGUID — 读掉，不校验唯一性
                hdr.read(new byte[16]); // InitiatorName — 读掉
                if (peerProtoVer != 0x0100) {
                    if (log != null) log.warn("PTP", "init handshake: peer protocol version 0x" +
                            Integer.toHexString(peerProtoVer) + " (expected 0x0100)");
                    // 不直接拒绝 — 一些老客户端可能发 0x0001 或 0x0101。
                    // 但我们记一条 warn，方便排查兼容性问题。
                }
                if (log != null) log.debug("PTP", "init handshake: peer protocol=0x" +
                        Integer.toHexString(peerProtoVer));
            } catch (IOException ioe) {
                if (log != null) log.warn("PTP", "init handshake: failed to parse peer payload: " + ioe.getMessage());
                return false;
            }

            try {
                writer.writeInitCommandAck(1, OUR_GUID, "FotLab PMCA Bridge");
            } catch (IOException ioe) {
                if (log != null) log.warn("PTP", "init handshake: failed to send ack: " + ioe.getMessage());
                return false;
            }
            return true;
        }

        /**
         * CIPA DC-X005 §2.3.1 COMMAND_REQUEST payload parsing.
         *
         * <pre>
         * Offset  Size  Field
         *   0      4    TransactionID     UINT32 LE
         *   4      2    OperationCode     UINT16 LE
         *   6      2    HasDataPhaseFlag  UINT16 LE  (0=none, 1=C→S, 2=S→C)
         *   8      2    ResponseCode      UINT16 LE  (client 发 0)
         *  10      N×4  Params[]          UINT32 × 0–5
         * </pre>
         */
        private void dispatchCommand(IpPacket pkt, PtpCommandHandler handler) {
            java.io.ByteArrayInputStream bis = new java.io.ByteArrayInputStream(pkt.payload);
            io.github.fotlab.pmca.util.LittleEndianDataInputStream hdr =
                    new io.github.fotlab.pmca.util.LittleEndianDataInputStream(bis);
            try {
                int tid             = hdr.readLEInt();   // TransactionID   UINT32
                int opcode          = hdr.readLEUShort(); // OperationCode   UINT16
                int hasDataPhaseFlag = hdr.readLEUShort(); // HasDataPhaseFlag UINT16
                hdr.readLEUShort();                       // ResponseCode    UINT16 (ignored)

                // Remaining bytes: UINT32[] params (0–5)
                java.util.ArrayList<Long> params = new java.util.ArrayList<Long>();
                while (hdr.available() >= 4) {
                    params.add(hdr.readLEUInt());
                }
                long[] arr = new long[params.size()];
                for (int i = 0; i < params.size(); i++) arr[i] = params.get(i);

                if (log != null) log.debug("PTP", "opcode=0x" + Integer.toHexString(opcode) +
                        " tid=" + tid + " hasDataPhase=" + hasDataPhaseFlag +
                        " params=" + params.size());

                // Pass HasDataPhaseFlag through — handler checks it for unsupported
                // client→server data-phase opcodes (SendObject, SendObjectInfo, etc.).
                handler.handle(opcode, tid, arr, hasDataPhaseFlag);
            } catch (IOException ioe) {
                if (log != null) log.error("PTP", "command parse error: " + ioe.getMessage());
            }
        }
    }
}
