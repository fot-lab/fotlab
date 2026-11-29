package io.github.fotlab.fotlab.feature.camera

import android.content.Context
import android.content.IntentFilter
import android.net.Uri
import io.github.fotlab.fotlab.feature.camera.discovery.CameraDevice
import io.github.fotlab.fotlab.feature.camera.discovery.CameraDiscovery
import io.github.fotlab.fotlab.feature.camera.discovery.UsbCameraDiscovery
import io.github.fotlab.fotlab.feature.camera.model.CameraEvent
import io.github.fotlab.fotlab.feature.camera.model.CameraLinkException
import io.github.fotlab.fotlab.feature.camera.model.CameraQueueBatch
import io.github.fotlab.fotlab.feature.camera.model.CameraQueueItem
import io.github.fotlab.fotlab.feature.camera.model.PTP_PARENT_ROOT
import io.github.fotlab.fotlab.feature.camera.model.PtpMediaFilter
import io.github.fotlab.fotlab.feature.camera.model.PtpObject
import io.github.fotlab.fotlab.feature.camera.action.CameraRoutine
import io.github.fotlab.fotlab.feature.camera.action.TransportPath
import io.github.fotlab.fotlab.feature.camera.profile.CameraProfile
import io.github.fotlab.fotlab.feature.camera.profile.CameraProfileResolver
import io.github.fotlab.fotlab.feature.camera.protocol.PtpDeviceIdentity
import io.github.fotlab.fotlab.feature.camera.protocol.PtpSession
import io.github.fotlab.fotlab.feature.camera.protocol.PtpTransport
import io.github.fotlab.fotlab.feature.camera.transport.IpPtpTransport
import io.github.fotlab.fotlab.feature.camera.transport.UsbPtpTransport
import io.github.fotlab.fotlab.feature.library.LibraryCore
import io.github.fotlab.fotlab.feature.library.LibraryRoot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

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

private class ActiveConnection(
    val device: CameraDevice,
    val routine: CameraRoutine,
    val repository: CameraFileRepository,
    val eventJob: Job,
    /** PTP session when [routine.protocol] is PTP, null for HTTP. */
    val ptpSession: PtpSession? = null,
    /** HTTP transport when [routine.protocol] is HTTP_SONY, null for PTP. */
    val httpTransport: io.github.fotlab.fotlab.feature.camera.transport.SonyHttpTransport? = null,
) {
    /** Close whatever transport is alive — PTP or HTTP, both branches are no-op-safe. */
    suspend fun closeAll() {
        ptpSession?.close()
        httpTransport?.close()
    }
}

/**
 * Process-wide facade for the camera feature.
 *
 * Owns discovery, the single active PTP session and the file repository. The
 * transport and profile are implementation details here: callers see devices,
 * connection state, device events and file operations.
 *
 * Two properties matter for the rest of the feature:
 *
 * - **One session at a time.** [connect] closes whatever was connected before, so
 *   there is never a second half-open link competing for the camera.
 * - **A dead link ends the session.** A transport failure is not a failed
 *   command; it means the camera is gone. The facade converts it into a
 *   [CameraConnectionState.Failed] state and releases the resources, instead of
 *   leaving a session that answers nothing.
 */
object CameraCore {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var discovery: CameraDiscovery? = null

    @Volatile
    private var preference: CameraPreference? = null

    /** The live settings; the defaults apply until the user stores something. */
    private val _settings = MutableStateFlow(CameraSettings())
    val settings: StateFlow<CameraSettings> = _settings.asStateFlow()

    /** Set once the user changes a value, so a late store read cannot undo it. */
    @Volatile
    private var mdnsTimeoutTouched = false

    @Volatile
    private var keepaliveIntervalTouched = false

    @Volatile
    private var ptpStdOnlyTouched = false

    @Volatile
    private var active: ActiveConnection? = null

    @Volatile
    private var reconnectJob: Job? = null

    @Volatile
    private var keepaliveJob: Job? = null

    private val _devices = MutableStateFlow<List<CameraDevice>>(emptyList())
    val devices: StateFlow<List<CameraDevice>> = _devices.asStateFlow()

    private val _state = MutableStateFlow<CameraConnectionState>(CameraConnectionState.Idle)
    val state: StateFlow<CameraConnectionState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<CameraEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<CameraEvent> = _events.asSharedFlow()

    private val _lastEvent = MutableStateFlow<CameraEvent?>(null)
    val lastEvent: StateFlow<CameraEvent?> = _lastEvent.asStateFlow()

