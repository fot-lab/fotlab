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
 * <p>Thread safety: every public method holds this object's monitor for the
 * whole packet, so two threads may share one writer without interleaving the
 * bytes of a packet (and without corrupting the underlying stream). That is
 * required because the command connection has two write sites: the worker
 * writes responses and data, and the reader answers Probe Requests inline —
 * CIPA DC-X005 §2.3.13 demands an immediate Probe Response even while a
 * transaction is running. One PacketWriter per TCP connection.
 *
 * <p>Compatibility: Java 6.
 */
public class PacketWriter {

    /**
     * DC-X005 §2.3.1/§2.3.2 — the friendly name is a NULL-terminated UTF-16LE
     * string whose total field size, terminator included, never exceeds 40 bytes.
     */
    private static final int MAX_FRIENDLY_NAME_BYTES = 40;

    private final LittleEndianDataOutputStream out;

    public PacketWriter(OutputStream tcpStream) {
        this.out = new LittleEndianDataOutputStream(tcpStream);
    }

    /** Writes raw bytes immediately. */
    public synchronized void writeRaw(byte[] data) throws IOException {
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
     * <p>CIPA DC-X005 §2.3.2 defines exactly this layout (no TransactionID
     * field, no fixed name length, version is the LAST field):
     * <pre>
     *   4  PacketLength (whole packet, header included)
     *   4  PacketType   (= 0x00000002)
     *   4  Connection Number (assigned by the responder)
     *  16  Responder GUID
     *   n  Responder Friendly Name — UTF-16LE, NULL-terminated, max 40 bytes
     *   4  Responder Protocol Version (= 0x00010000, UINT32)
     * </pre>
     *
     * <p>The friendly name is variable length on purpose: the protocol version
     * is located after its NULL terminator, not at a fixed offset.
     *
     * @param connectionNumber connection number this responder allocated for
     *                         the PTP/IP session (returned by the initiator in
     *                         the Init Event Request)
     */
    public synchronized void writeInitCommandAck(int connectionNumber, byte[] guid, String name) throws IOException {
        byte[] nameUtf16 = friendlyName(name);
        byte[] guid16 = new byte[16];
        System.arraycopy(guid, 0, guid16, 0, Math.min(guid.length, 16));

        // 8(header) + 4(connection number) + 16(guid) + name + 4(version)
        int packetLength = 8 + 4 + 16 + nameUtf16.length + 4;
        out.writeLEInt(packetLength);
        out.writeLEInt(PtpStd.INIT_COMMAND_ACK);
        out.writeLEInt(connectionNumber);
        out.write(guid16);
        out.write(nameUtf16);
        out.writeLEUInt(PtpStd.PTP_IP_BINARY_PROTOCOL_VERSION);
        out.flush();
    }

    /**
     * Encodes a friendly name as UTF-16LE with its NULL terminator, clamped to
     * the 40-byte ceiling DC-X005 sets for the field (terminator included).
     */
    private static byte[] friendlyName(String name) throws IOException {
        String value = (name == null) ? "" : name;
        byte[] raw = (value + "\u0000").getBytes("UTF-16LE");
        if (raw.length <= MAX_FRIENDLY_NAME_BYTES) return raw;

        // Truncate on a character boundary, then re-append the terminator.
        byte[] truncated = new byte[MAX_FRIENDLY_NAME_BYTES];
        System.arraycopy(raw, 0, truncated, 0, MAX_FRIENDLY_NAME_BYTES - 2);
        return truncated; // trailing two zero bytes are the NULL terminator
    }

    /**
     * Writes an INIT_EVENT_ACK — the responder's answer on the event
     * connection (CIPA DC-X005 §2.3.4). The packet carries no payload: only
     * the 8-byte header.
     */
    public synchronized void writeInitEventAck() throws IOException {
        out.writeLEInt(8);
        out.writeLEInt(PtpStd.INIT_EVENT_ACK);
        out.flush();
    }

    /**
     * Writes an INIT_FAIL packet (CIPA DC-X005 §2.3.5) — a bare header plus a
     * UINT32 reason. May be sent on either TCP connection; the initiator must
     * then tear the whole PTP/IP connection down.
     */
    public synchronized void writeInitFail(int reason) throws IOException {
        out.writeLEInt(12);
        out.writeLEInt(PtpStd.INIT_FAIL);
        out.writeLEInt(reason);
        out.flush();
    }

    /** Answer to a Probe Request (§2.3.14): bare header, type 0x0000000E. */
    public synchronized void writeProbeResponse() throws IOException {
        out.writeLEInt(8);
        out.writeLEInt(PtpStd.PROBE_RESPONSE);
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
    public synchronized void writeCommandResponse(int responseCode,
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

    public synchronized void writeCommandResponse(int responseCode, int transactionId) throws IOException {
        writeCommandResponse(responseCode, transactionId, new long[0]);
    }

    /** Convenience overload for single-param responses. */
    public synchronized void writeCommandResponse(int responseCode, int transactionId, long singleParam) throws IOException {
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
     * PacketType   = START_DATA (0x00000009)
     * TransactionID = from the original COMMAND_REQUEST
     * TotalBytes   = UINT64 LE
     * </pre>
     */
    public synchronized void writeStartData(int transactionId, long totalBytes) throws IOException {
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
    public synchronized void writeDataChunk(int transactionId, byte[] chunk, int len) throws IOException {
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
    public synchronized void writeEndData(int transactionId, byte[] lastChunk, int len) throws IOException {
        int packetLength = 12 + len;
        out.writeLEInt(packetLength);
        out.writeLEInt(PtpStd.END_DATA);
        out.writeLEInt(transactionId);
        if (len > 0) out.write(lastChunk, 0, len);
        out.flush();
    }

    /** Convenience: empty END_DATA. Used when all payload is in prior DATA chunks. */
    public synchronized void writeEndDataEmpty(int transactionId) throws IOException {
        writeEndData(transactionId, new byte[0], 0);
    }

    /**
     * END_DATA with explicit offset — used by DataPhaseSender.sendInMemory
     * when the last chunk is a slice of a larger buffer.
     */
    public synchronized void writeEndData(int transactionId, byte[] buf, int offset, int len) throws IOException {
        int packetLength = 12 + len;
        out.writeLEInt(packetLength);
        out.writeLEInt(PtpStd.END_DATA);
        out.writeLEInt(transactionId);
        if (len > 0) out.write(buf, offset, len);
        out.flush();
    }

    /** DATA chunk with explicit offset. */
    public synchronized void writeDataChunk(int transactionId, byte[] buf, int offset, int len) throws IOException {
        int packetLength = 12 + len;
        out.writeLEInt(packetLength);
        out.writeLEInt(PtpStd.DATA);
        out.writeLEInt(transactionId);
        out.write(buf, offset, len);
        out.flush();
    }
}
