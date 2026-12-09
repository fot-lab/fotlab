package io.github.fotlab.fotlab.feature.camera

import android.content.Context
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
import io.github.fotlab.fotlab.feature.camera.profile.CameraProfileResolver
import io.github.fotlab.fotlab.feature.camera.protocol.PtpDeviceIdentity
import io.github.fotlab.fotlab.feature.camera.routine.ActiveConnection
import io.github.fotlab.fotlab.feature.camera.routine.CameraConnectionState
import io.github.fotlab.fotlab.feature.camera.routine.CameraRetryState
import io.github.fotlab.fotlab.feature.camera.routine.connectHttpSony
import io.github.fotlab.fotlab.feature.camera.routine.connectIpWithFallback
import io.github.fotlab.fotlab.feature.camera.routine.connectPtp
import io.github.fotlab.fotlab.feature.camera.routine.ensureUsbPermission
import io.github.fotlab.fotlab.feature.camera.routine.handleLinkBroken
import io.github.fotlab.fotlab.feature.camera.routine.retry
import io.github.fotlab.fotlab.feature.camera.routine.startKeepalive
import io.github.fotlab.fotlab.feature.camera.routine.startReconnect
import io.github.fotlab.fotlab.feature.camera.routine.watchUsbHotPlug
import io.github.fotlab.fotlab.feature.library.LibraryCore
import io.github.fotlab.fotlab.feature.library.LibraryRoot
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/**
 * Process-wide facade for the camera feature.
 *
 * Owns discovery, the single active PTP session and the file repository. The
 * transport and profile are implementation details here: callers see devices,
 * connection state, device events and file operations.
 *
 * All actual routines (transport connect, lifecycle, USB permission,
 * keepalive/reconnect) live under feature.camera.routine — this file is
 * *only* orchestration + state ownership. Routine code never imports
 * CameraCore; it takes callbacks for state updates and returns data.
 *
 * Two properties matter for the rest of the feature:
 *
 * - **One session at a time.** [connect] closes whatever was connected before,
 *   so there is never a second half-open link competing for the camera.
 * - **A dead link ends the session.** A transport failure is not a failed
 *   command; it means the camera is gone. The facade converts it into a
 *   [CameraConnectionState.Failed] state and releases the resources, instead of
 *   leaving a session that answers nothing.
 */
object CameraCore {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile private var appContext: Context? = null
    @Volatile private var discovery: CameraDiscovery? = null
    @Volatile private var preference: CameraPreference? = null

    /**
     * The camera's listing state (phase / layout / selection) and its own browsing window.
     *
     * One instance, owned here, created before the first screen composes so the phase is already
     * [CameraPhase.Offline] and the layout already the restored value. The screen reads it and calls
     * into it; it never keeps a second copy of selection or layout, which is what kept the fun bar
     * and the list able to disagree.
     */
    val listing = CameraListingState()

    /** The live settings; the defaults apply until the user stores something. */
    private val _settings = MutableStateFlow(CameraSettings())
    val settings: StateFlow<CameraSettings> = _settings.asStateFlow()

    /** Set once the user changes a value, so a late store read cannot undo it. */
    @Volatile private var mdnsTimeoutTouched = false
    @Volatile private var keepaliveIntervalTouched = false
    @Volatile private var ptpStdOnlyTouched = false

    @Volatile private var active: ActiveConnection? = null
    @Volatile private var reconnectJob: Job? = null
    @Volatile private var keepaliveJob: Job? = null

    /**
     * The token of the connection [active] belongs to.
     *
     * Every "the link died" signal carries the token of the connection it
     * belongs to, so a stale signal — the old connection's event reader
     * reporting after the link was already recovered — can be told apart from
     * a signal about the connection that is live right now.
     */
    @Volatile private var activeToken: Any? = null

    /**
     * Ensures one physical failure is torn down once.
     *
     * A dying link raises several signals at once (the event reader hits the
     * closed socket, the keepalive probe times out). The first one performs the
     * teardown and schedules the recovery; a second one must not clear the
     * connection again, because the recovery would then find nothing to
     * recover and give up.
     */
    private val linkFailureHandled = AtomicBoolean(false)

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

    @Volatile private var usbWatcher: android.content.BroadcastReceiver? = null

    /**
     * The transfer queue (`FOTLAB-DATABS-000004`).
     *
     * The queue is the driver of a transfer: the screen appends rows to it and the transfer
     * service reads them back, so an interrupted transfer is still queued and runs again once
     * a camera is available.
     */
    @Volatile private var queue: CameraQueueManager? = null

