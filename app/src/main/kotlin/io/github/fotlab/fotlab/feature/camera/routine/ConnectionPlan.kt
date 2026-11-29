package io.github.fotlab.fotlab.feature.camera.routine

import io.github.fotlab.fotlab.feature.camera.discovery.CameraDevice
import io.github.fotlab.fotlab.feature.camera.profile.CameraProfile
import io.github.fotlab.fotlab.feature.camera.protocol.PtpDeviceIdentity
import io.github.fotlab.fotlab.feature.camera.protocol.PtpSession
import io.github.fotlab.fotlab.feature.camera.action.CameraRoutine

/** Connection state exposed to any future screen without leaking transports. */
sealed class CameraConnectionState {
    object Idle : CameraConnectionState()
    data class Connecting(val device: CameraDevice) : CameraConnectionState()
    data class Connected(
        val device: CameraDevice,
        val profile: CameraProfile,
        /** PTP device identity when known; null for HTTP links that have no PtpSession. */
        val identity: PtpDeviceIdentity? = null,
    ) : CameraConnectionState()
    data class Failed(val device: CameraDevice, val message: String) : CameraConnectionState()
}

/**
 * The state of the automatic recovery that follows a dropped link.
 *
 * The transfer queue reads this. While the link is being recovered the queued transfers
 * wait; when the recovery is given up, the rows that never ran are stamped `failed` and the
 * user decides from there — including the decision to carry a batch over to another camera.
 */
sealed class CameraRetryState {
    /** No recovery is in flight. */
    object Idle : CameraRetryState()

    /** A recovery attempt is running. */
    data class Retrying(val attempt: Int, val maxAttempts: Int) : CameraRetryState()

    /** The recovery gave up: the link is not coming back on its own. */
    data class Exhausted(val device: CameraDevice) : CameraRetryState()
}

/** Internal record of whichever link is currently alive. */
class ActiveConnection(
    val device: CameraDevice,
    val routine: CameraRoutine,
    val repository: io.github.fotlab.fotlab.feature.camera.CameraFileRepository,
    val eventJob: kotlinx.coroutines.Job,
    /** PTP session when [routine.path.isPtp], null for HTTP / DLNA. */
    val ptpSession: PtpSession? = null,
    /** HTTP transport when [routine.path.isHttp], null otherwise. */
    val httpTransport: io.github.fotlab.fotlab.feature.camera.transport.SonyHttpTransport? = null,
    /** DLNA ContentDirectory transport when [routine.path.isDlna], null otherwise. */
    val dlnaTransport: io.github.fotlab.fotlab.feature.camera.transport.DlnaContentDirectoryTransport? = null,
) {
    /** Close whatever transport is alive — PTP / HTTP / DLNA, all no-op-safe. */
    suspend fun closeAll() {
        ptpSession?.close()
        httpTransport?.close()
        dlnaTransport?.close()
    }
}
