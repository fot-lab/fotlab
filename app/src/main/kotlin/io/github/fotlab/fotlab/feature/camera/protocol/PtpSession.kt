package io.github.fotlab.fotlab.feature.camera.protocol

import io.github.fotlab.fotlab.feature.camera.model.CameraEvent
import io.github.fotlab.fotlab.feature.camera.model.CameraLinkException
import io.github.fotlab.fotlab.feature.camera.model.PtpResponseException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class PtpDeviceIdentity(
    val manufacturer: String = "",
    val model: String = "",
)

/**
 * Owns transaction numbering and the OpenSession guard.
 *
 * Every operation except GetDeviceInfo and OpenSession goes through [execute],
 * which opens the session first when needed. A mutex is used because a delayed
 * OpenSession racing a listing command is the classic way to get an invalid
 * transaction id from a camera.
 *
 * Transport failures are normalised into [CameraLinkException] so callers can tell
 * "the device answered and refused" ([PtpResponseException]) from "the wire is no
 * longer usable". The second case is decided **here**, not by the caller: a wire
 * failure marks this session dead once and notifies [onLinkDead], and business code
 * only ever sees the exception and fails its own operation.
 */
class PtpSession(
    private val transport: PtpTransport,
    private val sessionId: Int,
) {
    private val mutex = Mutex()
    private val ids = AtomicInteger(0)
    private var sessionOpen = false
    private var closed = false
    private var identity = PtpDeviceIdentity()

    /**
     * Whether a wire-level failure has made this session unusable.
     *
     * A PTP/IP frame is located by its length prefix alone — there is no sync marker —
     * so a packet abandoned half-read can never be re-aligned. One wire failure
     * therefore poisons the channel for good and the only way back is a new
     * connection. Keeping the flag here is what makes that verdict session-scoped:
     * callers fail their own operation, they never declare the link gone.
     */
    private val linkDead = AtomicBoolean(false)

    /**
     * The one observer allowed to act on "this session's link is dead".
     *
     * Registered once by whoever opened the session (`connectPtp`), never per
     * operation. Exactly one component can therefore tear a connection down, and it
     * is the component that owns the session.
     */
    @Volatile
    var onLinkDead: ((Throwable) -> Unit)? = null

    /**
     * Declare the link dead and notify [onLinkDead] — at most once per session.
     *
     * Called by [link] for wire-level failures and by the transport's own
     * link-broken hook. Idempotent on purpose: a dying link raises several signals at
     * once (command socket, event socket, keepalive), and only the first may start
     * the recovery.
     */
    fun declareLinkDead(error: Throwable) {
        if (!linkDead.compareAndSet(false, true)) return
        onLinkDead?.invoke(error)
    }

    /**
     * Wall-clock time of the last proof that the peer is alive — the instant any
     * command response (OK or error) or camera-sourced event arrived on the wire.
     * Updated from [callLocked] and from the event flow exposed by [events].
     *
     * The keepalive probe in [CameraCore] consults this to decide whether to send
     * another GetDeviceInfo. If a transfer, listing, or spontaneous event happened
     * within the interval the peer is demonstrably alive and we can skip the probe
     * entirely — this avoids starving the mutex with an extra command right after
     * a long data phase.
     */
    private val lastActivityAt = AtomicLong(System.currentTimeMillis())

    val label: String get() = transport.label

    /** Called after every on-write response or camera event — the peer just talked. */
    fun touch() {
        lastActivityAt.set(System.currentTimeMillis())
    }

    /** Milliseconds since the peer last said anything; -1 if unknown. */
    fun idleMs(): Long = System.currentTimeMillis() - lastActivityAt.get()

    fun events(): Flow<CameraEvent> = transport.events().onEach { touch() }

    suspend fun open(): PtpDeviceIdentity = mutex.withLock {
        if (!closed && sessionOpen) return@withLock identity
        // Opening is not a transaction on a live session yet: a failure here is
        // reported to the connect caller, which has nothing to tear down.
        link(declareFailure = false) { transport.open() }
        val deviceInfo = callLocked(PtpOpcode.GET_DEVICE_INFO, intArrayOf(), null, true, false)
        identity = DeviceInfoDecoder.decode(deviceInfo.data)
        openSessionLocked()
        sessionOpen = true
        identity
    }

    /**
     * Open the session, with the one recovery PIMA 15740 itself provides for "already open".
     *
     * `SessionAlreadyOpen (0x201E)` is not a verdict to hand to the user: the standard says a
     * session is open for this initiator and that another one cannot be opened until it is
     * closed. The compliant way out is therefore CloseSession (0x1003) and a fresh
     * OpenSession — nothing invented, both are standard operations, and the retry happens at a
     * transaction boundary like any other command.
     *
     * `DeviceBusy (0x2019)` is handled differently on purpose: it says the responder is
     * occupied, not that a session exists, so there is nothing to close — sending CloseSession
     * there would only earn `SessionNotOpen (0x2003)`. We simply ask again after a pause.
     *
     * PTP/IP fixes no client-side retry cadence or budget; the 300 ms pause and the
     * [MAX_OPEN_SESSION_ATTEMPTS] bound are ours, chosen so a slow responder gets a moment to
     * settle while the user is not left waiting on an open-ended loop. Past the bound the
     * refusal goes out unchanged, code and parameters intact, so the UI can still say which
     * refusal it was.
     */
    private suspend fun openSessionLocked() {
        var attempt = 0
        while (true) {
            attempt++
            val opened = callLocked(
                PtpOpcode.OPEN_SESSION,
                intArrayOf(sessionId),
                null,
                false,
                false,
                allowErrorResponse = true,
            )
            val code = opened.responseCode
            if (code == PtpOpcode.Response.OK) return
            val budgetLeft = attempt < MAX_OPEN_SESSION_ATTEMPTS
            when {
                code == PtpOpcode.Response.SESSION_ALREADY_OPEN && budgetLeft -> {
                    // Release the responder-side session; a refusal here is not fatal, the
                    // OpenSession below is the real test.
                    closeSessionQuietly()
                    delay(OPEN_SESSION_RETRY_DELAY_MS)
                }
                code == PtpOpcode.Response.DEVICE_BUSY && budgetLeft -> {
                    delay(OPEN_SESSION_RETRY_DELAY_MS)
                }
                else -> checkResponse(PtpOpcode.OPEN_SESSION, code, opened.params)
            }
        }
    }

    /** Close the responder-side session, ignoring every outcome. */
    private suspend fun closeSessionQuietly() {
        runCatching {
            val tid = nextTransactionId()
            link(declareFailure = false) { transport.transact(tid, PtpOpcode.CLOSE_SESSION) }
        }
        Unit
    }

    suspend fun execute(
        code: Int,
        params: IntArray = intArrayOf(),
        dataOut: ByteArray? = null,
        expectDataIn: Boolean = false,
    ): PtpTransactionResult = mutex.withLock {
        check(!closed) { "PTP session is closed" }
        // A dead session cannot carry traffic: the wire may be frozen half-way
        // through a packet, so writing another command would only append bytes to a
        // stream that can no longer be re-aligned. Fail fast — the owner of the
        // session is already tearing the connection down.
        if (linkDead.get()) throw CameraLinkException("PTP session link is dead")
        callLocked(code, params, dataOut, expectDataIn, true)
    }

    /**
     * GetDeviceInfo is permitted before OpenSession, so expose it explicitly.
     *
     * This is also the keepalive's PTP-level probe, and for that reason a wire
     * failure here does **not** declare the session dead: the keepalive owns a
     * failure budget and only reports after repeated failures. Every other entry
     * point ([execute], [open]) declares on the first wire failure.
     */
    suspend fun deviceInfo(): PtpTransactionResult = mutex.withLock {
        check(!closed) { "PTP session is closed" }
        callLocked(
            PtpOpcode.GET_DEVICE_INFO,
            intArrayOf(),
            null,
            true,
            false,
            declareFailure = false,
        )
    }

    /**
     * PTP/IP session-level probe (CIPA DC-X005 type 13/14).
     *
     * It deliberately does **not** take the session mutex: the probe runs on
     * the event connection and must stay usable while a long transfer owns
     * the command channel.
     *
     * `false` means "no information" — the device has no event channel, does
     * not implement the probe, or did not answer in time. It never means the
     * link is broken; only the PTP-level probe may draw that conclusion.
     */
    suspend fun ping(timeoutMs: Long = 10_000): Boolean = transport.ping(timeoutMs)

    suspend fun close() {
        mutex.withLock {
            if (closed) return@withLock
            closed = true
            if (sessionOpen) {
                runCatching {
                    val tid = nextTransactionId()
                    val result = link { transport.transact(tid, PtpOpcode.CLOSE_SESSION) }
                    checkResponse(PtpOpcode.CLOSE_SESSION, result.responseCode)
                }
                sessionOpen = false
            }
            runCatching { transport.close() }
            Unit
        }
    }

    private suspend fun callLocked(
        code: Int,
        params: IntArray,
        dataOut: ByteArray?,
        expectDataIn: Boolean,
        ensureSession: Boolean,
        declareFailure: Boolean = true,
        allowErrorResponse: Boolean = false,
    ): PtpTransactionResult {
        if (ensureSession && !sessionOpen) {
            val opened = callLocked(PtpOpcode.OPEN_SESSION, intArrayOf(sessionId), null, false, false)
            checkResponse(PtpOpcode.OPEN_SESSION, opened.responseCode, opened.params)
            sessionOpen = true
        }
        val tid = nextTransactionId()
        val result = link(declareFailure) {
            transport.transact(tid, code, params, dataOut, expectDataIn)
        }
        // Any response — OK or PTP error code — proves the peer is alive; a broken
        // link throws out of [link] before we reach this line.
        touch()
        if (!allowErrorResponse) checkResponse(code, result.responseCode, result.params)
        return result
    }

    private fun checkResponse(code: Int, response: Int, params: List<Long> = emptyList()) {
        if (response != PtpOpcode.Response.OK) {
            throw PtpResponseException(code, response, params)
        }
    }

    /**
     * PIMA 15740 section 9.3.1: transaction IDs run continuously from 0x00000001;
     * 0x00000000 and 0xFFFFFFFF are reserved and never issued. The counter holds
     * the raw 32-bit pattern, so it advances through the whole unsigned range and
     * skips the two reserved values before wrapping back to 1.
     */
    private fun nextTransactionId(): Int {
        while (true) {
            val id = ids.incrementAndGet()
            if (id == 0 || id == -1) continue // 0x00000000 / 0xFFFFFFFF
            return id
        }
    }

    /**
     * Normalise a transport failure and own the verdict.
     *
     * A device that answered with an error code keeps its [PtpResponseException] and
     * the session stays usable. Anything else broke the wire: the session declares
     * itself dead (once) and rethrows, so the caller fails its own operation and the
     * teardown happens in the one place that owns the link.
     */
    private suspend fun <T> link(declareFailure: Boolean = true, block: suspend () -> T): T = try {
        block()
    } catch (error: PtpResponseException) {
        throw error
    } catch (error: CameraLinkException) {
        if (declareFailure) declareLinkDead(error)
        throw error
    } catch (error: IOException) {
        val wrapped = CameraLinkException(
            "PTP link failed: ${error.message ?: error.javaClass.simpleName}",
            error,
        )
        if (declareFailure) declareLinkDead(wrapped)
        throw wrapped
    }

    private companion object {
        /** OpenSession attempts a "session already open" answer earns, first one included. */
        const val MAX_OPEN_SESSION_ATTEMPTS: Int = 3

        /** Pause after CloseSession before asking again — the responder needs it to settle. */
        const val OPEN_SESSION_RETRY_DELAY_MS: Long = 300L
    }
}