    /** The pre-prepare fallback: nothing is running, and the queue is empty. */
    private val emptyQueueRunning = MutableStateFlow<CameraQueueItem?>(null)

    /** Last device we ever saw (from failed or disconnected attempts) — used by [retry]. */
    @Volatile private var lastSeenDevice: CameraDevice? = null

    // ── Lifecycle: prepare / discover / settings ─────────────────────────────

    /** Call once from the application class. */
    fun prepare(context: Context) {
        val applicationContext = context.applicationContext
        appContext = applicationContext
        val engine = CameraDiscovery(applicationContext)
        discovery = engine
        val prefs = CameraPreference(applicationContext)
        preference = prefs
        queue = CameraQueueManager(applicationContext)
        // Layout lives in its own store, like library and gallery: restored once at start, written
        // back whenever the user cycles it (`ListingState.onLayoutPersisted`).
        val layoutPrefs = CameraLayoutPreference(applicationContext, scope)
        listing.onLayoutPersisted = { layout -> scope.launch { layoutPrefs.setLayout(layout) } }
        runBlocking { listing.restoreLayout(layoutPrefs.layout.first()) }
        usbWatcher = watchUsbHotPlug(
            context = applicationContext,
            engine = engine,
            onAttached = {
                scope.launch { runCatching { discover() } }
            },
            onDetached = { device ->
                scope.launch {
                    val current = active ?: return@launch
                    val connected = current.device as? CameraDevice.Usb ?: return@launch
                    if (connected.device.deviceId == device.deviceId) {
                        _retryState.value = CameraRetryState.Exhausted(connected)
                        disconnect(userInitiated = false)
                    }
                }
            },
        )
        // The link's fate drives the queue: a recovery that is given up ends
        // the wait of the rows that never ran.
        scope.launch {
            _retryState.collect { state ->
                if (state is CameraRetryState.Exhausted) {
                    runCatching { queue?.failUnfinished() }
                }
            }
        }
        // Stored values load in the background; first discovery uses defaults.
        scope.launch {
            runCatching {
                prefs.mdnsTimeoutSeconds.collect { stored ->
                    if (stored != null && !mdnsTimeoutTouched) {
                        _settings.update { it.copy(mdnsTimeoutSeconds = CameraSettings.clampMdnsTimeout(stored)) }
                    }
                }
            }
        }
        scope.launch {
            runCatching {
                prefs.keepaliveIntervalSeconds.collect { stored ->
                    if (stored != null && !keepaliveIntervalTouched) {
                        _settings.update { it.copy(keepaliveIntervalSeconds = CameraSettings.clampKeepaliveInterval(stored)) }
                    }
                }
            }
        }
        scope.launch {
            runCatching {
                prefs.ptpStdOnly.collect { stored ->
                    if (stored != null && !ptpStdOnlyTouched) {
                        _settings.update { it.copy(ptpStdOnly = stored) }
                    }
                }
            }
        }
    }

    suspend fun discover(): List<CameraDevice> {
        val engine = discovery ?: throw IllegalStateException("CameraCore.prepare() was not called")
        val found = engine.discover(mdnsTimeoutMs())
        _devices.value = found
        return found
    }

    /** The mDNS window in milliseconds, from the user's setting. */
    private fun mdnsTimeoutMs(): Long = _settings.value.mdnsTimeoutSeconds * 1000L

    fun setMdnsTimeoutSeconds(seconds: Int) {
        val clamped = CameraSettings.clampMdnsTimeout(seconds)
        mdnsTimeoutTouched = true
        _settings.value = _settings.value.copy(mdnsTimeoutSeconds = clamped)
        val prefs = preference ?: return
        scope.launch { runCatching { prefs.setMdnsTimeoutSeconds(clamped) } }
    }

    fun setKeepaliveIntervalSeconds(seconds: Int) {
        val clamped = CameraSettings.clampKeepaliveInterval(seconds)
        keepaliveIntervalTouched = true
        _settings.value = _settings.value.copy(keepaliveIntervalSeconds = clamped)
        val connection = active
        if (connection != null &&
            connection.device.link == io.github.fotlab.fotlab.feature.camera.model.CameraLink.IP
        ) {
            startKeepaliveOn(connection.device)
        }
        val prefs = preference ?: return
        scope.launch { runCatching { prefs.setKeepaliveIntervalSeconds(clamped) } }
    }