    private val _retryState = MutableStateFlow<CameraRetryState>(CameraRetryState.Idle)

    /**
     * The state of the link recovery.
     *
     * The queue follows it: a recovery that succeeds lets the queued transfers run on, and
     * a recovery that is given up ends the queue's wait by stamping the unfinished rows
     * `failed`.
     */
    val retryState: StateFlow<CameraRetryState> = _retryState.asStateFlow()

    @Volatile
    private var usbWatcher: android.content.BroadcastReceiver? = null

    /**
     * The transfer queue (`FOTLAB-DATABS-000004`).
     *
     * The queue is the driver of a transfer: the screen appends rows to it and the transfer
     * service reads them back, so an interrupted transfer is still queued and runs again once
     * a camera is available.
     */
    @Volatile
    private var queue: CameraQueueManager? = null

    /** The pre-prepare fallback: nothing is running, and the queue is empty. */
    private val emptyQueueRunning = MutableStateFlow<CameraQueueItem?>(null)

    /** Call once from the application class. */
    fun prepare(context: Context) {
        val applicationContext = context.applicationContext
        appContext = applicationContext
        val engine = CameraDiscovery(applicationContext)
        discovery = engine
        val prefs = CameraPreference(applicationContext)
        preference = prefs
        queue = CameraQueueManager(applicationContext)
        watchUsbHotPlug(applicationContext, engine)
        // The link's fate drives the queue: a recovery that is given up ends the wait of
        // the rows that never ran, and the user decides from there.
        scope.launch {
            _retryState.collect { state ->
                if (state is CameraRetryState.Exhausted) {
                    runCatching { queue?.failUnfinished() }
                }
            }
        }
        // The stored values are loaded once, in the background: the first discovery
        // uses the defaults and a value that lands later is picked up by the next one.
        scope.launch {
            runCatching {
                prefs.mdnsTimeoutSeconds.collect { stored ->
                    // A value the user just set wins over a slower disk read: the
                    // collector must never revert a choice that was already made.
                    if (stored != null && !mdnsTimeoutTouched) {
                        _settings.update { current ->
                            current.copy(
                                mdnsTimeoutSeconds = CameraSettings.clampMdnsTimeout(stored),
                            )
                        }
                    }
                }
            }
        }
        scope.launch {
            runCatching {
                prefs.keepaliveIntervalSeconds.collect { stored ->
                    if (stored != null && !keepaliveIntervalTouched) {
                        _settings.update { current ->
                            current.copy(
                                keepaliveIntervalSeconds = CameraSettings.clampKeepaliveInterval(stored),
                            )
                        }
                    }
                }
            }
        }
        scope.launch {
            runCatching {
                prefs.ptpStdOnly.collect { stored ->
                    if (stored != null && !ptpStdOnlyTouched) {
                        _settings.update { current ->
                            current.copy(ptpStdOnly = stored)
                        }
                    }
                }
            }
        }
    }

    /**
     * React to a camera being plugged in or pulled out.
     *
     * Attaching one refreshes the device list, so the user does not have to
     * press Refresh; detaching the camera that is currently connected ends the
     * session instead of leaving a link that answers nothing.
     */
    private fun watchUsbHotPlug(context: Context, engine: CameraDiscovery) {
        if (usbWatcher != null) return
        val receiver = engine.usbDiscovery.hotPlugReceiver(
            onAttached = {
                scope.launch {
                    runCatching { discover() }.onFailure {
                        // A device that vanished mid-scan simply yields no new entry.
                    }
                }
            },
            onDetached = { device ->
                scope.launch {
                    val current = active ?: return@launch
                    val connected = current.device as? CameraDevice.Usb ?: return@launch
                    if (connected.device.deviceId == device.deviceId) {
                        // The camera is gone, and no recovery can bring a detached USB
                        // camera back: the queue's wait ends here.
                        _retryState.value = CameraRetryState.Exhausted(connected)
                        disconnect(userInitiated = false)
                    }
                }
            },
        )
        val filter = android.content.IntentFilter().apply {
            UsbCameraDiscovery.HOT_PLUG_ACTIONS.forEach { addAction(it) }
        }
        context.registerReceiver(receiver, filter)
        usbWatcher = receiver
    }

    suspend fun discover(): List<CameraDevice> {
        val engine = discovery ?: throw IllegalStateException("CameraCore.prepare() was not called")
        val found = engine.discover(mdnsTimeoutMs())
        _devices.value = found
        return found
    }

