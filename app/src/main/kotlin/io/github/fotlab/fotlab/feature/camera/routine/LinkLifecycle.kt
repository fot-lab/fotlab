package io.github.fotlab.fotlab.feature.camera.routine

import io.github.fotlab.fotlab.feature.camera.discovery.CameraDevice
import io.github.fotlab.fotlab.feature.camera.model.CameraLink
import io.github.fotlab.fotlab.feature.camera.model.CameraLinkException
import io.github.fotlab.fotlab.feature.camera.model.PtpResponseException
import io.github.fotlab.fotlab.feature.camera.protocol.PtpSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Max reconnect attempts before giving up and marking the queue as exhausted. */
const val MAX_RECONNECT_ATTEMPTS: Int = 5

/** Initial backoff between reconnect attempts, doubles each round. */
const val RECONNECT_BASE_DELAY_MS: Long = 1_000L

/**
 * How many consecutive PTP-level probe failures are tolerated before the link
 * is declared dead.
 *
 * One failed probe is not proof of a dead link: a camera that is busy with
 * something else, a Wi-Fi hop that dropped one packet, or a socket whose read
 * timed out during a radio handover all produce a single failure while the
 * link is in fact fine. Three in a row is a pattern, and a pattern is what a
 * broken link looks like.
 */
const val MAX_KEEPALIVE_PROBE_FAILURES: Int = 3

/** Pause between two probe attempts inside one keepalive round. */
const val KEEPALIVE_PROBE_RETRY_DELAY_MS: Long = 2_000L

/**
 * How long a PTP/IP probe request waits for its probe response.
 *
 * CIPA DC-X005 section 2.3.13 recommends a timeout of 10 seconds between
 * sending the Probe Request Packet and receiving the Probe Response Packet. A
 * shorter window turns a slow but healthy camera into a device that "does not
 * speak the probe", and the probe is then switched off for that host.
 */
const val KEEPALIVE_PING_TIMEOUT_MS: Long = 10_000L

/**
 * Tear down a dead connection: cancel its event reader, close the transport,
 * and publish a Failed state. Callbacks let the caller decide what else needs
 * to happen (queue, daemon) without this routine knowing about those systems.
 *
 * The [callbacks.onState] is always invoked to publish the Failed state.
 * [callbacks.onJobCancellation] lets the caller cancel any extra jobs it
 * tracks (keepalive, reconnect).
 */
suspend fun failLink(
    connection: ActiveConnection,
    error: Throwable,
    callbacks: FailLinkCallbacks,
) {
    connection.eventJob.cancel()
    callbacks.onJobsCanceled()
    withContext(Dispatchers.IO) { runCatching { connection.closeAll() } }
    callbacks.onState(
        CameraConnectionState.Failed(
            connection.device,
            error.message ?: error.toString(),
        )
    )
}

/** The callouts [failLink] and [handleLinkBroken] make back to the host. */
interface FailLinkCallbacks {
    /** Write the new connection state. */
    fun onState(state: CameraConnectionState)

    /** Cancel any extra jobs the host owns (keepalive, reconnect). */
    fun onJobsCanceled()

    /** The host's active connection is set to null before failLink runs. */
    fun onActiveCleared()
}

interface HandleLinkBrokenCallbacks {
    /** Current active connection snapshot — may race with disconnect; check identity before using. */
    fun currentActive(): ActiveConnection?

    /** Write the new connection state. */
    fun onState(state: CameraConnectionState)

    /** The host's active connection is set to null before failLink runs. */
    fun onActiveCleared()

    /** Cancel any extra jobs the host owns (keepalive, reconnect). */
    fun onJobsCanceled()

    /** Kick off a reconnect attempt when the link was IP-based. */
    fun onStartReconnect(device: CameraDevice)

    /** Mark retry state as Exhausted when the link was USB (nothing can recover it). */
    fun onRetryExhausted(device: CameraDevice, attempts: Int)

    /** Stop the daemon — the link is truly gone. */
    fun onDaemonStop()
}