    fun setPtpStdOnly(value: Boolean) {
        ptpStdOnlyTouched = true
        _settings.value = _settings.value.copy(ptpStdOnly = value)
        val prefs = preference ?: return
        scope.launch { runCatching { prefs.setPtpStdOnly(value) } }
    }

    // ── Connection orchestration ─────────────────────────────────────────────

    suspend fun connect(device: CameraDevice, preferAlternateGuid: Boolean = false) {
        val context = appContext ?: throw IllegalStateException("CameraCore.prepare() was not called")
        val engine = discovery ?: throw IllegalStateException("CameraCore.prepare() was not called")
        disconnect(userInitiated = false)
        lastSeenDevice = device
        _state.value = CameraConnectionState.Connecting(device)
        // Identifies this connection attempt. Every failure signal raised by
        // the transports and the keepalive carries it, so a signal about a
        // connection that is no longer the live one can be ignored.
        val attemptToken = Any()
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

            // The onLinkBroken callback is wired into every transport we open;
            // it routes through reportLinkFailure, which is careful about
            // races (it may fire before `active` is assigned mid-connect, and
            // it may fire for a connection that has already been replaced).
            val onLinkBroken: (String) -> Unit = { label ->
                reportLinkFailure(attemptToken, CameraLinkException("Link torn down: $label"))
            }
            val onEvent: (CameraEvent) -> Unit = { event -> scope.launch { _events.emit(event) } }

            val (connection, identity) = when (device) {
                // USB has exactly one transport path — no fallback.
                is CameraDevice.Usb -> connectPtp(
                    device, engine, profile, context, scope,
                    ptpStdOnly = _settings.value.ptpStdOnly,
                    onLinkBroken = onLinkBroken,
                    onEvent = onEvent,
                    lastEvent = _lastEvent,
                ).let { it.first to it.second }

                is CameraDevice.Ip -> connectIpWithFallback(
                    device, engine, profile, context, scope,
                    ptpStdOnly = _settings.value.ptpStdOnly,
                    onLinkBroken = onLinkBroken,
                    onEvent = onEvent,
                    lastEvent = _lastEvent,
                    errors = mutableListOf(),
                )
            }
            activeToken = attemptToken
            active = connection
            linkFailureHandled.set(false)
            // A reconnect attempt calls connect(), and connect() calls
            // disconnect(). Cancelling the reconnect job from inside that job
            // would abort the recovery that has just succeeded, so only a
            // *different* job is cancelled here.
            val running = currentCoroutineContext()[Job]
            val pending = reconnectJob
            if (pending != null && pending !== running) pending.cancel()
            reconnectJob = null
            startKeepaliveOn(device)
            appContext?.let { CameraConnectionDaemon.start(it, device.displayName) }
            _retryState.value = CameraRetryState.Idle
            _state.value = CameraConnectionState.Connected(device, profile, identity)
            scope.launch {
                val manager = queue ?: return@launch
                val serviceContext = appContext ?: return@launch
                if (manager.pending().isNotEmpty()) {
                    CameraTransferService.start(serviceContext)
                }
            }
        } catch (error: Throwable) {
            // Prepend discovery context (SSDP/mDNS responses) to IP-device errors
            // so the user can see what the camera announced before the transport
            // layer failed. USB devices have no discovery dump — leave as-is.
            val baseMessage = error.message ?: error.toString()
            val fullMessage = when (device) {
                is CameraDevice.Ip -> {
                    val dump = device.discoveryDump.joinToString("\n\n")
                    if (dump.isBlank()) baseMessage else "$dump\n\n--- $baseMessage"
                }
                else -> baseMessage
            }
            _state.value = CameraConnectionState.Failed(device, fullMessage)
            throw error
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
        // A reconnect attempt calls connect(), which calls disconnect(). Cancelling
        // the reconnect job from inside that job would abort the very recovery
        // that is trying to bring the link back, so only a *different* job is
        // cancelled here.
        val running = currentCoroutineContext()[Job]
        val pendingReconnect = reconnectJob
        if (pendingReconnect != null && pendingReconnect !== running) {
            pendingReconnect.cancel()
        }
        reconnectJob = null
        keepaliveJob?.cancel()
        keepaliveJob = null
        val current = active ?: run {
            _state.value = CameraConnectionState.Idle
            return
        }
        active = null
        activeToken = null
        linkFailureHandled.set(false)
        current.eventJob.cancel()
        withContext(Dispatchers.IO) { runCatching { current.closeAll() } }
        appContext?.let { CameraConnectionDaemon.stop(it) }
        _state.value = CameraConnectionState.Idle
        if (userInitiated) {
            _retryState.value = CameraRetryState.Idle
        }
    }