    /** The mDNS window in milliseconds, from the user's setting. */
    private fun mdnsTimeoutMs(): Long =
        _settings.value.mdnsTimeoutSeconds * 1000L

    /**
     * Store the mDNS timeout (in seconds) and apply it to the next discovery.
     *
     * The clamp lives in [CameraSettings] so the drawer, the store and the probe
     * agree on what is a legal value.
     */
    fun setMdnsTimeoutSeconds(seconds: Int) {
        val clamped = CameraSettings.clampMdnsTimeout(seconds)
        mdnsTimeoutTouched = true
        _settings.value = _settings.value.copy(mdnsTimeoutSeconds = clamped)
        val prefs = preference ?: return
        scope.launch { runCatching { prefs.setMdnsTimeoutSeconds(clamped) } }
    }

    /**
     * Store the keepalive interval (in seconds) and apply it to a live link.
     *
     * A connected network camera restarts its probe schedule with the new interval,
     * so the change is not deferred to the next connection.
     */
    fun setKeepaliveIntervalSeconds(seconds: Int) {
        val clamped = CameraSettings.clampKeepaliveInterval(seconds)
        keepaliveIntervalTouched = true
        _settings.value = _settings.value.copy(keepaliveIntervalSeconds = clamped)
        // The live link picks the new interval up right away, whether or not the
        // value could be persisted.
        val connection = active
        if (connection != null &&
            connection.device.link == io.github.fotlab.fotlab.feature.camera.model.CameraLink.IP
        ) {
            startKeepalive(connection.device)
        }
        val prefs = preference ?: return
        scope.launch { runCatching { prefs.setKeepaliveIntervalSeconds(clamped) } }
    }

    /**
     * Store the "standard PTP only" flag.
     *
     * A change takes effect on the **next** connection — the `PtpFileOperations` is
     * built in [connect], so a live session keeps whatever flag it was born with.
     * Toggle away from a broken vendor opcode mid-session: disconnect and reconnect.
     */
    fun setPtpStdOnly(value: Boolean) {
        ptpStdOnlyTouched = true
        _settings.value = _settings.value.copy(ptpStdOnly = value)
        val prefs = preference ?: return
        scope.launch { runCatching { prefs.setPtpStdOnly(value) } }
    }

    suspend fun connect(device: CameraDevice, preferAlternateGuid: Boolean = false) {
        val context = appContext ?: throw IllegalStateException("CameraCore.prepare() was not called")
        val engine = discovery ?: throw IllegalStateException("CameraCore.prepare() was not called")
        disconnect()
        lastSeenDevice = device
        _state.value = CameraConnectionState.Connecting(device)
        try {
            if (device is CameraDevice.Usb) {
                ensureUsbPermission(context, device, engine)
            }
            val profile = CameraProfileResolver.resolve(
                manufacturer = device.manufacturer,
                model = device.model,
                vendorId = device.vendorId,
                link = device.link,
                preferAlternateGuid = preferAlternateGuid,
            )

            val errors = mutableListOf<String>()
            when (device) {
                // USB has exactly one transport path — no fallback.
                is CameraDevice.Usb -> connectPtp(device, engine, profile, context)

                is CameraDevice.Ip -> connectIpWithFallback(device, engine, profile, context, errors)
            }
            if (errors.isNotEmpty()) {
                val dumpBlock = when (device) {
                    is CameraDevice.Ip -> device.discoveryDump.joinToString("\n\n")
                    else -> null
                }
                val message = if (dumpBlock != null) {
                    "$dumpBlock\n\n--- Connection attempts ---\n${errors.joinToString("\n")}"
                } else {
                    errors.joinToString("\n")
                }
                throw CameraLinkException(message)
            }

            reconnectJob?.cancel()
            reconnectJob = null
            startKeepalive(device)
            appContext?.let { ctx -> CameraConnectionDaemon.start(ctx, device.displayName) }
            _retryState.value = CameraRetryState.Idle
            scope.launch {
                val manager = queue ?: return@launch
                val serviceContext = appContext ?: return@launch
                if (manager.pending().isNotEmpty()) {
                    CameraTransferService.start(serviceContext)
                }
            }
        } catch (error: Throwable) {
            _state.value = CameraConnectionState.Failed(device, error.message ?: error.toString())
            throw error
        }
    }

