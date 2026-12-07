package io.github.fotlab.pmca.iptp.command.transfer;

import java.io.IOException;
import java.io.InputStream;

import io.github.fotlab.pmca.util.LittleEndianDataInputStream;

/**
 * Reads raw PTP/IP packets from a TCP InputStream. Each packet starts with an
 * 8-byte LE header (PacketLength + PacketType) followed by exactly
 * (PacketLength - 8) bytes of payload.
 *
 * <p>CIPA DC-X005 §2.1: "PTP/IP packets are delimited by the PacketLength
 * header field — no framing bytes, no STX/ETX markers, no length prefix for
 * the stream as a whole. One packet, one header, one length field."
 *
 * <p>Thread safety: NOT safe for concurrent reads. One PacketReader per
 * TCP connection.
 *
 * <p>Compatibility: Java 6.
 */
public class PacketReader {

    private static final int HEADER_SIZE = 8;

    private static final int MAX_PACKET_LENGTH = 8 * 1024 * 1024; // 8 MB safety cap

    private final LittleEndianDataInputStream in;

    public PacketReader(InputStream tcpStream) {
        this.in = new LittleEndianDataInputStream(tcpStream);
    }

    /**
     * Reads ONE complete PTP/IP packet and returns a parsed {@link IpPacket}.
     * Blocks until the full packet is available or the stream ends.
     * Throws {@link IOException} on network failure, or {@link ProtocolException}
     * if the length field is insane (negative, less than header size, or huge).
     *
     * @return one parsed packet, or null if the stream ended cleanly at packet
     *         boundary (the peer closed the connection gracefully).
     */
    public IpPacket readPacket() throws IOException, ProtocolException {
        byte[] header;
        try {
            header = in.readFully(HEADER_SIZE);
        } catch (java.io.EOFException e) {
            // Stream closed before even a full header arrived — treat as clean close.
            return null;
        }

        // Parse header — packet length and type are both LE UINT32.
        LittleEndianDataInputStream hdr = new LittleEndianDataInputStream(
                new java.io.ByteArrayInputStream(header));
        int packetLength = hdr.readLEInt();
        int packetType = hdr.readLEInt();

        if (packetLength < HEADER_SIZE) {
            throw new ProtocolException("Invalid packet length: " + packetLength);
        }
        if (packetLength > MAX_PACKET_LENGTH) {
            throw new ProtocolException("Packet too large: " + packetLength + " > " + MAX_PACKET_LENGTH);
        }

        int payloadLen = packetLength - HEADER_SIZE;
        byte[] payload = payloadLen > 0 ? in.readFully(payloadLen) : new byte[0];

        return new IpPacket(packetLength, packetType, payload);
    }

    /**
     * Convenience loop: reads and dispatches packets until stream EOF.
     * The caller implements {@link IpPacketHandler} to process each one.
     * Useful for test code and for the event-socket dispatch loop.
     */
    public void readLoop(IpPacketHandler handler) throws IOException, ProtocolException {
        while (true) {
            IpPacket pkt = readPacket();
            if (pkt == null) break;
            handler.handle(pkt);
        }
    }

    // ========================================================================
    // Nested data classes — one per concern.
    // ========================================================================

    /** One parsed PTP/IP packet. */
    public static final class IpPacket {
        /** Total packet length in bytes (includes header + payload). */
        public final int length;
        /** Packet type — one of {@code PtpStd.XXX_REQUEST / _RESPONSE / START_DATA / etc.}. */
        public final int type;
        /** Payload bytes (length - 8 bytes). */
        public final byte[] payload;

        public IpPacket(int length, int type, byte[] payload) {
            this.length = length;
            this.type = type;
            this.payload = payload;
        }
    }

    /** Protocol-violation exception (malformed packet from peer). */
    public static final class ProtocolException extends IOException {
        public ProtocolException(String msg) { super(msg); }
        public ProtocolException(String msg, Throwable cause) { super(msg, cause); initCause(cause); }
    }

    /** Callback for the readLoop convenience method. */
    public interface IpPacketHandler {
        void handle(IpPacket packet) throws IOException, ProtocolException;
    }
}