    fun isConnected(): Boolean = active != null

    fun repository(): CameraFileRepository = active?.repository
        ?: throw IllegalStateException("No camera session is connected")

    // ── Lifecycle routines delegated from routine package ───────────────────

    /** Run the idle-only keepalive probe loop on a live IP link. */
    private fun startKeepaliveOn(device: CameraDevice) {
        keepaliveJob?.cancel()
        val connection = active ?: return
        if (!connection.routine.path.isPtp) return
        if (device.link != io.github.fotlab.fotlab.feature.camera.model.CameraLink.IP) return
        val session = connection.ptpSession ?: return
        // The keepalive belongs to the connection that is live right now; the
        // token makes sure its verdict is only applied to that connection.
        val token = activeToken
        keepaliveJob = startKeepalive(
            scope = scope,
            device = device,
            session = session,
            getIntervalMs = { _settings.value.keepaliveIntervalSeconds * 1000L },
            onFail = { error -> reportLinkFailure(token, error) },
        )
    }

    /**
     * The one place that turns "the link died" into a teardown plus a recovery.
     *
     * Both the transport's link-broken hook and the keepalive probe report
     * here, so a single physical failure cannot produce two teardowns: the
     * second one would clear the connection the recovery had just rebuilt and
     * the recovery would find nothing to recover.
     *
     * [token] identifies the connection the signal belongs to. A signal about a
     * connection that is no longer the active one is stale — the link may have
     * been recovered already — and is dropped.
     */
    private fun reportLinkFailure(token: Any?, error: Throwable) {
        if (token == null || token !== activeToken) return
        if (active == null) return
        if (!linkFailureHandled.compareAndSet(false, true)) return
        handleLinkBroken(
            scope = scope,
            error = error,
            callbacks = object : io.github.fotlab.fotlab.feature.camera.routine.HandleLinkBrokenCallbacks {
                override fun currentActive() = active
                override fun onState(state: CameraConnectionState) { _state.value = state }
                override fun onActiveCleared() {
                    active = null
                    activeToken = null
                }
                override fun onJobsCanceled() {
                    keepaliveJob?.cancel()
                    keepaliveJob = null
                }
                override fun onStartReconnect(device: CameraDevice) { startReconnectOn(device) }
                override fun onRetryExhausted(device: CameraDevice) {
                    _retryState.value = CameraRetryState.Exhausted(device)
                }
                override fun onDaemonStop() { appContext?.let { CameraConnectionDaemon.stop(it) } }
            },
        )
    }

    /** Kick off the backoff reconnect loop for [device]. */
    private fun startReconnectOn(device: CameraDevice) {
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectJob = startReconnect(
            scope = scope,
            device = device,
            connectBlock = { connect(device) },
            retryState = { _retryState.value = it },
            isStillConnected = { active != null },
            isStillIdle = { _state.value is CameraConnectionState.Idle },
            onDaemonStop = { appContext?.let { CameraConnectionDaemon.stop(it) } },
        )
    }

    /** Retry the most recently failed or disconnected device. */
    fun retry(): Boolean = retry(
        lastSeenDevice = lastSeenDevice,
        reconnectActive = reconnectJob?.isActive == true,
        isConnecting = _state.value is CameraConnectionState.Connecting,
        startReconnect = { startReconnectOn(it) },
    )

    // ── File operations facade ──────────────────────────────────────────────

    suspend fun storages() = runFileOperation { repository -> repository.storages() }

    suspend fun objects(
        storageId: Long,
        parent: Long = PTP_PARENT_ROOT,
        filter: PtpMediaFilter = PtpMediaFilter.ALL,
    ) = runFileOperation { repository -> repository.objects(storageId, parent, filter) }

    /**
     * The object list while it is still being assembled.
     *
     * Each emission is a complete snapshot; the first one is the handle list as
     * placeholder rows, later ones fill the resolved rows in. A dead link is routed the
     * same way as [runFileOperation] — the session is torn down once and the collector
     * still sees the exception instead of a silently truncated list.
     */
    fun objectsStream(
        storageId: Long,
        parent: Long = PTP_PARENT_ROOT,
        filter: PtpMediaFilter = PtpMediaFilter.ALL,
    ): Flow<List<PtpObject>> = flow {
        val connection = active ?: throw IllegalStateException("No camera session is connected")
        val token = activeToken
        try {
            emitAll(connection.repository.objectsStream(storageId, parent, filter))
        } catch (error: CameraLinkException) {
            reportLinkFailure(token, error)
            throw error
        }
    }