    /**
     * Try every plausible transport path for an IP camera in order:
     *   1. PTP/IP standard (CIPA type-12, port 15740 or discovery-reported port)
     *   2. PTP/IP Fuji WiFi (CIPA type-11, ports 55740/55741, extended init)
     *   3. Sony HTTP JSON-RPC — first the URL the camera advertised over SSDP,
     *      then common guessed paths on the same host in case it has an HTTP
     *      API but did not broadcast ScalarWebAPI.
     *
     * The first variant that opens successfully wins; every failed attempt is
     * appended to [errors] with the exact transport/URL that was tried, so the
     * user sees the full picture when *all* paths fail.
     */
    private suspend fun connectIpWithFallback(
        device: CameraDevice.Ip,
        engine: CameraDiscovery,
        profile: CameraProfile,
        context: Context,
        errors: MutableList<String>,
    ) {
        // Variant 1 — PTP/IP standard CIPA type-12. Use whatever port the
        // discovery layer reported (default 15740) on the standard profile.
        runCatching { connectPtp(device, engine, profile, context) }
            .onSuccess { return }
            .onFailure { errors.add("PTP/IP std (port ${device.port}): ${it.message}") }

        // Variant 2 — PTP/IP Fuji WiFi CIPA type-11. Many Sony, Canon and other
        // cameras that do not speak CIPA type-12 answer on these ports with
        // the extended 82-byte init handshake, regardless of their brand.
        runCatching {
            val fujiProfile = profile.copy(initPort = 55740, extendedInit = true)
            val fujiDevice = device.copy(port = 55740)
            connectPtp(fujiDevice, engine, fujiProfile, context)
        }.onSuccess { return }
            .onFailure { errors.add("PTP/IP Fuji (port 55740): ${it.message}") }

        // Variant 3 — Sony HTTP JSON-RPC. We always try this even when the
        // camera did not advertise ScalarWebAPI: the discovered URL first,
        // then Sony's canonical API port (10000, where Camera Remote API beta
        // always listens), then common guessed paths on the same host.
        val httpCandidates = buildList {
            device.actionListUrl?.let { add(it) }
            // Sony Camera Remote API beta (Smart Remote Control) exposes its
            // HTTP JSON-RPC on port 10000 at /sony; the Location header port
            // (e.g. 64321) is only the UPnP description endpoint.
            add("http://${device.host}:10000/sony")
            add("http://${device.host}:${device.port}/sony")
            add("http://${device.host}/sony")
            add("http://${device.host}:8080/sony")
        }
        for (baseUrl in httpCandidates) {
            runCatching { connectHttpSony(device, profile, context, baseUrl) }
                .onSuccess { return }
                .onFailure { errors.add("Sony HTTP ($baseUrl): ${it.message}") }
        }
    }

    // ── Transport-specific connect paths ─────────────────────────────────

    private suspend fun connectPtp(
        device: CameraDevice,
        engine: CameraDiscovery,
        profile: CameraProfile,
        context: Context,
    ) {
        val transport = transportForPtp(engine, device, profile)
        val session = PtpSession(transport, profile.sessionId)
        transport.onLinkBroken = { handleLinkBroken(transport.label) }
        val identity = session.open()
        val path = resolvePtpPath(device, profile)
        val routine = CameraRoutine.forPtp(
            session = session,
            path = path,
            profile = profile,
            ptpStdOnly = _settings.value.ptpStdOnly,
        )
        val eventJob = scope.launch {
            session.events().collect { event ->
                _lastEvent.value = event
                _events.emit(event)
            }
        }
        active = ActiveConnection(
            device = device,
            routine = routine,
            repository = CameraFileRepository(context, routine),
            eventJob = eventJob,
            ptpSession = session,
        )
        _state.value = CameraConnectionState.Connected(device, profile, identity)
    }

    private suspend fun connectHttpSony(
        device: CameraDevice.Ip,
        profile: CameraProfile,
        context: Context,
        baseUrl: String,
    ) {
        val transport = io.github.fotlab.fotlab.feature.camera.transport.SonyHttpTransport(baseUrl)
        transport.onLinkBroken = { handleLinkBroken(transport.label) }
        val path = TransportPath.HTTP_IP_SONY_NEX
        val routine = CameraRoutine.forHttp(
            transport = transport,
            path = path,
            profile = profile,
        )
        val eventJob = scope.launch { /* no-op: HTTP has no PTP event stream */ }
        active = ActiveConnection(
            device = device,
            routine = routine,
            repository = CameraFileRepository(context, routine),
            eventJob = eventJob,
            httpTransport = transport,
        )
        _state.value = CameraConnectionState.Connected(device, profile, identity = null)
    }

