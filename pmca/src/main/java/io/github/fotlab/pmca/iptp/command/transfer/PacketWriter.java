package io.github.fotlab.pmca.iptp.command.transfer;

import java.io.IOException;
import java.io.OutputStream;

import io.github.fotlab.pmca.util.LittleEndianDataOutputStream;
import io.github.fotlab.pmca.iptp.command.opcodes.PtpStd;

/**
 * Serializes PTP/IP packets and writes them to a TCP OutputStream.
 *
 * <p>Every public method builds a complete packet and writes it in one shot.
 * No buffering is performed here — if higher throughput is needed, wrap the
 * underlying stream in a {@link java.io.BufferedOutputStream}.
 *
 * <p>Thread safety: NOT safe for concurrent writes. One PacketWriter per
 * TCP connection. Each PacketWriter wraps one underlying socket stream.
 *
 * <p>Compatibility: Java 6.
 */
public class PacketWriter {

    private final LittleEndianDataOutputStream out;

    public PacketWriter(OutputStream tcpStream) {
        this.out = new LittleEndianDataOutputStream(tcpStream);
    }

    /** Writes raw bytes immediately. */
    public void writeRaw(byte[] data) throws IOException {
        out.write(data);
        out.flush();
    }

    // ========================================================================
    // PTP/IP init handshake packets
    // ========================================================================

    /**
     * Writes an INIT_COMMAND_ACK — our part of the server-side PTP/IP
     * handshake. Sent immediately after we receive an INIT_COMMAND_REQUEST
     * from the connecting client.
     *
     * <p>CIPA DC-X005 §2.2.1 — PacketLength MUST be 64 bytes total:
     * <pre>
     *   4  PacketLength (= 64)
     *   4  PacketType   (= 0x00000002)
     *   4  TransactionID (= 0)
     *   4  SessionID     (allocated by server)
     *  16  ResponderGUID
     *   2  HostProtocolVersion (= 0x0100)
     *  30  ResponderName (UTF-16LE, max 15 chars + null term, padded/truncated)
     * = 64  total
     * </pre>
     */
    public void writeInitCommandAck(int sessionId, byte[] guid, String name) throws IOException {
        // ResponderName = exactly 30 bytes UTF-16LE. 15 chars × 2 + 1 null × 2 = 30.
        byte[] nameUtf16 = (name + "\u0000").getBytes("UTF-16LE");
        if (nameUtf16.length > 30) {
            byte[] truncated = new byte[30];
            System.arraycopy(nameUtf16, 0, truncated, 0, 28);
            truncated[28] = 0; truncated[29] = 0;
            nameUtf16 = truncated;
        } else {
            byte[] padded = new byte[30];
            System.arraycopy(nameUtf16, 0, padded, 0, nameUtf16.length);
            nameUtf16 = padded;
        }
        byte[] guid4 = new byte[16];
        System.arraycopy(guid, 0, guid4, 0, Math.min(guid.length, 16));

        // 8(header) + 4(tid) + 4(sessionId) + 16(guid) + 2(protoVer) + 30(name) = 64
        out.writeLEInt(64);
        out.writeLEInt(PtpStd.INIT_COMMAND_ACK);
        out.writeLEInt(0);        // TransactionID = 0 (handshake)
        out.writeLEInt(sessionId);
        out.write(guid4);
        out.writeLEUShort(0x0100); // HostProtocolVersion
        out.write(nameUtf16);
        out.flush();
    }

    /**
     * Writes an INIT_EVENT_ACK — our response to the optional INIT_EVENT
     * handshake on the event socket. Always succeeds; pmca does not push events.
     */
    public void writeInitEventAck(int sessionId) throws IOException {
        // Packet: length=12, type=INIT_EVENT_ACK, tid=0, sessionId
        int packetLength = 16;
        out.writeLEInt(packetLength);
        out.writeLEInt(PtpStd.INIT_EVENT_ACK);
        out.writeLEInt(0);
        out.writeLEInt(sessionId);
        out.flush();
    }

    // ========================================================================
    // COMMAND_RESPONSE packet
    // ========================================================================