    suspend fun thumbnail(handle: Long) = runFileOperation { repository -> repository.thumbnail(handle) }

    /**
     * Advance the layout (list → 1 → 2 → 3 → 4 columns) and persist it.
     *
     * The write goes through [CameraListingState.onLayoutPersisted], which `prepare` installed, so
     * the same call works for any surface using the shared state — the camera does not keep its own
     * copy of the preference.
     */
    fun cycleLayoutMode() {
        listing.cycleLayout()
    }

    /**
     * The file name of an object on the device, or `null` when the device does not know the
     * handle. A dead link is not swallowed here: it is the caller's signal that the session is gone.
     */
    suspend fun objectName(handle: Long): String? =
        runFileOperation { repository -> repository.objectName(handle) }

    /**
     * The handle of the object with this name in this folder, or `null` when there is none.
     * Used by queued transfer carry-over between cameras (PTP handles are device-local).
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
     */
    suspend fun addToLibraryRoot(
        uris: List<Uri>,
        targetParentId: Long = LibraryRoot.ID,
    ) {
        if (uris.isEmpty()) return
        runCatching { LibraryCore.importUris(targetParentId, uris) }
    }

    /** The device decides whether it supports createFolder — a refusal surfaces as an error. */
    suspend fun createFolder(storageId: Long, parent: Long, name: String): Long =
        runFileOperation { repository -> repository.createFolder(storageId, parent, name) }

    suspend fun delete(handles: Collection<Long>) =
        runFileOperation { repository -> repository.delete(handles.toList()) }

    suspend fun upload(source: Uri, storageId: Long, parent: Long) =
        runFileOperation { repository -> repository.upload(source, storageId, parent) }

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
        val token = activeToken
        return try {
            block(connection.repository)
        } catch (error: CameraLinkException) {
            // The link is gone. Route it through the same entry point the
            // transport hook and the keepalive use, so the session is torn
            // down once and the recovery is scheduled for an IP link.
            reportLinkFailure(token, error)
            throw error
        }
    }

    // ── Transfer queue facade ────────────────────────────────────────────────

    /** The queue manager; the facade's way into the transfer queue. */
    fun queueManager(): CameraQueueManager =
        queue ?: error("CameraCore.prepare(context) must be called before use")

    /** The queued batches, newest first. Empty before the facade is prepared. */
    fun queueBatches(): Flow<List<CameraQueueBatch>> =
        queue?.observeBatches() ?: emptyFlow()

    /** The transfer currently in flight, or `null` when nothing is running. */
    fun queueRunning(): StateFlow<CameraQueueItem?> = queue?.running ?: emptyQueueRunning

    suspend fun findQueueDuplicates(entries: List<CameraQueueManager.QueueEntry>) =
        queueManager().findDuplicates(entries)

    suspend fun enqueueTransfers(
        batchAdd: String,
        entries: List<CameraQueueManager.QueueEntry>,
    ) = queueManager().enqueue(batchAdd, entries)

    suspend fun overwriteTransfers(
        batchAdd: String,
        entries: List<CameraQueueManager.QueueEntry>,
    ) = queueManager().overwrite(batchAdd, entries)

    suspend fun removeQueueBatch(batch: String) = queueManager().removeBatch(batch)

    suspend fun markQueueItemFinished(queueId: Long, state: String) =
        queueManager().markFinished(queueId, state)

    fun setQueueRunning(item: CameraQueueItem?) = queueManager().setRunning(item)

    suspend fun cancelQueueItems(ids: List<Long>) = queueManager().cancel(ids)

    suspend fun pauseQueueItems(ids: List<Long>) = queueManager().pause(ids)

    suspend fun resumeQueueItems(ids: List<Long>) = queueManager().resume(ids)

    suspend fun removeQueueItems(ids: List<Long>) = queueManager().removeItems(ids)

    /**
     * Runs queued transfers again — rows go back into the queue and the
     * transfer service starts if a camera is connected. Also how a batch
     * built on one camera carries over to another (file looked up by name,
     * handles are device-local).
     */
    suspend fun retryQueueItems(ids: List<Long>) {
        queueManager().resume(ids)
        val context = appContext ?: return
        if (isConnected()) {
            CameraTransferService.start(context)
        }
    }
}