    /**
     * Pick the exact [TransportPath] for a PTP session from device info
     * and the resolved profile. This is the single place that decides
     * whether a connection gets the generic ISO path or a vendor block.
     *
     * The ptpStdOnly flag is *not* applied here — it is evaluated at
     * operation time inside [PtpExecutor] so the routine still tries the
     * vendor opcode first, then falls back to standard when the device
     * refuses (which is how we discover the real capability).
     */
    private fun resolvePtpPath(device: CameraDevice, profile: CameraProfile): TransportPath {
        val isUsb = device is CameraDevice.Usb
        val family = profile.family
        return when {
            family == io.github.fotlab.fotlab.feature.camera.profile.CameraFamily.SONY && isUsb ->
                TransportPath.PTP_USB_SONY_0X92XX
            family == io.github.fotlab.fotlab.feature.camera.profile.CameraFamily.SONY && !isUsb ->
                TransportPath.PTP_IP_STD_ISO
            family == io.github.fotlab.fotlab.feature.camera.profile.CameraFamily.CANON && isUsb ->
                TransportPath.PTP_USB_CANON_0X91XX
            family == io.github.fotlab.fotlab.feature.camera.profile.CameraFamily.CANON && !isUsb ->
                TransportPath.PTP_IP_CANON_0X91XX
            family == io.github.fotlab.fotlab.feature.camera.profile.CameraFamily.NIKON && isUsb ->
                TransportPath.PTP_USB_NIKON_0X90XX
            family == io.github.fotlab.fotlab.feature.camera.profile.CameraFamily.NIKON && !isUsb ->
                TransportPath.PTP_IP_NIKON_0X90XX
            family == io.github.fotlab.fotlab.feature.camera.profile.CameraFamily.FUJIFILM && isUsb ->
                TransportPath.PTP_USB_FUJI_0XD2XX
            else -> if (isUsb) TransportPath.PTP_USB_STD_ISO else TransportPath.PTP_IP_STD_ISO
        }
    }

    /**
     * Closes the session.
     *
     * @param userInitiated `true` when the user asked for it. An explicit disconnect leaves
     *   the queue's rows alone: they wait for the next camera. A link that went away on its
     *   own is a different matter — the recovery either brings it back or ends the wait.
     */
    suspend fun disconnect(userInitiated: Boolean = true) {
        reconnectJob?.cancel()
        reconnectJob = null
        keepaliveJob?.cancel()
        keepaliveJob = null
        val current = active ?: run {
            _state.value = CameraConnectionState.Idle
            return
        }
        active = null
        current.eventJob.cancel()
        withContext(Dispatchers.IO) { runCatching { current.closeAll() } }
        appContext?.let { ctx -> CameraConnectionDaemon.stop(ctx) }
        _state.value = CameraConnectionState.Idle
        if (userInitiated) {
            _retryState.value = CameraRetryState.Idle
        }
    }

    fun isConnected(): Boolean = active != null

    fun repository(): CameraFileRepository = active?.repository
        ?: throw IllegalStateException("No camera session is connected")

    suspend fun storages() = runFileOperation { repository -> repository.storages() }

    suspend fun objects(
        storageId: Long,
        parent: Long = PTP_PARENT_ROOT,
        filter: PtpMediaFilter = PtpMediaFilter.ALL,
    ) = runFileOperation { repository -> repository.objects(storageId, parent, filter) }

    suspend fun thumbnail(handle: Long) = runFileOperation { repository -> repository.thumbnail(handle) }

    /**
     * The file name of an object on the device, or `null` when the device does not know the
     * handle.
     *
     * A dead link is not swallowed here: it is the caller's signal that the session is gone.
     */
    suspend fun objectName(handle: Long): String? =
        runFileOperation { repository -> repository.objectName(handle) }

    /**
     * The handle of the object with this name in this folder, or `null` when there is none.
     *
     * This is how a queued transfer is carried over to another camera: a PTP handle is
     * device-local, so the file is looked up by name in the folder the row remembers.
     */
    suspend fun findObjectByName(storageId: Long, parent: Long, name: String): Long? =
        runFileOperation { repository -> repository.findObjectByName(storageId, parent, name) }