    /**
     * Writes a COMMAND_RESPONSE packet. This is the final "ack" for every
     * command, sent either right before (for no-data commands) or right after
     * (for data-phase commands) the payload/data-phase completes.
     *
     * <pre>
     * PacketLength = 14 + numParams × 4
     * PacketType   = COMMAND_RESPONSE (0x00000007)
     * ResponseCode = UINT16 (e.g. 0x2001 OK)
     * TransactionID = UINT32 (must match the client's)
     * ResponseParams[] = UINT32 × N  (may be zero)
     * </pre>
     */
    public void writeCommandResponse(int responseCode,
                                     int transactionId,
                                     long[] responseParams) throws IOException {
        int paramCount = (responseParams == null) ? 0 : responseParams.length;
        int packetLength = 14 + paramCount * 4;

        out.writeLEInt(packetLength);
        out.writeLEInt(PtpStd.COMMAND_RESPONSE);
        out.writeLEUShort(responseCode);
        out.writeLEInt(transactionId);
        for (int i = 0; i < paramCount; i++) {
            out.writeLEUInt(responseParams[i]);
        }
        out.flush();
    }

    public void writeCommandResponse(int responseCode, int transactionId) throws IOException {
        writeCommandResponse(responseCode, transactionId, new long[0]);
    }

    /** Convenience overload for single-param responses. */
    public void writeCommandResponse(int responseCode, int transactionId, long singleParam) throws IOException {
        writeCommandResponse(responseCode, transactionId, new long[]{singleParam});
    }

    // ========================================================================
    // Data-phase packets
    // ========================================================================

    /**
     * Writes a START_DATA packet — server declares "I am about to send
     * exactly {@code totalBytes} bytes of data to you, in chunks".
     *
     * <pre>
     * PacketLength = 20
     * PacketType   = START_DATA (0x00000100)
     * TransactionID = from the original COMMAND_REQUEST
     * TotalBytes   = UINT64 LE
     * </pre>
     */
    public void writeStartData(int transactionId, long totalBytes) throws IOException {
        out.writeLEInt(20);
        out.writeLEInt(PtpStd.START_DATA);
        out.writeLEInt(transactionId);
        out.writeLELong(totalBytes);
        out.flush();
    }

    /**
     * Writes one DATA chunk. The caller decides chunk size — recommend 64KB
     * for streaming GetObject payloads. This is a generic helper; the caller
     * builds each chunk from a FileInputStream.
     */
    public void writeDataChunk(int transactionId, byte[] chunk, int len) throws IOException {
        int packetLength = 12 + len;
        out.writeLEInt(packetLength);
        out.writeLEInt(PtpStd.DATA);
        out.writeLEInt(transactionId);
        out.write(chunk, 0, len);
        out.flush();
    }

    /**
     * Writes one END_DATA packet. The last chunk of the data phase goes
     * here — including whether the payload is empty (common when you just
     * want to signal end, with the final status in the subsequent
     * COMMAND_RESPONSE).
     */
    public void writeEndData(int transactionId, byte[] lastChunk, int len) throws IOException {
        int packetLength = 12 + len;
        out.writeLEInt(packetLength);
        out.writeLEInt(PtpStd.END_DATA);
        out.writeLEInt(transactionId);
        if (len > 0) out.write(lastChunk, 0, len);
        out.flush();
    }

    /** Convenience: empty END_DATA. Used when all payload is in prior DATA chunks. */
    public void writeEndDataEmpty(int transactionId) throws IOException {
        writeEndData(transactionId, new byte[0], 0);
    }

    /**
     * END_DATA with explicit offset — used by DataPhaseSender.sendInMemory
     * when the last chunk is a slice of a larger buffer.
     */
    public void writeEndData(int transactionId, byte[] buf, int offset, int len) throws IOException {
        int packetLength = 12 + len;
        out.writeLEInt(packetLength);
        out.writeLEInt(PtpStd.END_DATA);
        out.writeLEInt(transactionId);
        if (len > 0) out.write(buf, offset, len);
        out.flush();
    }

    /** DATA chunk with explicit offset. */
    public void writeDataChunk(int transactionId, byte[] buf, int offset, int len) throws IOException {
        int packetLength = 12 + len;
        out.writeLEInt(packetLength);
        out.writeLEInt(PtpStd.DATA);
        out.writeLEInt(transactionId);
        out.write(buf, offset, len);
        out.flush();
    }
}