/**
 * The single teardown-and-recover entry point for every "the link died" signal.
 *
 * Two different signals report the same physical failure: the transport's event
 * reader hits the closed socket, and the keepalive probe times out. They used to
 * take different routes — one tore the connection down and scheduled a reconnect,
 * the other only cleared the connection — and whichever arrived second would
 * wipe the connection the recovery was about to use. Both now land here, so the
 * teardown happens once and the recovery is always scheduled.
 *
 * The caller owns the "only once" decision (see the guard in CameraCore): this
 * routine performs the teardown for the connection that is alive at the moment
 * it runs and does nothing when there is none.
 */
fun handleLinkBroken(
    scope: CoroutineScope,
    error: Throwable,
    callbacks: HandleLinkBrokenCallbacks,
) {
    val connection = callbacks.currentActive() ?: return
    val device = connection.device
    scope.launch {
        failLink(
            connection,
            error,
            object : FailLinkCallbacks {
                override fun onState(state: CameraConnectionState) = callbacks.onState(state)
                override fun onJobsCanceled() = callbacks.onJobsCanceled()
                override fun onActiveCleared() = callbacks.onActiveCleared()
            },
        )
        callbacks.onActiveCleared()
        // USB detach is handled by the broadcast receiver and should not
        // be auto-retried; IP flakiness (Wi-Fi jitter, camera sleep) is.
        if (device.link == CameraLink.IP) {
            callbacks.onStartReconnect(device)
        } else {
            callbacks.onRetryExhausted(device, attempts = 0)
            callbacks.onDaemonStop()
        }
    }
}

/**
 * Idle-only keepalive — two probes that cover each other's blind spots.
 *
 * **The PTP-level probe** (GetDeviceInfo) sits above the transaction layer: it
 * proves the *command* socket still works, but it needs the session mutex, so
 * it is skipped whenever the camera said something recently (a transfer
 * response, a listing, or a spontaneous event).
 *
 * Why decouple "probe" from "interval"? A 30 s RAW download and a 20 s interval
 * collide badly when the probe blindly takes the mutex: the probe queues up
 * behind the transfer, arrives late, and adds unnecessary contention for no
 * signal value — the transfer's own response already proved the peer alive.
 *
 * **The PTP/IP session probe** (CIPA DC-X005 type 13/14) sits below it: it
 * travels on the event connection, never takes the mutex and never touches the
 * command socket. It is the only probe that still runs during a long idle
 * stretch — a file picker, a settings screen — and the only one that keeps
 * traffic on the event channel, which is what stops a camera from timing the
 * session out while nothing is being transferred.
 *
 * Neither probe judges the link on a single failure. A device that answers
 * with a PTP error code has demonstrably spoken, so that is not a failure at
 * all; an I/O failure has to repeat [MAX_KEEPALIVE_PROBE_FAILURES] times before
 * the link is declared dead.
 */
fun startKeepalive(
    scope: CoroutineScope,
    device: CameraDevice,
    session: PtpSession,
    getIntervalMs: () -> Long,
    onFail: (Throwable) -> Unit,
): Job {
    return scope.launch {
        // Not every camera implements the PTP/IP probe. One unanswered request
        // switches it off for this link; the PTP-level probe below stays the
        // authority on whether the link is alive.
        var pingEnabled = true
        while (this.isActive) {
            val intervalMs = getIntervalMs()
            delay(intervalMs)
            if (!this.isActive) return@launch

            // Something happened on the wire recently — a transfer response, a
            // listing, a spontaneous event. The peer is demonstrably alive and
            // a probe would only add contention.
            if (session.idleMs() < intervalMs) {
                continue
            }

            if (pingEnabled) {
                val answered = try {
                    session.ping(KEEPALIVE_PING_TIMEOUT_MS)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Throwable) {
                    false
                }
                if (!answered) {
                    pingEnabled = false
                }
            }

            val failure = probeSession(session)
            if (failure == null) continue
            onFail(
                CameraLinkException(
                    "Keepalive probe failed $MAX_KEEPALIVE_PROBE_FAILURES times in a row: " +
                        (failure.message ?: failure.javaClass.simpleName),
                    failure,
                ),
            )
            return@launch
        }
    }
}