    /** Builds grid objects from known handles so the transfer service needs no UI types. */
    suspend fun download(handles: Collection<Long>, target: Uri? = null): List<Uri> {
        val connection = active ?: throw IllegalStateException("No camera session is connected")
        val objects = withContext(Dispatchers.IO) {
            handles.map { handle ->
                val info = connection.routine.objectInfo(handle)
                PtpObject(
                    handle = handle,
                    name = info.name.ifEmpty { handle.toString() },
                    format = info.format,
                    sizeBytes = info.sizeBytes,
                    storageId = info.storageId,
                    parent = info.parent,
                    hasThumbnail = info.thumbBytes > 0,
                )
            }
        }
        return runFileOperation { repository -> repository.download(objects, target) }
    }

    /**
     * Register downloaded camera files in the library's virtual root.
     *
     * Called by the transfer service right after a queued download completes — the file now
     * lives on the phone and the library should know about it so the user can view it from
     * the library grid without a separate manual import.
     *
     * The import targets [LibraryRoot.ID] (top level) by default. A future iteration may let
     * the caller specify a collection or subfolder instead of the root — the [targetParentId]
     * parameter placeholder keeps that door open so this method's signature does not have
     * to grow later.
     */
    suspend fun addToLibraryRoot(
        uris: List<Uri>,
        // TODO: allow caller to specify a virtual parent (collection) instead of always the root
        targetParentId: Long = LibraryRoot.ID,
    ) {
        if (uris.isEmpty()) return
        runCatching { LibraryCore.importUris(targetParentId, uris) }
    }

    /**
     * Creates a folder in the given storage and parent folder.
     *
     * The device decides whether it supports the operation: a camera that refuses answers with
     * a response code, which reaches the screen as an ordinary error.
     */
    suspend fun createFolder(storageId: Long, parent: Long, name: String): Long =
        runFileOperation { repository ->
            repository.createFolder(storageId, parent, name)
        }

    suspend fun delete(handles: Collection<Long>) =
        runFileOperation { repository -> repository.delete(handles.toList()) }

    suspend fun upload(source: Uri, storageId: Long, parent: Long) =
        runFileOperation { repository -> repository.upload(source, storageId, parent) }

    // --- Transfer queue (`FOTLAB-DATABS-000004`) ---

    /** The queue manager; the facade's way into the transfer queue. */
    fun queueManager(): CameraQueueManager =
        queue ?: error("CameraCore.prepare(context) must be called before use")

    /** The queued batches, newest first. Empty before the facade is prepared. */
    fun queueBatches(): Flow<List<CameraQueueBatch>> =
        queue?.observeBatches() ?: emptyFlow()

    /** The transfer currently in flight, or `null` when nothing is running. */
    fun queueRunning(): StateFlow<CameraQueueItem?> = queue?.running ?: emptyQueueRunning

    /**
     * The queued transfers that already carry one of [entries]' identities.
     *
     * A transfer's identity is its direction plus both URIs; the screen asks this before it
     * appends anything, so it can ask the user whether to overwrite.
     */
    suspend fun findQueueDuplicates(entries: List<CameraQueueManager.QueueEntry>) =
        queueManager().findDuplicates(entries)

    /** Appends transfers to the queue; every entry of one action shares a batch key. */
    suspend fun enqueueTransfers(
        batchAdd: String,
        entries: List<CameraQueueManager.QueueEntry>,
    ) = queueManager().enqueue(batchAdd, entries)

    /** Replaces the queued transfers that carry the same identities, then queues them again. */
    suspend fun overwriteTransfers(
        batchAdd: String,
        entries: List<CameraQueueManager.QueueEntry>,
    ) = queueManager().overwrite(batchAdd, entries)

    /** Removes a whole batch from the queue. */
    suspend fun removeQueueBatch(batch: String) = queueManager().removeBatch(batch)

    /**
     * Records how one queued transfer left the queue.
     *
     * [state] is a millisecond timestamp when it completed, or a state word such as `paused`,
     * `canceled` or `failed`.
     */
    suspend fun markQueueItemFinished(queueId: Long, state: String) =
        queueManager().markFinished(queueId, state)

    /** Marks the transfer in flight, or clears it when [item] is `null`. */
    fun setQueueRunning(item: CameraQueueItem?) = queueManager().setRunning(item)

    // --- The user's controls over the queue -------------------------------------

    /** Cancels the given queued transfers: their finish stamp becomes `canceled`. */
    suspend fun cancelQueueItems(ids: List<Long>) = queueManager().cancel(ids)

