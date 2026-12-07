package io.github.fotlab.fotlab.feature.camera.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets

/** A parsed PTP container after transport-specific framing has been removed. */
data class WireContainer(
    val type: Int,
    val code: Int,
    val transactionId: Long,
    val params: List<Long>,
    val payload: ByteArray,
)

/** A raw PTP/IP packet, kept typed because each packet type has a different payload. */
data class IpPacket(
    val length: Int,
    val type: Int,
    val payload: ByteArray,
)

object PtpIpType {
    const val INIT_COMMAND_REQUEST: Int = 1
    const val INIT_COMMAND_ACK: Int = 2
    const val INIT_EVENT_REQUEST: Int = 3
    const val INIT_EVENT_ACK: Int = 4
    const val INIT_FAIL: Int = 5
    const val COMMAND_REQUEST: Int = 6
    const val COMMAND_RESPONSE: Int = 7
    const val EVENT: Int = 8
    const val START_DATA: Int = 9
    const val DATA: Int = 10
    const val CANCEL: Int = 11
    const val END_DATA: Int = 12
    const val PING: Int = 13
    const val PONG: Int = 14
}

/** Little-endian primitives and container framing for the two PTP bearers. */
object PtpContainer {
    const val TYPE_COMMAND: Int = 1
    const val TYPE_DATA: Int = 2
    const val TYPE_RESPONSE: Int = 3
    const val TYPE_EVENT: Int = 4

    const val USB_HEADER_BYTES: Int = 12
    const val IP_HEADER_BYTES: Int = 8
    const val IP_COMMAND_HEADER_BYTES: Int = 18
    const val IP_RESPONSE_HEADER_BYTES: Int = 14
    const val MAX_PACKET_BYTES: Int = 2_000_000

    private fun le16(value: Int): ByteArray =
        ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(value.toShort()).array()