/**
 * Run the PTP-level probe until it succeeds or the failure budget is spent.
 *
 * A [PtpResponseException] means the device answered with an error code: the
 * wire is alive and only the request was refused, so the probe stops there and
 * reports success. Only an I/O level failure counts, and it has to repeat
 * before the caller is told the link died.
 */
private suspend fun probeSession(session: PtpSession): Throwable? {
    var attempt = 0
    while (attempt < MAX_KEEPALIVE_PROBE_FAILURES) {
        attempt++
        try {
            session.deviceInfo()
            return null
        } catch (cancel: CancellationException) {
            // The keepalive job was cancelled — that is a shutdown, not a
            // broken link, and it must not be reported as one.
            throw cancel
        } catch (refusal: PtpResponseException) {
            // The device talked back; refusing the request says nothing about
            // the health of the link.
            return null
        } catch (error: Throwable) {
            if (attempt >= MAX_KEEPALIVE_PROBE_FAILURES) return error
            delay(KEEPALIVE_PROBE_RETRY_DELAY_MS)
        }
    }
    return null
}

/**
 * Retry loop — the caller provides everything this routine needs so it does
 * not have to reach back into CameraCore's private fields:
 *
 * - [connectBlock] — run the real connection attempt; returns Unit on success
 * - [retryState] — call to write the current retry state (Waiting / Attempting / Exhausted)
 * - [isStillConnected] — check whether the host already gave up or picked a new device
 * - [isStillIdle] — check whether the host is back to Idle state
 * - [onDaemonStop] — called when the recovery is truly over
 * - [maxAttempts] — total number of attempts before giving up (1-based count)
 * - [baseDelayMs] — initial backoff in milliseconds; doubled after each failure
 *
 * During the backoff the loop reports [CameraRetryState.Waiting] once per second so
 * the UI can animate a live countdown. Right before calling [connectBlock] it reports
 * [CameraRetryState.Attempting] so the UI can switch to "trying now" wording.
 *
 * Returns the Job so the host can cancel it (e.g. user disconnected mid-retry).
 */
fun startReconnect(
    scope: CoroutineScope,
    device: CameraDevice,
    connectBlock: suspend () -> Unit,
    retryState: (CameraRetryState) -> Unit,
    isStillConnected: () -> Boolean,
    isStillIdle: () -> Boolean,
    onDaemonStop: () -> Unit,
    maxAttempts: Int,
    baseDelayMs: Long,
): Job {
    return scope.launch {
        var currentDelay = baseDelayMs
        var attempt = 0
        while (attempt < maxAttempts && this.isActive) {
            attempt++

            // Countdown ticking loop: report Waiting once per second so the UI
            // can show a live "X seconds until next attempt" display.
            var remainingMs = currentDelay
            while (remainingMs > 0 && this.isActive) {
                val remainingSeconds = ((remainingMs + 999) / 1000L).toInt().coerceAtLeast(1)
                retryState(CameraRetryState.Waiting(attempt, maxAttempts, remainingSeconds))
                val tick = minOf(remainingMs, 1000L)
                delay(tick)
                remainingMs -= tick
                if (isStillConnected()) return@launch
                if (isStillIdle()) return@launch
                if (!this.isActive) return@launch
            }

            if (!this.isActive) return@launch
            if (isStillConnected()) return@launch
            if (isStillIdle()) return@launch

            retryState(CameraRetryState.Attempting(attempt, maxAttempts))
            runCatching { connectBlock() }
                .onSuccess { return@launch }
                .onFailure { currentDelay *= 2 }
        }
        // The recovery is over: the rows that never ran are stamped `failed`,
        // and the user decides whether to put them back.
        retryState(CameraRetryState.Exhausted(device, attempt))
        onDaemonStop()
    }
}

/** Retry the most recently failed or disconnected device. */
fun retry(
    lastSeenDevice: CameraDevice?,
    reconnectActive: Boolean,
    isConnecting: Boolean,
    startReconnect: (CameraDevice) -> Unit,
): Boolean {
    val last = lastSeenDevice ?: return false
    if (reconnectActive) return false
    if (isConnecting) return false
    startReconnect(last)
    return true
}
