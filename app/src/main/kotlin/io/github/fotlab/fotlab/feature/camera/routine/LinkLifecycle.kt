package io.github.fotlab.fotlab.feature.camera.routine

import io.github.fotlab.fotlab.feature.camera.discovery.CameraDevice
import io.github.fotlab.fotlab.feature.camera.model.CameraLink
import io.github.fotlab.fotlab.feature.camera.model.CameraLinkException
import io.github.fotlab.fotlab.feature.camera.protocol.PtpSession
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

    /** Kick off a reconnect attempt when the link was IP-based. */
    fun onStartReconnect(device: CameraDevice)

    /** Mark retry state as Exhausted when the link was USB (nothing can recover it). */
    fun onRetryExhausted(device: CameraDevice)

    /** Stop the daemon — the link is truly gone. */
    fun onDaemonStop()
}

/**
 * Entry point invoked from the transport's [PtpTransport.onLinkBroken] hook.
 * Unlike `runFileOperation` which catches failures inside an explicit call,
 * the hook fires for failures that happen outside one — for example when the
 * event reader hits a closed socket and nobody was actively transacting.
 *
 * This is **not** on the main suspend path of `connect`, so it can run
 * before [active] is assigned; in that case we still tear down the session
 * that `connect` was building and mark the device as failed.
 */
fun handleLinkBroken(
    scope: CoroutineScope,
    transportLabel: String,
    callbacks: HandleLinkBrokenCallbacks,
) {
    val connection = callbacks.currentActive()
    if (connection != null) {
        val device = connection.device
        scope.launch {
            failLink(
                connection,
                CameraLinkException("Link torn down: $transportLabel"),
                object : FailLinkCallbacks {
                    override fun onState(state: CameraConnectionState) = callbacks.onState(state)
                    override fun onJobsCanceled() {} // handled by host before delegating
                    override fun onActiveCleared() {}
                },
            )
            callbacks.onActiveCleared()
            // USB detach is handled by the broadcast receiver and should not
            // be auto-retried; IP flakiness (Wi-Fi jitter, camera sleep) is.
            if (device.link == CameraLink.IP) {
                callbacks.onStartReconnect(device)
            } else {
                callbacks.onRetryExhausted(device)
                callbacks.onDaemonStop()
            }
        }
    } else if (callbacks.currentActive() == null) {
        // No live connection — but we might still be mid-connect.
        // The host will check whether it was Connecting when it receives
        // this state callback.
    }
}

/**
 * Idle-only keepalive — the probe is skipped whenever the camera has said
 * anything recently (a transfer response, a listing, or a spontaneous event).
 *
 * Why decouple "probe" from "interval"? A 30 s RAW download and a 20 s interval
 * collide badly when the probe blindly takes the mutex: the probe queues up
 * behind the transfer, arrives late, and adds unnecessary contention for no
 * signal value — the transfer's own response already proved the peer alive.
 *
 * So the rule is: wake every [intervalSeconds], consult [session.idleMs], and
 * send a GetDeviceInfo **only if** the session has been truly quiet the whole
 * time. If any transaction or camera event landed within the interval the link
 * is demonstrably healthy and we sleep another interval.
 */
fun startKeepalive(
    scope: CoroutineScope,
    device: CameraDevice,
    session: PtpSession,
    getIntervalMs: () -> Long,
    onFail: (Throwable) -> Unit,
): Job {
    return scope.launch {
        while (this.isActive) {
            val intervalMs = getIntervalMs()
            delay(intervalMs)
            if (!this.isActive) return@launch
            if (session.idleMs() < intervalMs) {
                continue
            }
            try {
                session.deviceInfo()
            } catch (error: Throwable) {
                onFail(CameraLinkException("Keepalive probe failed: ${error.message}", error))
                return@launch
            }
        }
    }
}

/**
 * Retry loop — the caller provides everything this routine needs so it does
 * not have to reach back into CameraCore's private fields:
 *
 * - [connectBlock] — run the real connection attempt; returns Unit on success
 * - [retryState] — call to write the current retry state (Retrying / Exhausted / Idle)
 * - [isStillConnected] — check whether the host already gave up or picked a new device
 * - [onDaemonStop] — called when the recovery is truly over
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
): Job {
    retryState(CameraRetryState.Retrying(0, MAX_RECONNECT_ATTEMPTS))
    return scope.launch {
        var attempt = 0
        var currentDelay = RECONNECT_BASE_DELAY_MS
        while (attempt < MAX_RECONNECT_ATTEMPTS && this.isActive) {
            attempt++
            retryState(CameraRetryState.Retrying(attempt, MAX_RECONNECT_ATTEMPTS))
            delay(currentDelay)
            // User may have explicitly disconnected or switched device while
            // we were backing off; bail out cleanly if so.
            if (isStillConnected()) return@launch
            if (isStillIdle()) return@launch
            if (!this.isActive) return@launch
            runCatching { connectBlock() }
                .onSuccess { return@launch }
                .onFailure { currentDelay *= 2 }
        }
        // The recovery is over: the rows that never ran are stamped `failed`,
        // and the user decides whether to put them back.
        retryState(CameraRetryState.Exhausted(device))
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