    /** Holds the given queued transfers back: their finish stamp becomes `paused`. */
    suspend fun pauseQueueItems(ids: List<Long>) = queueManager().pause(ids)

    /** Puts the given queued transfers back into the queue. */
    suspend fun resumeQueueItems(ids: List<Long>) = queueManager().resume(ids)

    /** Removes the given queued transfers from the queue. */
    suspend fun removeQueueItems(ids: List<Long>) = queueManager().removeItems(ids)

    /**
     * Runs the given queued transfers again.
     *
     * The rows are put back into the queue, and the transfer service is started when a
     * camera is connected. This is also how a batch built on one camera is carried over to
     * another: the file is found again **by name** in the folder the row remembers, because
     * a PTP handle is device-local.
     */
    suspend fun retryQueueItems(ids: List<Long>) {
        queueManager().resume(ids)
        val context = appContext ?: return
        if (isConnected()) {
            CameraTransferService.start(context)
        }
    }

    /**
     * Runs a file operation and reports a dead link as a failed connection.
     *
     * The screen calls file operations directly, so without this a vanished
     * camera would surface as a generic error on one command while the UI kept
     * claiming to be connected. A [CameraLinkException] means the session is
     * gone: it is torn down here and the state becomes
     * [CameraConnectionState.Failed], which the screen renders as "disconnected".
     */
    suspend fun <T> runFileOperation(block: suspend (CameraFileRepository) -> T): T {
        val connection = active ?: throw IllegalStateException("No camera session is connected")
        return try {
            block(connection.repository)
        } catch (error: CameraLinkException) {
            failLink(connection, error)
            throw error
        }
    }

    private suspend fun failLink(connection: ActiveConnection, error: Throwable) {
        if (active !== connection) return
        active = null
        connection.eventJob.cancel()
        keepaliveJob?.cancel()
        keepaliveJob = null
        withContext(Dispatchers.IO) { runCatching { connection.closeAll() } }
        _state.value = CameraConnectionState.Failed(
            connection.device,
            error.message ?: error.toString(),
        )
    }

    /**
     * Entry point invoked from the transport's [PtpTransport.onLinkBroken] hook.
     * Unlike [runFileOperation] which catches failures inside an explicit call,
     * the hook fires for failures that happen outside one — for example when the
     * event reader hits a closed socket and nobody was actively transacting.
     *
     * This is **not** on the main suspend path of [connect], so it can run
     * before [active] is assigned; in that case we still tear down the session
     * that [connect] was building and mark the device as failed.
     */
    private fun handleLinkBroken(transportLabel: String) {
        val connection = active
        if (connection != null) {
            val device = connection.device
            scope.launch {
                failLink(
                    connection,
                    CameraLinkException("Link torn down: $transportLabel"),
                )
                // USB detach is handled by the broadcast receiver and should not
                // be auto-retried; IP flakiness (Wi-Fi jitter, camera sleep) is.
                if (device.link == io.github.fotlab.fotlab.feature.camera.model.CameraLink.IP) {
                    startReconnect(device)
                } else {
                    // Nothing can recover a detached camera, so the queue's wait ends now.
                    _retryState.value = CameraRetryState.Exhausted(device)
                    appContext?.let { ctx -> CameraConnectionDaemon.stop(ctx) }
                }
            }
        } else if (_state.value is CameraConnectionState.Connecting) {
            scope.launch {
                val st = _state.value as? CameraConnectionState.Connecting ?: return@launch
                _state.value = CameraConnectionState.Failed(st.device, "Link torn down during connect: $transportLabel")
            }
        }
    }

    private fun transportForPtp(
        engine: CameraDiscovery,
        device: CameraDevice,
        profile: CameraProfile,
    ): PtpTransport = when (device) {
        is CameraDevice.Usb -> UsbPtpTransport(device.device, engine.usbDiscovery)
        is CameraDevice.Ip -> {
            val port = if (device.port == 15740) profile.initPort else device.port
            IpPtpTransport(device.host, port, profile)
        }
    }