/** Decodes the fields of the standard device-info dataset we actually use. */
object DeviceInfoDecoder {
    fun decode(raw: ByteArray?): PtpDeviceIdentity {
        if (raw == null || raw.size < 10) return PtpDeviceIdentity()
        return try {
            val buffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            buffer.short // standard version
            buffer.int // vendor extension id
            buffer.short // vendor extension version
            readString(buffer)
            buffer.short // functional mode
            // OperationsSupported, EventsSupported, DevicePropertiesSupported,
            // CaptureFormats, ImageFormats precede Manufacturer/Model.
            repeat(5) { skipCodeArray(buffer) }
            PtpDeviceIdentity(readString(buffer), readString(buffer))
        } catch (_: RuntimeException) {
            PtpDeviceIdentity()
        }
    }

    private fun skipCodeArray(buffer: ByteBuffer) {
        if (buffer.remaining() < 4) throw IllegalArgumentException("truncated device info")
        val count = buffer.int and 0x7FFFFFFF
        if (count > 0 && buffer.remaining() >= count * 2) {
            buffer.position(buffer.position() + count * 2)
        }
    }

    /**
     * PTP strings are a UINT8 count of UTF-16 code units *including* the
     * terminating 0x0000, plus exactly that many little-endian units. The field
     * spans `units * 2` bytes: reading only `(units - 1) * 2` would leave the
     * terminator in the buffer, so VendorExtensionDesc's successor and every
     * field after it would be parsed two bytes early.
     */
    private fun readString(buffer: ByteBuffer): String {
        if (!buffer.hasRemaining()) return ""
        val units = buffer.get().toInt() and 0xFF
        if (units == 0) return ""
        if (buffer.remaining() < units * 2) return ""
        val bytes = ByteArray(units * 2)
        buffer.get(bytes)
        return PtpContainer.decodeUtf16Le(bytes, units - 1)
    }
}
