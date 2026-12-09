package io.github.fotlab.fotlab.feature.camera.transport

import io.github.fotlab.fotlab.feature.camera.model.CameraEvent
import io.github.fotlab.fotlab.feature.camera.model.CameraLinkException
import io.github.fotlab.fotlab.feature.camera.profile.CameraProfile
import io.github.fotlab.fotlab.feature.camera.protocol.IpPacket
import io.github.fotlab.fotlab.feature.camera.protocol.PtpContainer
import io.github.fotlab.fotlab.feature.camera.protocol.PtpIpType
import io.github.fotlab.fotlab.feature.camera.protocol.PtpOpcode
import io.github.fotlab.fotlab.feature.camera.protocol.PtpTransactionResult
import io.github.fotlab.fotlab.feature.camera.protocol.PtpTransport
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** PTP/IP bearer: init handshake on connect, typed packets for every transaction. */
class IpPtpTransport(
    private val host: String,
    private val port: Int,
    private val profile: CameraProfile,
) : PtpTransport {

    override val label: String get() = "PTP/IP $host"

    override var onLinkBroken: (() -> Unit)? = null

    private val mutex = Mutex()
    private val events = MutableSharedFlow<CameraEvent>(extraBufferCapacity = 64)

    @Volatile private var links: IpLinks? = null
    private var eventJob: Job? = null

    @Volatile private var linkBroken: Boolean = false

    /**
     * Serialises the writes to the event connection.
     *
     * Two producers share that socket: the probe request we send and the probe
     * response we owe the camera. Interleaving two packets on one TCP stream
     * would corrupt the framing, so both go through this lock.
     */
    private val eventWriteMutex = Mutex()

    /** The probe response we are currently waiting for, if any. */
    private val pendingPong = AtomicReference<CompletableDeferred<Unit>?>(null)

    /**
     * Whether this link still speaks the PTP/IP probe.
     *
     * CIPA DC-X005 §2.3.13 obliges the responder to answer a probe request
     * immediately, including while a transfer is running. A responder that
     * stays silent is therefore out of conformance *at that moment* — which is
     * all this flag records. It is scoped to the link that saw the silence and
     * is reset as soon as a new link opens, so a silent camera is never
     * remembered as "does not speak the probe": the next connection tries
     * again, and a firmware update, a reboot or a busier moment cannot leave a
     * permanent verdict behind.
     */
    private val probeSupported = AtomicBoolean(true)

    /**
     * Set while our own probe request is on the wire.
     *
     * Older firmwares answer a packet type they do not know by closing the
     * connection. When that happens right after our probe went out, the
     * honest reading for *this link* is "the probe is not welcome here" — not
     * "the camera is gone". The link-broken report is suppressed once in that
     * case and the probe is switched off for this link only, so an
     * incompatible camera degrades to the plain PTP-level keepalive instead of
     * looping through reconnect after reconnect. The verdict is deliberately
     * not carried over to the next link: that one probes again.
     *
     * The attribution itself is an inference, not a measured device property —
     * a link that really died at that instant is caught by the PTP-level probe
     * that follows, which is why suppressing the report here is safe.
     */
    @Volatile private var probeInFlight: Boolean = false

    override fun events(): Flow<CameraEvent> = events.asSharedFlow()

    override suspend fun open() = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (links != null) return@withLock
            val opened = IpHandshake.open(host, port, profile)
            links = opened
            // A new link always probes again: a silence seen by the previous
            // link says nothing about this one.
            probeSupported.set(true)
            startEventReader(opened.event)
        }
        Unit
    }

    override suspend fun close() = withContext(Dispatchers.IO) {
        mutex.withLock {
            eventJob?.cancel()
            eventJob = null
            linkBroken = false
            probeSupported.set(true)
            pendingPong.get()?.cancel()
            pendingPong.set(null)
            links?.command?.let { runCatching { it.close() } }
            links?.event?.let { runCatching { it.close() } }
            links = null
        }
    }

    /**
     * PTP/IP session-level probe (CIPA DC-X005 type 13/14).
     *
     * The request goes out on the event connection. CIPA DC-X005 §2.3.13
     * requires the responder to answer a probe immediately, *including while a
     * transfer is running* — so the probe must not be queued behind the
     * transaction that owns the command connection, and it never takes the
     * session lock. The response is read by the event reader, which hands it to
     * the waiter registered here.
     *
     * Returns `false` when this link did not answer in time (or has no event
     * connection). That is a statement about the current link only: it disables
     * the probe until the next link is opened, and it is never a verdict on the
     * device. The caller decides what, if anything, to do with it.
     */
    override suspend fun ping(timeoutMs: Long): Boolean {
        val event = links?.event ?: return false
        if (!probeSupported.get()) return false
        val waiter = CompletableDeferred<Unit>()
        pendingPong.set(waiter)
        probeInFlight = true
        return try {
            val answered = withTimeoutOrNull(timeoutMs) {
                eventWriteMutex.withLock {
                    val output = event.getOutputStream()
                    output.write(PtpContainer.ipPing())
                    output.flush()
                }
                waiter.await()
            } != null
            if (!answered) {
                // The device stayed silent. Either the probe is not welcome on
                // this link or the device is not reachable any more — the
                // PTP-level probe tells the two apart, so the probe only
                // switches itself off, and only for this link.
                probeSupported.set(false)
            }
            answered
        } catch (error: IOException) {
            markLinkBroken()
            false
        } finally {
            probeInFlight = false
            pendingPong.compareAndSet(waiter, null)
        }
    }

    override suspend fun transact(
        transactionId: Int,
        code: Int,
        params: IntArray,
        dataOut: ByteArray?,
        expectDataIn: Boolean,
    ): PtpTransactionResult = withContext(Dispatchers.IO) {
        mutex.withLock {
            val link = links ?: throw CameraLinkException("PTP/IP link is not open")
            try {
                val output = link.command.getOutputStream()
                output.write(PtpContainer.ipCommand(code, transactionId, params, dataOut != null))
                if (dataOut != null) {
                    // SendObject data phase: START_DATA(9) + END_DATA(12, all payload
                    // inline in END_DATA, no intermediate DATA(10) chunks).
                    output.write(PtpContainer.ipStartData(transactionId, dataOut.size.toLong()))
                    output.write(PtpContainer.ipData(transactionId, dataOut, end = true))
                }
                output.flush()

                if (!expectDataIn) {
                    return@withLock waitForResponse(link.command.getInputStream(), transactionId)
                }

                // A data-in phase has two possible wire paths: CIPA packets on the
                // command connection, or an independent data socket used for
                // object bytes by some devices. Browsing transactions always use
                // the command connection.

                // The independent data channel carries object bytes only. Browsing
                // operations (storage IDs, object handles, object info) must use the
                // command connection's data phase instead.
                val objectDataOperation = code == PtpOpcode.GET_OBJECT ||
                    code == PtpOpcode.GET_PARTIAL_OBJECT ||
                    code == profile.partialObjectOpcode
                if (profile.extendedInit && objectDataOperation) {
                    val dataSocket = IpHandshake.openDataSocket(link.host)
                    if (dataSocket != null) {
                        return@withLock readDataSocket(link.command.getInputStream(), dataSocket, transactionId)
                    }
                }

                return@withLock readCommandAckPayload(link.command.getInputStream(), transactionId)
            } catch (timeout: SocketTimeoutException) {
                // The peer did not answer in time. That is a slow camera, not
                // a gone camera: a half-open Wi-Fi link looks exactly like
                // this. The link is therefore *not* declared broken here —
                // the keepalive decides, and it needs repeated failures
                // before it gives the link up.
                throw CameraLinkException(
                    "PTP/IP command timed out: ${timeout.message ?: ""}",
                    timeout,
                )
            } catch (error: IOException) {
                markLinkBroken()
                throw CameraLinkException("PTP/IP link failed: ${error.message ?: error.javaClass.simpleName}", error)
            }
        }
    }

    /** Read a single COMMAND_RESPONSE matching [transactionId]; no data phase. */
    private fun waitForResponse(commandIn: InputStream, transactionId: Int): PtpTransactionResult {
        while (true) {
            val packet = IpHandshake.readPacket(commandIn)
            if (packet.type != PtpIpType.COMMAND_RESPONSE) continue
            val response = PtpContainer.parseIpCodePacket(packet)
            if (response.transactionId != transactionId.toLong()) continue
            return PtpTransactionResult(response.code, response.params, null)
        }
    }

    /**
     * Data-in phase on the command connection. CIPA DC-X005 §2.3.6 and
     * §2.3.9–2.3.11 define START_DATA → DATA×N → END_DATA followed by an
     * Operation Response. An operation without a data phase answers with the
     * Operation Response alone; its payload is a response code, transaction ID
     * and parameters, never a data set.
     *
     * Every START_DATA/DATA/END_DATA carries the transaction ID it belongs to.
     * Only the packets of the transaction we opened are collected: a mismatched
     * id means the packet came from somewhere else, and appending it would
     * corrupt this object's bytes silently — the one failure mode here that
     * produces plausible-looking data instead of an error.
     */
    private fun readCommandAckPayload(commandIn: InputStream, transactionId: Int): PtpTransactionResult {
        val expected = transactionId.toLong()
        val chunks = mutableListOf<ByteArray>()
        while (true) {
            val packet = IpHandshake.readPacket(commandIn)
            when (packet.type) {
                PtpIpType.COMMAND_RESPONSE -> {
                    val response = PtpContainer.parseIpCodePacket(packet)
                    if (response.transactionId != expected) continue
                    val data = if (chunks.isEmpty()) {
                        null
                    } else {
                        ByteArray(chunks.sumOf { it.size }).also { all ->
                            var pos = 0
                            for (chunk in chunks) {
                                chunk.copyInto(all, destinationOffset = pos)
                                pos += chunk.size
                            }
                        }
                    }
                    return PtpTransactionResult(response.code, response.params, data)
                }
                PtpIpType.START_DATA -> continue
                PtpIpType.DATA, PtpIpType.END_DATA -> {
                    // payload = transaction ID (4) + bytes; anything shorter than
                    // the id is malformed, so it is dropped rather than read past.
                    if (packet.payload.size < 4) continue
                    if (PtpContainer.ipDataTransactionId(packet) != expected) continue
                    chunks.add(PtpContainer.parseIpDataPayload(packet))
                }
                else -> continue
            }
        }
    }

    /**
     * type-11 Fuji WiFi VID 1227 path.
     *
     * The responder pushes raw TCP on port 55742: 8B LE long totalBytes prefix,
     * then exactly (totalBytes - 8) bytes of file payload, then closes the socket.
     * We read the prefix to know how much payload to expect, read it all, then
     * discard any remaining command-channel frames until we see COMMAND_RESPONSE.
     */
    private fun readDataSocket(
        commandIn: InputStream,
        dataSocket: Socket,
        transactionId: Int,
    ): PtpTransactionResult {
        var responseCode = -1
        var responseParams: List<Long> = emptyList()
        val dataIn = dataSocket.getInputStream()
        val out = ByteArrayOutputStream()
        try {
            // Read the 8B LE long prefix that Fuji uses to declare total length
            // (including the 8B itself). Subtract 8 to get actual payload size.
            val prefix = ByteArray(8)
            val prefixRead = runCatching { readFully(dataIn, prefix) }.getOrDefault(false)
            if (prefixRead) {
                val total = ByteBuffer.wrap(prefix).order(ByteOrder.LITTLE_ENDIAN).long
                val payloadLen = (total - 8).coerceAtLeast(0)
                val buf = ByteArray(minOf(payloadLen, 8 * 1024 * 1024L).toInt())
                var done = 0L
                while (done < payloadLen) {
                    val n = dataIn.read(buf, 0, minOf(buf.size.toLong(), payloadLen - done).toInt())
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    done += n
                }
            }

            // Drain command channel for the status frame.
            while (true) {
                val packet = try { IpHandshake.readPacket(commandIn) } catch (_: IOException) { break }
                if (packet.type == PtpIpType.COMMAND_RESPONSE) {
                    val response = PtpContainer.parseIpCodePacket(packet)
                    if (response.transactionId == transactionId.toLong()) {
                        responseCode = response.code
                        responseParams = response.params
                        break
                    }
                }
            }
        } finally {
            runCatching { dataSocket.close() }
        }
        return PtpTransactionResult(responseCode, responseParams, out.toByteArray())
    }

    private fun readFully(input: InputStream, target: ByteArray): Boolean {
        var done = 0
        while (done < target.size) {
            val count = input.read(target, done, target.size - done)
            if (count < 0) return false
            done += count
        }
        return true
    }

    private fun startEventReader(socket: Socket) {
        eventJob = CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            while (isActive && !linkBroken) {
                try {
                    val packet: IpPacket = IpHandshake.readPacket(socket.getInputStream())
                    when (packet.type) {
                        PtpIpType.EVENT -> {
                            val event = PtpContainer.parseIpCodePacket(packet)
                            events.tryEmit(CameraEvent(event.code, event.transactionId, event.params))
                        }
                        // The camera probes us: CIPA DC-X005 wants a probe
                        // response for every probe request. Staying silent
                        // would let the camera time the session out.
                        PtpIpType.PING -> replyPong(socket)
                        // The answer to our own probe request.
                        PtpIpType.PONG -> pendingPong.get()?.complete(Unit)
                        else -> Unit
                    }
                } catch (_: SocketTimeoutException) {
                    // The event socket's 1 s read timeout is the poll interval, not a
                    // link failure: cameras only send events when something happens.
                    // Treating an idle second as a torn-down link disconnects every
                    // session within a second of a successful handshake.
                    continue
                } catch (error: IOException) {
                    markLinkBroken()
                    break
                }
            }
        }
    }

    /** Answer a probe request from the camera with a probe response. */
    private suspend fun replyPong(socket: Socket) {
        try {
            eventWriteMutex.withLock {
                val output = socket.getOutputStream()
                output.write(PtpContainer.ipPong())
                output.flush()
            }
        } catch (cancel: CancellationException) {
            // The reader is being shut down — that is not a link failure.
            throw cancel
        } catch (error: IOException) {
            markLinkBroken()
        }
    }

    private fun markLinkBroken() {
        if (linkBroken) return
        if (probeInFlight) {
            // The connection died while our own probe request was on the wire.
            // Attribute it to the probe for this link — the probe is switched
            // off here, the link is kept, and the PTP-level probe that follows
            // decides whether the link is really gone. The verdict does not
            // survive into the next link.
            probeSupported.set(false)
            probeInFlight = false
            return
        }
        linkBroken = true
        eventJob?.cancel()
        val callback = onLinkBroken
        onLinkBroken = null
        callback?.invoke()
    }

    private fun OutputStream.write(data: ByteArray) {
        write(data, 0, data.size)
    }
}