    private suspend fun ensureUsbPermission(
        context: Context,
        device: CameraDevice.Usb,
        engine: CameraDiscovery,
    ) {
        if (engine.usbDiscovery.hasPermission(device.device)) return
        val granted = suspendCancellableCoroutine<Boolean> { continuation ->
            var receiver: android.content.BroadcastReceiver? = null
            receiver = engine.usbDiscovery.permissionReceiver { grantedDevice, result ->
                if (grantedDevice == null || grantedDevice.deviceId == device.device.deviceId) {
                    receiver?.let { runCatching { context.unregisterReceiver(it) } }
                    if (continuation.isActive) continuation.resume(result)
                }
            }
            val activeReceiver = receiver ?: return@suspendCancellableCoroutine
            context.registerReceiver(
                activeReceiver,
                IntentFilter(io.github.fotlab.fotlab.feature.camera.discovery.UsbCameraDiscovery.ACTION_USB_PERMISSION),
            )
            continuation.invokeOnCancellation { runCatching { context.unregisterReceiver(activeReceiver) } }
            engine.usbDiscovery.requestPermission(device.device)
        }
        if (!granted) throw SecurityException("USB permission denied for ${device.displayName}")
    }

    /**
     * Retry the most recently failed or disconnected device.
     *
     * Returns `true` if the device was found and a reconnect was kicked off,
     * `false` if there is nothing to retry or the device vanished before we
     * could start. The caller can observe the state flow to follow the attempt.
     */
    fun retry(): Boolean {
        val last = lastSeenDevice ?: return false
        if (reconnectJob?.isActive == true) return false
        val isConnecting = _state.value is CameraConnectionState.Connecting
        if (isConnecting) return false
        startReconnect(last)
        return true
    }

    private fun startReconnect(device: CameraDevice) {
        reconnectJob?.cancel()
        reconnectJob = null
        _retryState.value = CameraRetryState.Retrying(0, MAX_RECONNECT_ATTEMPTS)
        reconnectJob = scope.launch {
            var attempt = 0
            var currentDelay = RECONNECT_BASE_DELAY_MS
            while (attempt < MAX_RECONNECT_ATTEMPTS && this.isActive) {
                attempt++
                _retryState.value = CameraRetryState.Retrying(attempt, MAX_RECONNECT_ATTEMPTS)
                delay(currentDelay)
                // User may have explicitly disconnected or switched device while
                // we were backing off; bail out cleanly if so.
                if (active != null) return@launch
                val state = _state.value
                if (state is CameraConnectionState.Idle) return@launch
                if (!this.isActive) return@launch
                runCatching { connect(device) }
                    .onSuccess { return@launch }
                    .onFailure { currentDelay *= 2 }
            }
            reconnectJob = null
            // The recovery is over: the rows that never ran are stamped `failed`, and the
            // user decides whether to put them back.
            _retryState.value = CameraRetryState.Exhausted(device)
            // Nothing left to protect — drop the foreground-service pin.
            appContext?.let { ctx -> CameraConnectionDaemon.stop(ctx) }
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
     * So the rule is: wake every [CameraSettings.keepaliveIntervalSeconds] (still
     * the default 20 s, not more frequent), consult [PtpSession.idleMs], and send
     * a GetDeviceInfo **only if** the session has been truly quiet the whole time.
     * If any transaction or camera event landed within the interval the link is
     * demonstrably healthy and we sleep another interval.
     */
    private fun startKeepalive(device: CameraDevice) {
        keepaliveJob?.cancel()
        val connection = active ?: return
        if (!connection.routine.path.isPtp) return
        if (device.link != io.github.fotlab.fotlab.feature.camera.model.CameraLink.IP) return
        val session = connection.ptpSession ?: return
        keepaliveJob = scope.launch {
            while (this.isActive && active != null) {
                val intervalMs = _settings.value.keepaliveIntervalSeconds * 1000L
                delay(intervalMs)
                val current = active ?: return@launch
                val ptp = current.ptpSession ?: return@launch
                if (ptp.idleMs() < intervalMs) {
                    // The peer already talked to us recently — a transfer response, a
                    // list, a capture event — so no probe is needed. Keep the loop's
                    // nominal cadence; next wake re-evaluates.
                    continue
                }
                try {
                    ptp.deviceInfo()
                } catch (error: Throwable) {
                    runCatching { failLink(current, CameraLinkException("Keepalive probe failed: ${error.message}", error)) }
                    return@launch
                }
            }
        }
    }

    /** Last device we ever saw (from failed or disconnected attempts) — used by [retry]. */
    @Volatile
    private var lastSeenDevice: CameraDevice? = null

    private const val MAX_RECONNECT_ATTEMPTS: Int = 5
    private const val RECONNECT_BASE_DELAY_MS: Long = 1_000L
}
