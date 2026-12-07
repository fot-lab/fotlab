package io.github.fotlab.fotlab.feature.camera.protocol

import io.github.fotlab.fotlab.feature.camera.model.CameraEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/** Response of one serialized PTP transaction, with the optional data phase attached. */
data class PtpTransactionResult(
    val responseCode: Int,
    val params: List<Long> = emptyList(),
    val data: ByteArray? = null,
) {
    /**
     * Handle returned by phase-2 operations (SendObject, SendObjectData, CreateObject).
     * PTP puts the new object handle in params[0] of the response phase; derived here
     * so callers don't have to remember the index.
     */
    val phase2ObjectHandle: Long? get() = params.firstOrNull()?.takeIf { it != 0L }
}

/**
 * Common bearer contract. Implementations own framing and link lifetime; they
 * do not know about file semantics, object handles or brand profiles.
 */
interface PtpTransport {
    val label: String

    /**
     * Hook registered by the facade when the transport is handed over to a
     * session. The transport invokes it exactly once when it detects the wire
     * is broken beyond recovery — a closed socket, a vanished USB endpoint, a
     * persistent read error. The callback is the facade's only path to learn
     * about failures that happen outside an explicit [transact] call (for
     * example in an event reader loop). It is never invoked on a normal
     * [close].
     */
    var onLinkBroken: (() -> Unit)?

    /** Bring up the link (USB claim or TCP init handshake). */
    suspend fun open()

    /** Tear down the link and release the underlying handle. */
    suspend fun close()

    /**
     * Send one operation and consume its data/response phases.
     * Implementations serialize concurrent calls.
     */
    suspend fun transact(
        transactionId: Int,
        code: Int,
        params: IntArray = intArrayOf(),
        dataOut: ByteArray? = null,
        expectDataIn: Boolean = false,
    ): PtpTransactionResult

    /** Asynchronous events; an empty flow is valid for links without an event channel. */
    fun events(): Flow<CameraEvent> = emptyFlow()

    /**
     * PTP/IP session-level liveness probe (CIPA DC-X005 "Probe Request" /
     * "Probe Response", packet types 13 and 14).
     *
     * The probe sits *below* the PTP transaction layer: it travels on the event
     * connection, never takes the session mutex and never touches the command
     * socket. That is exactly why it is worth having next to the PTP-level
     * GetDeviceInfo probe — it stays meaningful while a long transfer owns the
     * command channel, and it proves the *session* is still alive during the
     * long idle stretches (a file picker, a settings screen) where no PTP
     * transaction runs at all.
     *
     * Bearers without the concept (USB, Sony HTTP, DLNA) keep the default and
     * report "no probe available". A `false` result never means "the link is
     * broken" — it means "no information"; only the PTP-level probe may judge
     * the link dead.
     */
    suspend fun ping(timeoutMs: Long = 10_000): Boolean = false
}