    private fun le32(value: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()

    private fun le64(value: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array()

    private fun ByteBuffer.u16(): Int = short.toInt() and 0xFFFF

    private fun ByteBuffer.u32(): Long = int.toLong() and 0xFFFFFFFFL

    // --- USB bulk containers: u32 len | u16 type | u16 code | u32 tid | params ---

    fun usbCommand(code: Int, transactionId: Int, params: IntArray): ByteArray {
        val out = ByteBuffer.allocate(USB_HEADER_BYTES + params.size * 4)
            .order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(out.capacity())
        out.putShort(TYPE_COMMAND.toShort())
        out.putShort(code.toShort())
        out.putInt(transactionId)
        params.forEach { out.putInt(it) }
        return out.array()
    }

    fun usbData(code: Int, transactionId: Int, payload: ByteArray): ByteArray {
        val out = ByteBuffer.allocate(USB_HEADER_BYTES + payload.size)
            .order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(out.capacity())
        out.putShort(TYPE_DATA.toShort())
        out.putShort(code.toShort())
        out.putInt(transactionId)
        out.put(payload)
        return out.array()
    }

    fun parseUsb(raw: ByteArray): WireContainer {
        require(raw.size >= USB_HEADER_BYTES) { "PTP container too short: ${raw.size}" }
        val buffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val length = buffer.int
        require(length in USB_HEADER_BYTES..raw.size) { "Invalid PTP container length: $length" }
        val type = buffer.u16()
        val code = buffer.u16()
        val tid = buffer.u32()
        val bodyLength = length - USB_HEADER_BYTES
        val params = mutableListOf<Long>()
        var payload = ByteArray(0)
        if (type == TYPE_COMMAND || type == TYPE_RESPONSE || type == TYPE_EVENT) {
            repeat(bodyLength / 4) { params += buffer.u32() }
        } else {
            payload = ByteArray(bodyLength)
            buffer.get(payload)
        }
        return WireContainer(type, code, tid, params, payload)
    }

    // --- PTP/IP packets: u32 len | u32 type | typed payload ---

    /** CIPA DC-X005 init command protocol version. Strict responders reject version 0. */
    private const val PTP_IP_PROTOCOL_VERSION: Int = 1

    /**
     * BINARY PROTOCOL VERSION of CIPA DC-X005 (section 3): the major number
     * occupies the 16 most significant bits and the minor number the 16 least
     * significant bits. Revision 1.0 is therefore 0x00010000.
     */
    const val PTP_IP_BINARY_PROTOCOL_VERSION: Int = 0x00010000

    /**
     * Major version this initiator implements. A responder that announces a
     * different major version is not supported and the connection is closed
     * (CIPA DC-X005 section 2.3.2).
     */
    const val PTP_IP_SUPPORTED_MAJOR_VERSION: Int = 1

    /**
     * The friendly name is a UNICODE string null-terminated with a NULL
     * UNICODE character and at most 40 Unicode characters **including** that
     * terminator, so the usable text is at most 39 characters.
     */
    private const val PTP_IP_MAX_FRIENDLY_NAME_CHARS: Int = 39

    /**
     * Type-11 (PTP/IP over Fuji WiFi, camera-side VID 1227) magic sent right
     * after the 4-byte type-1 id field. Unique signature so the responder
     * dispatches to the Fuji protocol variant instead of the CIPA standard.
     */
    private const val PTP_TYPE11_MAGIC: Int = 0x8F53E4F2.toInt()

    /**
     * Standard PTP/IP init command (CIPA DC-X005 §2.3.1, "type-12" variant).
     * Payload: 16B InitiatorGUID | UTF-16LE InitiatorName (null-terminated) | 2B reserved | 2B protocol version.
     * Total packet = 46B. Command port 15740, event port same as command.
     */
    fun ipInitCommand(guid: ByteArray, name: String): ByteArray {
        require(guid.size == 16) { "PTP/IP GUID must be 16 bytes" }
        require(name.length <= PTP_IP_MAX_FRIENDLY_NAME_CHARS) {
            "PTP/IP friendly name must be at most $PTP_IP_MAX_FRIENDLY_NAME_CHARS characters"
        }
        // The friendly name is null-terminated with a NULL UNICODE character.
        val nameBytes = encodeUtf16Le(name) + byteArrayOf(0, 0)
        val payloadSize = 16 + nameBytes.size + 4
        val out = ByteBuffer.allocate(IP_HEADER_BYTES + payloadSize)
            .order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(out.capacity())
        out.putInt(PtpIpType.INIT_COMMAND_REQUEST)
        out.put(guid)
        out.put(nameBytes)
        out.putInt(PTP_IP_BINARY_PROTOCOL_VERSION)
        return out.array()
    }

    /**
     * Parsed Init Command Ack payload (CIPA DC-X005 section 2.3.2, Figure 8).
     *
     * Connection Number 4B | Responder GUID 16B | Responder Friendly Name
     * (null-terminated) | Responder Protocol Version 4B.
     */
    data class InitCommandAck(
        val connectionNumber: Long,
        val responderGuid: String,
        val responderName: String,
        /**
         * Responder protocol version, or `null` when the responder did not
         * append the field. The field is mandatory in the specification, but a
         * truncated ack is better tolerated than treated as a version
         * mismatch.
         */
        val responderProtocolVersion: Int?,
    ) {
        /** Major number of the responder's protocol version (16 most significant bits). */
        val responderMajorVersion: Int?
            get() = responderProtocolVersion?.let { (it ushr 16) and 0xFFFF }

        /** Minor number of the responder's protocol version (16 least significant bits). */
        val responderMinorVersion: Int?
            get() = responderProtocolVersion?.let { it and 0xFFFF }
    }

    /**
     * Parse an Init Command Ack payload.
     *
     * The friendly name is a null-terminated UNICODE string, so the version
     * field is located after the terminator rather than at a fixed offset —
     * its length depends on the name the responder chose.
     */
    fun parseInitCommandAck(payload: ByteArray): InitCommandAck {
        require(payload.size >= 20) { "Short PTP/IP init command ack" }
        val buffer = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        // Connection Number is UINT32; keep it unsigned so a high-bit value
        // does not come back negative.
        val connectionNumber = buffer.int.toLong() and 0xFFFFFFFFL
        val guidBytes = ByteArray(16).also { buffer.get(it) }

        // The friendly name runs to the first NULL UNICODE character.
        var nameEnd = 20
        while (nameEnd + 1 < payload.size) {
            val unit = (payload[nameEnd].toInt() and 0xFF) or
                ((payload[nameEnd + 1].toInt() and 0xFF) shl 8)
            if (unit == 0) break
            nameEnd += 2
        }
        val name = decodeUtf16Le(payload.copyOfRange(20, nameEnd))
        val versionOffset = nameEnd + 2
        val version = if (versionOffset + 4 <= payload.size) {
            ByteBuffer.wrap(payload, versionOffset, 4).order(ByteOrder.LITTLE_ENDIAN).int
        } else {
            null
        }
        return InitCommandAck(
            connectionNumber = connectionNumber,
            responderGuid = hex(guidBytes),
            responderName = name,
            responderProtocolVersion = version,
        )
    }

    /**
     * Type-11 PTP/IP init command (Fuji WiFi VID 1227 variant). 82B total,
     * carries the Fuji-exclusive magic before the standard GUID+name payload.
     * Command port 55740, event port 55741, optional data port 55742.
     *
     * Layout: u32 len(82) | u32 type(1) | u32 magic(0x8F53E4F2) | 16B GUID |
     *   UTF-16LE name (null-term) | 0s pad to 74B | 2B reserved | 2B version | 2B pad.
     */
    fun ipInitCommandType11(guid: ByteArray, name: String): ByteArray {
        require(guid.size == 16) { "PTP/IP GUID must be 16 bytes" }
        val out = ByteBuffer.allocate(TYPE11_PACKET_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(TYPE11_PACKET_SIZE)
        out.putInt(PtpIpType.INIT_COMMAND_REQUEST)
        out.putInt(PTP_TYPE11_MAGIC)
        out.put(guid)
        out.put(encodeUtf16Le(name))
        out.putShort(0)                                       // UTF-16LE initiator-name terminator
        out.putShort(0)                                       // reserved pad
        out.putShort(PTP_IP_PROTOCOL_VERSION.toShort())        // protocol version = 1
        val trailing = out.remaining()
        check(trailing >= 0) { "Type-11 init frame overrun: ${-trailing}B" }
        repeat(trailing) { out.put(0) }                        // zero-fill remaining bytes to 82B
        return out.array()
    }

    private const val TYPE11_PACKET_SIZE: Int = 82

    /**
     * INIT_FAIL payload parser (CIPA DC-X005 §2.3.5, Figure 11): the packet has
     * only one payload field — Reason, UINT32 LE (4 bytes). There is no responder
     * GUID or friendly name in an INIT_FAIL; those fields belong to the init
     * request/ack packets. Older notes that claimed a 20+ byte payload were wrong.
     */
    data class InitFailInfo(
        val reasonCode: Int,
        val reasonName: String,
    ) {
        override fun toString(): String =
            "INIT_FAIL reason=0x${reasonCode.toString(16).padStart(8, '0')}($reasonName)"

        companion object {
            /**
             * Best-effort labels only. DC-X005 §2.3.5 defines FAIL_REJECTED_INITIATOR,
             * FAIL_BUSY and FAIL_UNSPECIFIED but masks their numeric codes in the
             * public PDF, so the numeric mapping below is a hint, not normative.
             */
            private val INIT_FAIL_REASONS = mapOf(
                0x0001 to "unspecified",
                0x0002 to "protocol version mismatch",
                0x0003 to "initiator not allowed",
                0x0004 to "responder busy",
                0x0005 to "responder unavailable",
            )

            fun parseInitFail(packet: IpPacket): InitFailInfo {
                val payload = packet.payload
                if (payload.size < 4) {
                    return InitFailInfo(-1, "short-packet")
                }
                val reason = ByteBuffer.wrap(payload, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
                val reasonName = INIT_FAIL_REASONS[reason] ?: "unknown(0x${reason.toString(16)})"
                return InitFailInfo(reason, reasonName)
            }
        }
    }

    /**
     * Init Event Request packet (CIPA DC-X005 section 2.3.3, Figure 9): a bare
     * header plus the Connection Number received in the Init Command Ack.
     * The Connection Number is a UINT32, so it is written unsigned.
     */
    fun ipInitEvent(connectionNumber: Long): ByteArray {
        val out = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(12)
        out.putInt(PtpIpType.INIT_EVENT_REQUEST)
        out.putInt((connectionNumber and 0xFFFFFFFFL).toInt())
        return out.array()
    }

    fun ipCommand(code: Int, transactionId: Int, params: IntArray, hasDataPhase: Boolean): ByteArray {
        val out = ByteBuffer.allocate(IP_COMMAND_HEADER_BYTES + params.size * 4)
            .order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(out.capacity())
        out.putInt(PtpIpType.COMMAND_REQUEST)
        out.putInt(if (hasDataPhase) 2 else 1)
        out.putShort(code.toShort())
        out.putInt(transactionId)
        params.forEach { out.putInt(it) }
        return out.array()
    }

    fun ipStartData(transactionId: Int, totalBytes: Long): ByteArray {
        val out = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(20)
        out.putInt(PtpIpType.START_DATA)
        out.putInt(transactionId)
        out.putLong(totalBytes)
        return out.array()
    }

    fun ipData(transactionId: Int, payload: ByteArray, end: Boolean): ByteArray {
        val out = ByteBuffer.allocate(12 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(out.capacity())
        out.putInt(if (end) PtpIpType.END_DATA else PtpIpType.DATA)
        out.putInt(transactionId)
        out.put(payload)
        return out.array()
    }

    fun ipCancel(transactionId: Int): ByteArray {
        val out = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(12)
        out.putInt(PtpIpType.CANCEL)
        out.putInt(transactionId)
        return out.array()
    }

    /**
     * PTP/IP Probe Request (packet type 13).
     *
     * CIPA DC-X005 defines the probe pair as a bare packet header — the length
     * field equals the header size and no payload follows. It is a *session*
     * level probe: it travels on the event connection, never takes the PTP
     * transaction mutex and never touches the command socket, so it can be
     * sent while a long transfer owns the link.
     */
    fun ipPing(): ByteArray {
        val out = ByteBuffer.allocate(IP_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(IP_HEADER_BYTES)
        out.putInt(PtpIpType.PING)
        return out.array()
    }

    /** PTP/IP Probe Response (packet type 14) — the answer to [ipPing]. */
    fun ipPong(): ByteArray {
        val out = ByteBuffer.allocate(IP_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(IP_HEADER_BYTES)
        out.putInt(PtpIpType.PONG)
        return out.array()
    }

    fun parseIp(raw: ByteArray): IpPacket {
        require(raw.size >= IP_HEADER_BYTES) { "PTP/IP packet too short: ${raw.size}" }
        val buffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val length = buffer.int
        val type = buffer.int
        require(length in IP_HEADER_BYTES..raw.size) { "Invalid PTP/IP packet length: $length" }
        val payload = ByteArray(length - IP_HEADER_BYTES)
        buffer.get(payload)
        return IpPacket(length, type, payload)
    }

    /** Command-response and event payloads share the same shape. */
    fun parseIpCodePacket(packet: IpPacket): WireContainer {
        require(packet.payload.size >= 6) { "PTP/IP code packet too short" }
        val buffer = ByteBuffer.wrap(packet.payload).order(ByteOrder.LITTLE_ENDIAN)
        val code = buffer.u16()
        val tid = buffer.u32()
        val params = mutableListOf<Long>()
        while (buffer.remaining() >= 4) params += buffer.u32()
        val type = if (packet.type == PtpIpType.EVENT) TYPE_EVENT else TYPE_RESPONSE
        return WireContainer(type, code, tid, params, ByteArray(0))
    }

    fun parseIpDataPayload(packet: IpPacket): ByteArray = packet.payload.copyOfRange(4, packet.payload.size)

    fun ipDataTransactionId(packet: IpPacket): Long {
        require(packet.payload.size >= 4) { "PTP/IP data packet too short" }
        return ByteBuffer.wrap(packet.payload, 0, 4).order(ByteOrder.LITTLE_ENDIAN).u32()
    }

    fun decodeUtf16Le(bytes: ByteArray, maxChars: Int = 128): String {
        if (bytes.size < 2) return ""
        val chars = CharArray(minOf(maxChars, bytes.size / 2))
        for (i in chars.indices) {
            val low = bytes[i * 2].toInt() and 0xFF
            val high = bytes[i * 2 + 1].toInt() and 0xFF
            chars[i] = ((high shl 8) or low).toChar()
        }
        val end = chars.indexOf('\u0000')
        return String(chars, 0, if (end >= 0) end else chars.size)
    }

    /**
     * Encode a string as UTF-16LE without a byte-order mark.
     *
     * The returned array holds exactly the encoded characters — no trailing
     * padding — so callers that frame a name field can append their own
     * terminator and rely on the resulting length.
     */
    fun encodeUtf16Le(value: String): ByteArray =
        value.toByteArray(StandardCharsets.UTF_16LE)

    fun hex(value: ByteArray): String = value.joinToString("") { "%02X".format(it) }
}
