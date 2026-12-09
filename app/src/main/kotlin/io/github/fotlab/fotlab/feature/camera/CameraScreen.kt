package io.github.fotlab.fotlab.feature.camera

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.DocumentsContract
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.UsbOff
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.fotlab.fotlab.R
import io.github.fotlab.fotlab.feature.camera.discovery.CameraDevice
import io.github.fotlab.fotlab.feature.camera.discovery.TransportKind
import io.github.fotlab.fotlab.feature.camera.model.CameraEventCode
import io.github.fotlab.fotlab.feature.camera.model.CameraLink
import io.github.fotlab.fotlab.feature.camera.model.CameraQueueStates
import io.github.fotlab.fotlab.feature.camera.model.CameraQueueUri
import io.github.fotlab.fotlab.feature.camera.model.CameraTransferDirection
import io.github.fotlab.fotlab.feature.camera.model.PTP_PARENT_ROOT
import io.github.fotlab.fotlab.feature.camera.model.PtpMediaFilter
import io.github.fotlab.fotlab.feature.camera.model.PtpObject
import io.github.fotlab.fotlab.feature.camera.model.PtpStorage
import io.github.fotlab.fotlab.feature.camera.model.TransferProgress
import io.github.fotlab.fotlab.feature.camera.model.TransferState
import io.github.fotlab.fotlab.feature.camera.routine.CameraConnectionState
import io.github.fotlab.fotlab.feature.camera.routine.CameraRetryState
import io.github.fotlab.fotlab.filebrowser.Cursor
import io.github.fotlab.fotlab.filebrowser.ListingBackChain
import io.github.fotlab.fotlab.filebrowser.ListingBackStep
import io.github.fotlab.fotlab.filebrowser.ListingPane
import io.github.fotlab.fotlab.filebrowser.ScrollTarget
import io.github.fotlab.fotlab.filebrowser.Select
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One level of the folder path the user descended into. */
private data class CameraFolder(
    val handle: Long,
    val name: String,
)

/**
 * One transfer the user asked for, before it is appended to the queue table.
 *
 * The two URIs are the identity the queue checks for duplicates, together with the
 * direction (`FOTLAB-DATABS-000004`).
 */
private data class QueueDraft(
    val direction: CameraTransferDirection,
    val uriCamera: String,
    val uriPhone: String,
)

/**
 * The transfers that are already queued, and the answer the user still owes.
 *
 * [count] is how many of the [drafts] are duplicates; the drafts themselves are the whole
 * selection, because a confirmation queues the ones that are new as well.
 */
private data class DuplicatePrompt(
    val drafts: List<QueueDraft>,
    val count: Int,
)

/**
 * Camera screen (UI) — the third top-level destination, owned by `feature/camera` alongside
 * [CameraCore]. It fills the region below the shell's nav bar and follows the module chrome
 * contract: a `ModalNavigationDrawer` wrapping a module-level `Scaffold`, whose `bottomBar` hosts
 * the fun bar (`FOTLAB-UIXDES-000002` R1–R6). The shell zeroed its own content insets; this
 * Scaffold consumes the navigation-bar inset its fun bar does not, exactly once.
 *
 * The content region has two states. While idle it lists discovered devices (USB and network)
 * and accepts a manually entered address; the primary action there is Connect. Once connected it
 * browses the camera's storages as folders, lets the user select objects, and offers the
 * transfers in the fun bar. Downloads run through [CameraTransferService] so they survive leaving
 * the screen; the user picks the destination folder in the system picker, and the last file a
 * download wrote is remembered so the next picker opens in that folder.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CameraScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // What the disconnect control does. Wiring it here — instead of inside the button —
    // keeps the UI unaware of CameraCore, so the action can be replaced (another transport,
    // a stub in a test) without touching the button itself.
    val disconnectWire = remember(scope) {
        DisconnectWire { scope.launch { CameraCore.disconnect() } }
    }
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)

    val devices by CameraCore.devices.collectAsState()
    val connectionState = CameraCore.state.collectAsState()
    val connection = connectionState.value

    var hostInput by remember { mutableStateOf("") }
    var manualDevices by remember { mutableStateOf<List<CameraDevice.Ip>>(emptyList()) }
    var storages by remember { mutableStateOf<List<PtpStorage>>(emptyList()) }
    var selectedStorage by remember { mutableStateOf<Long?>(null) }
    var path by remember { mutableStateOf<List<CameraFolder>>(emptyList()) }
    var filter by remember { mutableStateOf(PtpMediaFilter.ALL) }
    var objects by remember { mutableStateOf<List<PtpObject>>(emptyList()) }
    // The listing runs as a stream: the grid paints placeholder rows as soon as the
    // handles arrive and fills them in as each object info comes back.
    var listing by remember { mutableStateOf(false) }
    var listingJob by remember { mutableStateOf<Job?>(null) }
    // Identifies the newest stream; a superseded stream must not clear its successor's flag.
    var listingToken by remember { mutableStateOf<Any?>(null) }
    // Selection, layout and phase are **not** held here: they live in the camera's own listing state,
// one flat machine (Offline / Browse / Select / Queue) with exactly one copy of each. The screen
// reads them and calls into the state, so the bar and the list cannot disagree — the two copies
// this replaces are what let them drift.
    val listingState = CameraCore.listing
    val phase by listingState.phase.collectAsState()
    val selection by listingState.selected.collectAsState()
    val layout by listingState.layout.collectAsState()

    var busy by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var showErrorDialog by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<TransferProgress?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    var newFolderName by remember { mutableStateOf<String?>(null) }
    // While non-null, the thumbnail viewer is open on this object's handle. A handle rather than an
    // index: paging stays correct whatever order the listing is in.
    var viewerStartId by remember { mutableStateOf<Long?>(null) }
    // Which view the drawer's tabs selected: the camera's storages or the transfer queue.
    var viewMode by remember { mutableStateOf(CameraViewMode.STORAGE) }
    // The transfers whose identity is already in the queue, awaiting the user's decision.
    var pendingDuplicates by remember { mutableStateOf<DuplicatePrompt?>(null) }
    // The queue's multi-selection: the rows a long press picked.
    var queueSelection by remember { mutableStateOf<Set<Long>>(emptySet()) }

    // Wi-Fi connectivity for the idle-state connectivity row.
    var wifiStatus by remember { mutableStateOf(readWifiStatus(context)) }

    // The SSID is location-sensitive on Android 10+. Only the tap on the Wi-Fi status row
    // asks for it — the screen never prompts on its own, so entering the camera screen or
    // plugging in a camera cannot raise a permission dialog unprompted.
    val wifiNamePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        wifiStatus = readWifiStatus(context)
    }

    // Coming back from the system settings the user may have just granted the permission or
    // switched location services on, both of which the broadcasts below do not announce.
    LifecycleResumeEffect(Unit) {
        wifiStatus = readWifiStatus(context)
        onPauseOrDispose { }
    }

    // The queue, read from the table — the same rows the transfer service works through.
    val queueBatches by CameraCore.queueBatches().collectAsState(initial = emptyList())
    val runningItem by CameraCore.queueRunning().collectAsState()
    // The link's own state, so the queue can say what is happening to the transfers in it.
    val retryState by CameraCore.retryState.collectAsState()

    /**
     * Re-reads the folder as a stream instead of waiting for the whole listing.
     *
     * A folder listing is one GetObjectHandles round trip followed by one GetObjectInfo per
     * handle. On PTP/IP that is hundreds of round trips for a full DCIM folder, and awaiting
     * all of them left the grid blank (or showing the previous folder) for seconds. The
     * stream's first emission is the handle list as placeholder rows — the grid takes its
     * final shape at once — and each later emission replaces the resolved rows in place, in
     * device order, so nothing shifts.
     *
     * A newer call cancels the older stream. The token guards the flag: a cancelled stream's
     * `finally` must not report the successor as finished.
     */
    suspend fun reloadObjects() {
        val storage = selectedStorage ?: return
        val parent = path.lastOrNull()?.handle ?: PTP_PARENT_ROOT
        val activeFilter = filter
        listingJob?.cancel()
        listingState.dropSelection()
        objects = emptyList()
        listing = true
        val token = Any()
        listingToken = token
        listingJob = scope.launch {
            try {
                CameraCore.objectsStream(storage, parent, activeFilter).collect { partial ->
                    if (listingToken === token) objects = partial
                }
            } catch (_: CancellationException) {
                // Superseded by a newer listing, or the screen left the composition.
            } catch (error: Throwable) {
                if (listingToken === token) errorMessage = error.message ?: error.toString()
            } finally {
                if (listingToken === token) listing = false
            }
        }
    }

    suspend fun reloadFiles() {
        val loaded = CameraCore.storages()
        storages = loaded
        val storage = selectedStorage?.takeIf { id -> loaded.any { it.id == id } }
            ?: loaded.firstOrNull()?.id
        selectedStorage = storage
        listingState.dropSelection()
        // A different storage is a different sequence; a stale cursor must not fire against it.
        listingState.window.reset()
        if (storage != null) {
            reloadObjects()
        } else {
            listingJob?.cancel()
            listingToken = null
            listing = false
            objects = emptyList()
        }
    }

    /** Re-reads the folder on screen. The fun bar's refresh button calls this. */
    suspend fun refreshCurrentFolder() {
        busy = true
        errorMessage = null
        runCatching { reloadObjects() }.onFailure { error ->
            errorMessage = error.message ?: error.toString()
        }
        busy = false
    }

    /**
     * Descends into [folder].
     *
     * One act, shared by the row's tap: push the path, leave the selection state (a selection
     * belongs to the folder it was made in), drop the browsing window (a new sequence), re-read.
     */
    fun enterFolder(folder: PtpObject) {
        path = path + CameraFolder(folder.handle, folder.name)
        listingState.toBrowse()
        listingState.window.reset()
        scope.launch {
            busy = true
            runCatching { reloadObjects() }.onFailure { error ->
                errorMessage = error.message ?: error.toString()
            }
            busy = false
        }
    }

    /** Pops one level, with the same state rules as [enterFolder]. */
    fun leaveFolder() {
        if (path.isEmpty()) return
        path = path.dropLast(1)
        listingState.toBrowse()
        listingState.window.reset()
        scope.launch {
            busy = true
            runCatching { reloadObjects() }.onFailure { error ->
                errorMessage = error.message ?: error.toString()
            }
            busy = false
        }
    }

    /**
     * Appends transfers to the queue table, after checking what is already there.
     *
     * A transfer's identity is its direction plus both URIs. When one of the candidates
     * already carries that identity, the user is asked whether to overwrite it — until that
     * answer comes, nothing is queued at all.
     */
    suspend fun enqueueTransfers(drafts: List<QueueDraft>) {
        val entries = drafts.map { draft ->
            CameraQueueManager.QueueEntry(
                direction = draft.direction,
                uriCamera = draft.uriCamera,
                uriPhone = draft.uriPhone,
            )
        }
        val duplicates = CameraCore.findQueueDuplicates(entries)
        if (duplicates.isEmpty()) {
            CameraCore.enqueueTransfers(CameraQueueStates.now(), entries)
            CameraTransferService.start(context)
        } else {
            pendingDuplicates = DuplicatePrompt(drafts, duplicates.size)
        }
    }

    /**
     * The upload picker.
     *
     * An upload is queued exactly like a download: the row carries the source document and
     * the place on the device the file is to land in, and the transfer service runs it. The
     * grant on the source has to outlive the picker, because the transfer happens later.
     */
    val uploadLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val storage = selectedStorage ?: return@rememberLauncherForActivityResult
        val parent = path.lastOrNull()?.handle ?: PTP_PARENT_ROOT
        val drafts = uris.map { uri ->
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            val name = CameraSourceName.displayName(context, uri)
            QueueDraft(
                direction = CameraTransferDirection.PHONE_TO_CAMERA,
                uriCamera = CameraQueueUri.cameraTarget(storage, parent, name),
                uriPhone = uri.toString(),
            )
        }
        scope.launch { enqueueTransfers(drafts) }
    }

    /**
     * The folder picker for a download.
     *
     * The last file a download wrote is remembered and handed to the picker as
     * `EXTRA_INITIAL_URI`, so the picker opens in that file's folder rather than in whatever
     * folder the app last used — the system keeps only one global last directory, so each
     * module keeps its own.
     */
    val preference = remember { CameraPreference(context) }
    val lastDownloadUri by preference.downloadLastUri.collectAsState(initial = null)
    val folderLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val treeUri = result.takeIf { it.resultCode == android.app.Activity.RESULT_OK }
            ?.data?.data
        if (treeUri != null) {
            val handles = selection.toLongArray()
            if (handles.isEmpty()) return@rememberLauncherForActivityResult
            // The service writes into this folder; the grant has to outlive the picker.
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
            // One queue row per selected file; the batch key groups them into one card.
            // The row remembers the storage and the folder as well as the handle, so the
            // file can be found again on another camera by name.
            val storage = selectedStorage ?: 0L
            val parent = path.lastOrNull()?.handle ?: PTP_PARENT_ROOT
            val drafts = handles.map { handle ->
                val name = objects.firstOrNull { it.handle == handle }?.name ?: handle.toString()
                QueueDraft(
                    direction = CameraTransferDirection.CAMERA_TO_PHONE,
                    uriCamera = CameraQueueUri.cameraObject(
                        storageId = storage,
                        parent = parent,
                        handle = handle,
                        fileName = name,
                    ),
                    uriPhone = CameraQueueUri.phoneTarget(treeUri.toString(), name),
                )
            }
            scope.launch { enqueueTransfers(drafts) }
            listingState.dropSelection()
        }
    }

    /** Every row the queue shows — what "select all" acts on. */
    fun allQueueItemIds(): List<Long> = queueBatches.flatMap { batch -> batch.items.map { it.id } }

    /** Cancels the picked rows: they carry `canceled` from now on. */
    fun cancelSelectedQueueItems() {
        val ids = queueSelection.toList()
        if (ids.isEmpty()) return
        scope.launch {
            CameraCore.cancelQueueItems(ids)
            queueSelection = emptySet()
        }
    }

    /** Puts the picked rows back into the queue and lets the service run them again. */
    fun resumeSelectedQueueItems() {
        val ids = queueSelection.toList()
        if (ids.isEmpty()) return
        scope.launch {
            CameraCore.resumeQueueItems(ids)
            queueSelection = emptySet()
        }
    }

    /** Runs the picked rows again: they go back into the queue and the service takes them. */
    fun retrySelectedQueueItems() {
        val ids = queueSelection.toList()
        if (ids.isEmpty()) return
        scope.launch {
            CameraCore.retryQueueItems(ids)
            queueSelection = emptySet()
        }
    }

    /** Holds the picked rows back: they carry `paused` until the user resumes them. */
    fun pauseSelectedQueueItems() {
        val ids = queueSelection.toList()
        if (ids.isEmpty()) return
        scope.launch {
            CameraCore.pauseQueueItems(ids)
            queueSelection = emptySet()
        }
    }

    /** Removes the picked rows from the queue. */
    fun deleteSelectedQueueItems() {
        val ids = queueSelection.toList()
        if (ids.isEmpty()) return
        scope.launch {
            CameraCore.removeQueueItems(ids)
            queueSelection = emptySet()
        }
    }

    // Wi-Fi state broadcast receiver — refreshes the connectivity row whenever Wi-Fi
    // is toggled or the network switches. Registered for the lifetime of this screen.
    LaunchedEffect(Unit) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                wifiStatus = readWifiStatus(ctx)
            }
        }
        val filter = IntentFilter().apply {
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION)
        }
        context.registerReceiver(receiver, filter)
        try {
            // Keep the coroutine alive so the receiver stays registered.
            awaitCancellation()
        } finally {
            context.unregisterReceiver(receiver)
        }
    }

    // One chain, first applicable step wins, and nothing registered when no step applies —
    // the same shape library and gallery use, so back never means two different things.
    ListingBackChain(
        // The viewer is a dialog with its own dismiss; the list must not pop a folder behind it.
        ListingBackStep(enabled = drawerState.isOpen) {
            scope.launch { drawerState.close() }
        },
        ListingBackStep(enabled = phase === Select) {
            listingState.exitSelection()
        },
        // Out of the queue back to the listing, before leaving the camera module itself.
        ListingBackStep(enabled = viewMode == CameraViewMode.QUEUE) {
            viewMode = CameraViewMode.STORAGE
            listingState.leaveQueue(connection is CameraConnectionState.Connected)
        },
        ListingBackStep(enabled = path.isNotEmpty()) {
            leaveFolder()
        },
    )

    // The link's fate is the phase's first input: a lost link is Offline (which clears the
    // selection), a regained one returns to Browse.
    LaunchedEffect(connection is CameraConnectionState.Connected) {
        listingState.onConnection(connection is CameraConnectionState.Connected)
    }

    LaunchedEffect(connection) {
        if (connection is CameraConnectionState.Connected) {
            errorMessage = null
            runCatching { reloadFiles() }.onFailure { error ->
                errorMessage = error.message ?: error.toString()
            }
        } else {
            listingJob?.cancel()
            listingToken = null
            listing = false
            storages = emptyList()
            selectedStorage = null
            path = emptyList()
            objects = emptyList()
            listingState.dropSelection()
            progress = null
        }
    }

    LaunchedEffect(connection is CameraConnectionState.Connected) {
        if (connection is CameraConnectionState.Connected) {
            // The repository belongs to the session; if the link drops between the
            // state check and this call, the session is gone and there is nothing
            // left to observe.
            runCatching { CameraCore.repository() }.getOrNull()?.progress
                ?.collect { value -> progress = value }
        }
    }

    // A camera that changes on its own — a new capture, a deleted object — refreshes
    // the listing so the screen never shows a stale directory.
    LaunchedEffect(connection is CameraConnectionState.Connected) {
        if (connection is CameraConnectionState.Connected) {
            CameraCore.events.collect { event ->
                when (event.code) {
                    CameraEventCode.OBJECT_ADDED,
                    CameraEventCode.OBJECT_REMOVED,
                    CameraEventCode.OBJECT_INFO_CHANGED,
                    -> runCatching { reloadObjects() }

                    else -> Unit
                }
            }
        }
    }

    val visibleDevices = (devices + manualDevices).distinctBy { it.id }
    val connected = connection is CameraConnectionState.Connected
    // The fun bar's storage actions only make sense while the storages are on screen.
    val storageView = viewMode == CameraViewMode.STORAGE
    val hasSelection = selection.isNotEmpty()
    // The selection acts on the objects on screen; a folder is navigated, never selected,
    // and a row whose object info has not arrived yet cannot be acted on at all.
    val selectableHandles = objects.filter { !it.isFolder && !it.pending }.map { it.handle }

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = false,
        drawerContent = {
            CameraDrawer(
                viewMode = viewMode,
                onSelectView = { selected ->
                    viewMode = selected
                    // The drawer's tab is what moves the state machine: the queue is its own
                    // phase, and coming back lands on browsing (or offline, if the link went).
                    if (selected == CameraViewMode.QUEUE) {
                        listingState.toQueue()
                    } else {
                        listingState.leaveQueue(connected)
                    }
                },
                onClose = { scope.launch { drawerState.close() } },
            )
        },
    ) {
        Scaffold(
            contentWindowInsets = WindowInsets.navigationBars,
            bottomBar = {
                CameraScreenFunBar(
                    drawerOpen = drawerState.isOpen,
                    queueMode = viewMode == CameraViewMode.QUEUE,
                    queueSelectionActive = queueSelection.isNotEmpty(),
                    // The layout switch shows the current layout instead of a boolean: list, or
                    // 1–4 columns, cycleable exactly like library and gallery.
                    gridMode = layout.isGrid,
                    gridEnabled = connected && storageView,
                    // sync has a purpose in every non-queue mode: discover when idle,
                    // re-read the current folder while connected.
                    refreshEnabled = viewMode != CameraViewMode.QUEUE,
                    // The listing outlives the refresh call: reloadObjects() starts the stream
                    // and returns, so the sync glyph has to follow the stream, not the call.
                    refreshBusy = listing,
                    hasSelection = hasSelection,
                    deleteEnabled = connected && hasSelection && storageView,
                    uploadEnabled = connected && storageView,
                    downloadEnabled = connected && hasSelection && storageView,
                    createFolderEnabled = connected && selectedStorage != null && storageView,
                    onToggleDrawer = {
                        scope.launch {
                            if (drawerState.isOpen) drawerState.close() else drawerState.open()
                        }
                    },
                    onToggleGrid = { CameraCore.cycleLayoutMode() },
                    onRefresh = {
                        if (connection is CameraConnectionState.Connected) {
                            refreshCurrentFolder()
                        } else {
                            // Idle / Connecting / Failed — (re-)scan for cameras.
                            errorMessage = null
                            runCatching { CameraCore.discover() }
                                .onFailure { error ->
                                    errorMessage = error.message ?: error.toString()
                                }
                        }
                    },
                    onSelectAll = {
                        // The trio acts on whichever list is on screen: the camera's files in
                        // the storage view, the queue's rows in the queue view.
                        if (viewMode == CameraViewMode.QUEUE) {
                            queueSelection = allQueueItemIds().toSet()
                        } else {
                            listingState.selectAll(selectableHandles)
                        }
                    },
                    onInvert = {
                        if (viewMode == CameraViewMode.QUEUE) {
                            val all = allQueueItemIds()
                            queueSelection = all
                                .map { id -> if (id in queueSelection) null else id }
                                .filterNotNull()
                                .toSet()
                        } else {
                            listingState.invert(selectableHandles)
                        }
                    },
                    onSelectNone = {
                        if (viewMode == CameraViewMode.QUEUE) {
                            queueSelection = emptySet()
                        } else {
                            // Empties the selection but stays in Select: the mode ends on X or
                            // back, never by the last item going away.
                            listingState.clearSelection()
                        }
                    },
                    onCreateFolder = { newFolderName = "" },
                    onDelete = { confirmDelete = true },
                    onDownload = {
                        // The destination folder is chosen first; the download then runs in the
                        // foreground service and survives leaving the screen.
                        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                            addFlags(
                                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
                            )
                            lastDownloadUri?.let {
                                putExtra(DocumentsContract.EXTRA_INITIAL_URI, Uri.parse(it))
                            }
                        }
                        folderLauncher.launch(intent)
                    },
                    onUpload = { uploadLauncher.launch(arrayOf("*/*")) },
                    onCancelSelected = { cancelSelectedQueueItems() },
                    onRetrySelected = { retrySelectedQueueItems() },
                    onDeleteSelected = { deleteSelectedQueueItems() },
                    onPauseSelected = { pauseSelectedQueueItems() },
                    onResumeSelected = { resumeSelectedQueueItems() },
                )
            },
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .consumeWindowInsets(innerPadding)
                    .padding(horizontal = 16.dp),
            ) {
                val status = when (connection) {
                    is CameraConnectionState.Idle -> stringResource(id = R.string.camera_status_idle)
                    is CameraConnectionState.Connecting -> stringResource(
                        id = R.string.camera_status_connecting,
                        connection.device.displayName,
                    )
                    is CameraConnectionState.Connected -> stringResource(
                        id = R.string.camera_status_connected,
                        connection.device.displayName,
                    )
                    is CameraConnectionState.Failed -> stringResource(
                        id = R.string.camera_status_failed,
                        connection.device.displayName,
                    )
                }

                // Connectivity row — always on screen, idle or connected, so the USB and Wi-Fi
                // link state stays visible for the whole session instead of disappearing the
                // moment a camera connects.
                run {
                    val hasUsb = devices.any { it is CameraDevice.Usb }
                    val usbColor = if (hasUsb) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    val wifiConnected = wifiStatus.connected
                    val wifiColor = if (wifiConnected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = if (hasUsb) Icons.Filled.Usb else Icons.Filled.UsbOff,
                                contentDescription = null,
                                tint = usbColor,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = if (hasUsb) {
                                    stringResource(id = R.string.camera_usb_connected)
                                } else {
                                    stringResource(id = R.string.camera_usb_disconnected)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = usbColor,
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.weight(1f).clickable {
                                when {
                                    // The name is withheld for lack of permission — ask for it.
                                    wifiStatus.connected && wifiStatus.ssid == null &&
                                        wifiStatus.needsLocationPermission ->
                                        wifiNamePermissionLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
                                    // Permission is held but the system location switch is off,
                                    // which redacts the name just the same.
                                    wifiStatus.connected && wifiStatus.ssid == null &&
                                        !wifiStatus.locationEnabled ->
                                        context.startActivity(
                                            Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
                                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                        )
                                    else ->
                                        context.startActivity(
                                            Intent(Settings.ACTION_WIFI_SETTINGS)
                                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                        )
                                }
                            },
                        ) {
                            Icon(
                                imageVector = if (wifiConnected) Icons.Filled.Wifi else Icons.Filled.WifiOff,
                                contentDescription = null,
                                tint = wifiColor,
                                modifier = Modifier.size(18.dp),
                            )
                            val connectedSsid = wifiStatus.ssid
                            Text(
                                text = when {
                                    wifiConnected && connectedSsid != null ->
                                        stringResource(id = R.string.camera_wifi_connected, connectedSsid)
                                    wifiConnected && wifiStatus.needsLocationPermission ->
                                        stringResource(id = R.string.camera_wifi_connected_tap_for_name)
                                    wifiConnected && !wifiStatus.locationEnabled ->
                                        stringResource(id = R.string.camera_wifi_connected_location_off)
                                    wifiConnected ->
                                        stringResource(id = R.string.camera_wifi_connected_no_ssid)
                                    else ->
                                        stringResource(id = R.string.camera_wifi_disconnected)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = wifiColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }

                // One row for the session: what is connected on the left, the disconnect
                // control on the right. The button receives a [DisconnectWire] rather than
                // reaching into CameraCore itself, so the action can be swapped at the seam.
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = status,
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                    )
                    if (connection is CameraConnectionState.Connected) {
                        DisconnectButton(wire = disconnectWire)
                    }
                }

                errorMessage?.let {
                    TextButton(onClick = { showErrorDialog = true }) {
                        Text(
                            text = stringResource(id = R.string.camera_error_show),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                // One status line, two live values: the transfer on the left, the listing's own
                // read count on the right. Reusing this line keeps the chrome from growing a
                // second row that appears and disappears within seconds; the sync glyph is what
                // says "still working", this is only the number.
                //
                // The object name is the only part allowed to ellipsize. It is the part that
                // can be arbitrarily long, while the percentage is the reason the line exists —
                // truncating "12.jpg · 96%" into "12.jpg · 9…" would drop exactly the number
                // the user is watching.
                val transfer = progress
                val failureContext = LocalContext.current
                // Which failure matters, not just that one happened: the status line names the
                // response code and says whether the retry budget was already spent, so the
                // user can tell "busy, try again" from "busy, we asked three times".
                val transferStateLabel = when {
                    transfer == null -> null
                    transfer.state == TransferState.COMPLETED ->
                        stringResource(id = R.string.camera_transfer_completed)
                    transfer.state == TransferState.FAILED -> {
                        val reason = CameraFailureText.describeShort(failureContext, transfer.failure)
                        if (reason != null) {
                            stringResource(R.string.camera_transfer_failed_reason, reason)
                        } else {
                            stringResource(id = R.string.camera_transfer_failed)
                        }
                    }
                    transfer.state == TransferState.CANCELLED ->
                        stringResource(id = R.string.camera_transfer_cancelled)
                    else -> null
                }
                val listingLabel = when {
                    !listing -> null
                    objects.isEmpty() -> stringResource(id = R.string.camera_listing_preparing)
                    else -> stringResource(
                        R.string.camera_listing_progress,
                        objects.count { !it.pending },
                        objects.size,
                    )
                }
                if (transfer != null || listingLabel != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            when {
                                transfer == null -> Unit
                                transfer != null && transfer.state == TransferState.RUNNING -> {
                                    Text(
                                        text = transfer.objectName,
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        // fill = false: a short name keeps the percentage beside
                                        // it instead of pushing it to the far end of the row.
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    Text(
                                        text = stringResource(
                                            R.string.camera_transfer_percent,
                                            (transfer.fraction * 100).toInt(),
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(start = 4.dp),
                                    )
                                }
                                transferStateLabel != null -> Text(
                                    text = transferStateLabel,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (listingLabel != null) {
                            Text(
                                text = listingLabel,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                modifier = Modifier.padding(start = 8.dp),
                            )
                        }
                    }
                }

                when (viewMode) {
                    CameraViewMode.STORAGE -> {
                        if (connection is CameraConnectionState.Connected) {
                            if (storages.size > 1) {
                                LazyRow(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                                    items(storages, key = { it.id }) { storage ->
                                        FilterChip(
                                            selected = storage.id == selectedStorage,
                                            onClick = {
                                                selectedStorage = storage.id
                                                path = emptyList()
                                                scope.launch {
                                                    busy = true
                                                    runCatching { reloadObjects() }
                                                        .onFailure { error ->
                                                            errorMessage = error.message ?: error.toString()
                                                        }
                                                    busy = false
                                                }
                                            },
                                            label = { Text(text = storageLabel(storage)) },
                                        )
                                    }
                                }
                            }

                            LazyRow(
                                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                items(PtpMediaFilter.entries.toList(), key = { it.name }) { entry ->
                                    FilterChip(
                                        selected = filter == entry,
                                        onClick = {
                                            filter = entry
                                            scope.launch {
                                                busy = true
                                                runCatching { reloadObjects() }
                                                    .onFailure { error ->
                                                        errorMessage = error.message ?: error.toString()
                                                    }
                                                busy = false
                                            }
                                        },
                                        label = { Text(text = stringResource(id = filterLabel(entry))) },
                                    )
                                }
                            }

                            if (path.isNotEmpty()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    IconButton(onClick = {
                                        path = path.dropLast(1)
                                        scope.launch {
                                            busy = true
                                            runCatching { reloadObjects() }
                                                .onFailure { error ->
                                                    errorMessage = error.message ?: error.toString()
                                                }
                                            busy = false
                                        }
                                    }) {
                                        Icon(
                                            imageVector = Icons.Filled.ArrowBack,
                                            contentDescription = stringResource(id = R.string.camera_action_up),
                                        )
                                    }
                                    Text(
                                        text = path.last().name,
                                        style = MaterialTheme.typography.titleSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }

                            // The one listing pane, shared with library and gallery: list (no images) or
                            // 1–4 columns, lazy in both directions, long-press to select, and
                            // position reported as ids through this screen's own window.
                            val listingItems = remember(objects) { objects.map { it.toListingItem() } }
                            val listingIds = remember(listingItems) {
                                listingItems.map { it.id }.toLongArray()
                            }
                            val emptyText = stringResource(id = R.string.camera_empty_files)
                            ListingPane(
                                ids = listingIds,
                                itemAt = { index, _ -> listingItems.getOrNull(index) },
                                layout = layout,
                                selected = selection,
                                selecting = phase === Select,
                                onActivate = { item ->
                                    val obj = item.payload
                                    when {
                                        obj.pending -> Unit
                                        // A folder is entered, never previewed.
                                        obj.isFolder -> enterFolder(obj)
                                        // A photo opens the viewer on its own thumbnail; the
                                        // viewer pages over this same list.
                                        else -> viewerStartId = obj.handle
                                    }
                                },
                                onToggle = { item -> listingState.toggle(item.id) },
                                onLongPress = { item -> listingState.onLongPress(item) },
                                thumbSlot = { item, thumbModifier ->
                                    val obj = item.payload
                                    Box(modifier = thumbModifier) {
                                        when {
                                            obj.pending -> Box(
                                                modifier = Modifier
                                                    .fillMaxSize()
                                                    .padding(6.dp)
                                                    .background(
                                                        color = MaterialTheme.colorScheme.surfaceVariant,
                                                        shape = MaterialTheme.shapes.small,
                                                    ),
                                            )
                                            obj.isFolder -> Icon(
                                                imageVector = Icons.Filled.Folder,
                                                contentDescription = null,
                                                modifier = Modifier
                                                    .align(Alignment.Center)
                                                    .size(40.dp),
                                            )
                                            else -> ThumbnailImage(
                                                handle = obj.handle,
                                                hasThumbnail = obj.hasThumbnail,
                                                modifier = Modifier.fillMaxSize(),
                                            )
                                        }
                                    }
                                },
                                window = listingState.window,
                                modifier = Modifier.fillMaxSize().padding(top = 8.dp),
                                emptySlot = {
                                    // While the listing is still running, an empty list means
                                    // "nothing yet", not "nothing here": the progress row above
                                    // already says what is happening.
                                    if (!listing) {
                                        Text(
                                            text = emptyText,
                                            style = MaterialTheme.typography.bodyMedium,
                                        )
                                    }
                                },
                            )
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                OutlinedTextField(
                                    value = hostInput,
                                    onValueChange = { hostInput = it },
                                    label = { Text(text = stringResource(id = R.string.camera_section_manual)) },
                                    placeholder = { Text(text = stringResource(id = R.string.camera_hint_host)) },
                                    modifier = Modifier.weight(1f),
                                    singleLine = true,
                                )
                                TextButton(onClick = {
                                    val host = hostInput.trim()
                                    if (host.isNotEmpty()) {
                                        manualDevices = manualDevices + CameraDevice.Ip(host = host)
                                        hostInput = ""
                                    }
                                }) {
                                    Text(text = stringResource(id = R.string.camera_action_add))
                                }
                            }

                            LazyColumn(modifier = Modifier.fillMaxSize().padding(top = 8.dp)) {
                                if (visibleDevices.isEmpty()) {
                                    item {
                                        Text(
                                            text = stringResource(id = R.string.camera_empty_devices),
                                            style = MaterialTheme.typography.bodyMedium,
                                        )
                                    }
                                } else {
                                    items(visibleDevices, key = { it.id }) { device ->
                                        Card(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                            Row(
                                                modifier = Modifier.padding(12.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Row(
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                    ) {
                                                        Text(
                                                            text = device.displayName,
                                                            style = MaterialTheme.typography.bodyLarge,
                                                        )
                                                        if (device is CameraDevice.Ip) {
                                                            Text(
                                                                text = device.host,
                                                                style = MaterialTheme.typography.bodySmall,
                                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                            )
                                                        }
                                                    }
                                                    Row(
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                    ) {
                                                        val sources = when (device) {
                                                            is CameraDevice.Usb -> listOf("usb")
                                                            is CameraDevice.Ip -> device.sources
                                                        }
                                                        sources.forEach { src ->
                                                            val labelId = when (src) {
                                                                "ssdp" -> R.string.camera_source_ssdp
                                                                "mdns" -> R.string.camera_source_mdns
                                                                "usb" -> R.string.camera_source_usb
                                                                "manual" -> R.string.camera_source_manual
                                                                else -> null
                                                            }
                                                            if (labelId != null) {
                                                                FilterChip(
                                                                    selected = false,
                                                                    onClick = {},
                                                                    enabled = false,
                                                                    label = { Text(stringResource(id = labelId)) },
                                                                )
                                                            }
                                                        }
                                                        if (device is CameraDevice.Ip) {
                                                            // One IP can now produce a card per link, so the
                                                            // transport must be visible to tell them apart.
                                                            val transportLabel = if (device.sources.size == 1 &&
                                                                device.sources.first() == "manual"
                                                            ) {
                                                                R.string.camera_transport_auto
                                                            } else {
                                                                when (device.transportKind) {
                                                                    TransportKind.PTP -> R.string.camera_transport_ptp
                                                                    TransportKind.HTTP_SONY -> R.string.camera_transport_http_sony
                                                                    TransportKind.DLNA -> R.string.camera_transport_dlna
                                                                }
                                                            }
                                                            FilterChip(
                                                                selected = false,
                                                                onClick = {},
                                                                enabled = false,
                                                                label = { Text(stringResource(id = transportLabel)) },
                                                            )
                                                        }
                                                        device.manufacturer?.let { brand ->
                                                            Text(
                                                                text = brand,
                                                                style = MaterialTheme.typography.bodySmall,
                                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                            )
                                                        }
                                                    }
                                                }
                                                Button(onClick = {
                                                    scope.launch {
                                                        busy = true
                                                        errorMessage = null
                                                        runCatching { CameraCore.connect(device) }.onFailure { error ->
                                                            errorMessage = error.message ?: error.toString()
                                                        }
                                                        busy = false
                                                    }
                                                }) {
                                                    Text(text = stringResource(id = R.string.camera_action_connect))
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    CameraViewMode.QUEUE -> {
                        // What the link is doing with the transfers that wait in the queue.
                        val linkLabel = when (val retry = retryState) {
                            is CameraRetryState.Retrying -> stringResource(
                                id = R.string.camera_queue_link_retrying,
                                retry.attempt,
                                retry.maxAttempts,
                            )
                            is CameraRetryState.Exhausted ->
                                stringResource(id = R.string.camera_queue_link_failed)
                            else -> if (connected) {
                                stringResource(id = R.string.camera_queue_link_connected)
                            } else {
                                stringResource(id = R.string.camera_queue_link_disconnected)
                            }
                        }
                        Text(
                            text = linkLabel,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = stringResource(id = R.string.camera_queue_hint_select),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        CameraQueueList(
                            batches = queueBatches,
                            runningId = runningItem?.id,
                            selection = queueSelection,
                            selectionActive = queueSelection.isNotEmpty(),
                            onToggleSelection = { id ->
                                queueSelection = if (id in queueSelection) {
                                    queueSelection - id
                                } else {
                                    queueSelection + id
                                }
                            },
                            onLongPressItem = { id -> queueSelection = queueSelection + id },
                            onLongPressBatch = { batchAdd ->
                                val batch = queueBatches.firstOrNull { it.batchAdd == batchAdd }
                                val ids = batch?.items?.map { it.id } ?: emptyList()
                                queueSelection = queueSelection + ids
                            },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(text = stringResource(id = R.string.camera_delete_title)) },
            text = {
                Text(text = stringResource(id = R.string.camera_delete_message, selection.size))
            },
            confirmButton = {
                TextButton(onClick = {
                    val handles = selection.toList()
                    confirmDelete = false
                    scope.launch {
                        busy = true
                        runCatching {
                            CameraCore.delete(handles)
                            reloadFiles()
                        }.onFailure { error ->
                            errorMessage = error.message ?: error.toString()
                        }
                        busy = false
                    }
                }) {
                    Text(text = stringResource(id = R.string.camera_action_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) {
                    Text(text = stringResource(id = R.string.camera_action_cancel))
                }
            },
        )
    }

    pendingDuplicates?.let { prompt ->
        AlertDialog(
            onDismissRequest = { pendingDuplicates = null },
            title = { Text(text = stringResource(id = R.string.camera_queue_duplicate_title)) },
            text = {
                Text(
                    text = stringResource(
                        id = R.string.camera_queue_duplicate_message,
                        prompt.count,
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingDuplicates = null
                    scope.launch {
                        val entries = prompt.drafts.map { draft ->
                            CameraQueueManager.QueueEntry(
                                direction = draft.direction,
                                uriCamera = draft.uriCamera,
                                uriPhone = draft.uriPhone,
                            )
                        }
                        // "Overwrite" means: the row that carries the same identity goes,
                        // and the selection is queued again behind it.
                        CameraCore.overwriteTransfers(CameraQueueStates.now(), entries)
                        CameraTransferService.start(context)
                    }
                }) {
                    Text(text = stringResource(id = R.string.camera_queue_duplicate_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDuplicates = null }) {
                    Text(text = stringResource(id = R.string.camera_action_cancel))
                }
            },
        )
    }

    // The thumbnail viewer (`FOTLAB-…` camera viewer): full screen over the list, paging the
    // same media the list shows. It closes onto an id, and the list scrolls back to that id —
    // the handover is one id, never an index.
    viewerStartId?.let { startId ->
        val media = remember(objects) {
            objects.filter { !it.isFolder && !it.pending }
        }
        CameraThumbnailViewer(
            media = media,
            startId = startId,
            onPageViewed = listingState.window::onPageViewed,
            onDismiss = { lastViewedId ->
                viewerStartId = null
                listingState.window.requestScrollTo(ScrollTarget(Cursor(lastViewedId)))
            },
        )
    }

    newFolderName?.let { draft ->
        AlertDialog(
            onDismissRequest = { newFolderName = null },
            title = { Text(text = stringResource(id = R.string.camera_action_new_folder)) },
            text = {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { newFolderName = it },
                    label = { Text(text = stringResource(id = R.string.camera_hint_folder_name)) },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val name = draft.trim()
                    newFolderName = null
                    if (name.isEmpty()) return@TextButton
                    val storage = selectedStorage ?: return@TextButton
                    val parent = path.lastOrNull()?.handle ?: PTP_PARENT_ROOT
                    scope.launch {
                        busy = true
                        errorMessage = null
                        runCatching {
                            CameraCore.createFolder(storage, parent, name)
                            reloadFiles()
                        }.onFailure { error ->
                            errorMessage = error.message ?: error.toString()
                        }
                        busy = false
                    }
                }) {
                    Text(text = stringResource(id = R.string.camera_action_create))
                }
            },
            dismissButton = {
                TextButton(onClick = { newFolderName = null }) {
                    Text(text = stringResource(id = R.string.camera_action_cancel))
                }
            },
        )
    }

    if (showErrorDialog) {
        val fullMessage = errorMessage.orEmpty()
        val copiedText = stringResource(id = R.string.camera_error_copied)
        AlertDialog(
            onDismissRequest = { showErrorDialog = false },
            title = { Text(text = stringResource(id = R.string.camera_error_dialog_title)) },
            text = {
                Text(
                    text = fullMessage,
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("camera error", fullMessage))
                    Toast.makeText(
                        context,
                        copiedText,
                        Toast.LENGTH_SHORT,
                    ).show()
                    showErrorDialog = false
                }) {
                    Text(text = stringResource(id = R.string.camera_error_copy))
                }
            },
            dismissButton = {
                TextButton(onClick = { showErrorDialog = false }) {
                    Text(text = stringResource(id = R.string.camera_action_cancel))
                }
            },
        )
    }
}

/**
 * One thumbnail, fetched from the camera on demand.
 *
 * The bytes come from the device's own thumbnail command, so a cell that has never been
 * shown costs nothing; an object the device holds no thumbnail for is not asked for one.
 * The decoding happens off the main thread — a thumbnail is a full image, and decoding a
 * handful of them on the UI thread is what makes a grid stutter.
 */
@Composable
private fun ThumbnailImage(handle: Long, hasThumbnail: Boolean, modifier: Modifier = Modifier) {
    var bitmap by remember(handle) { mutableStateOf<ImageBitmap?>(null) }
    // `hasThumbnail` is part of the key on purpose: a row starts out pending (no thumbnail
    // size known yet) and only learns it has one when its object info arrives. Keyed on the
    // handle alone the effect had already run and returned, so the fetch would never happen.
    LaunchedEffect(handle, hasThumbnail) {
        if (!hasThumbnail || bitmap != null) return@LaunchedEffect
        val bytes = runCatching { CameraCore.thumbnail(handle) }.getOrNull() ?: return@LaunchedEffect
        val decoded = withContext(Dispatchers.Default) {
            runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
        } ?: return@LaunchedEffect
        bitmap = decoded.asImageBitmap()
    }
    val current = bitmap
    if (current != null) {
        Image(
            bitmap = current,
            contentDescription = null,
            // Crop inside the tile: the cell is a fixed square and the thumbnail is 160×120, so
            // cropping keeps the tile filled rather than letterboxed. (The viewer uses Fit.)
            contentScale = ContentScale.Crop,
            modifier = modifier.fillMaxSize(),
        )
    }
}

/** Storage label: its description when the device reports one, otherwise its id. */
private fun storageLabel(storage: PtpStorage): String =
    storage.description.ifBlank { storage.id.toString() }

/** Copy for one media filter chip. */
private fun filterLabel(filter: PtpMediaFilter): Int = when (filter) {
    PtpMediaFilter.ALL -> R.string.camera_filter_all
    PtpMediaFilter.IMAGE -> R.string.camera_filter_image
    PtpMediaFilter.VIDEO -> R.string.camera_filter_video
}

/**
 * Seam between the disconnect control and the act that ends a session.
 *
 * The button only renders and calls this; who implements it — `CameraCore` today, another
 * transport or a test double later — is decided by the screen that supplies the wire.
 */
private fun interface DisconnectWire {
    fun disconnect()
}

/** Disconnect control, right-aligned in the connected-session row. */
@Composable
private fun DisconnectButton(wire: DisconnectWire, modifier: Modifier = Modifier) {
    TextButton(onClick = { wire.disconnect() }, modifier = modifier) {
        Text(text = stringResource(id = R.string.camera_action_disconnect))
    }
}

/** Snapshot of the device's Wi-Fi state, for the connectivity row. */
private data class WifiStatus(
    val connected: Boolean = false,
    val ssid: String? = null,
    val needsLocationPermission: Boolean = false,
    val locationEnabled: Boolean = true,
)

/**
 * Reads the current Wi-Fi state.
 *
 * Connection comes from [ConnectivityManager] transport, not [WifiInfo]: on API 29+ the
 * system redacts `WifiInfo.networkId` and `WifiInfo.ssid` for callers without location
 * permission, so an actually connected Wi-Fi used to be reported as "not connected".
 * Looking at all networks also covers a camera hotspot with no internet, which is not
 * necessarily the default network.
 *
 * [ssid] is best-effort — null never means disconnected. [needsLocationPermission] marks
 * the case where a permission request can reveal the name, and [locationEnabled] the case
 * where only the system location switch stands in the way: the system redacts the SSID
 * whenever location services are off, even with the permission granted.
 */
private fun readWifiStatus(context: Context): WifiStatus {
    val appContext = context.applicationContext
    val connectivity = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        ?: return WifiStatus()
    val wifiNetwork = connectivity.allNetworks.firstOrNull { network ->
        connectivity.getNetworkCapabilities(network)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    } ?: return WifiStatus()

    val permissionGranted = appContext.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED
    val ssid = readConnectedSsid(appContext, connectivity, wifiNetwork)
    return WifiStatus(
        connected = true,
        ssid = ssid,
        needsLocationPermission = ssid == null && !permissionGranted,
        locationEnabled = isLocationEnabled(appContext),
    )
}

/**
 * Best-effort SSID of [wifiNetwork], or null when the system withholds it.
 *
 * Two sources are consulted on purpose: [NetworkCapabilities.getTransportInfo] is the
 * current API, but on Android 12+ the copy handed to `getNetworkCapabilities` can arrive
 * without its location-sensitive fields; [WifiManager.getConnectionInfo] still carries
 * the name there. Both are redacted unless the app holds `ACCESS_FINE_LOCATION` and
 * location services are on, so a null result means "unknown", never "disconnected".
 */
@Suppress("DEPRECATION") // getConnectionInfo is the fallback that survives the redaction.
private fun readConnectedSsid(
    context: Context,
    connectivity: ConnectivityManager,
    wifiNetwork: Network,
): String? {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        // An OEM build can refuse the call outright, so a refusal falls through to the
        // legacy source instead of crashing the screen.
        val fromCapabilities = runCatching {
            (connectivity.getNetworkCapabilities(wifiNetwork)?.transportInfo as? WifiInfo)?.ssid
        }.getOrNull()
        validSsid(fromCapabilities)?.let { return it }
    }
    val fromWifiManager = runCatching {
        (context.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.connectionInfo?.ssid
    }.getOrNull()
    return validSsid(fromWifiManager)
}

/** Strips the quoting [WifiInfo] adds, and drops the sentinels that mean "no name". */
private fun validSsid(raw: String?): String? =
    raw?.removeSurrounding("\"")
        ?.takeIf { it.isNotBlank() && it != WifiManager.UNKNOWN_SSID && it != "0x" }

/** Whether the system location switch is on — the SSID stays redacted while it is off. */
@Suppress("DEPRECATION") // Settings.Secure.LOCATION_MODE is the only switch below API 28 (minSdk 26).
private fun isLocationEnabled(context: Context): Boolean {
    val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        ?: return true
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        manager.isLocationEnabled
    } else {
        Settings.Secure.getInt(
            context.contentResolver,
            Settings.Secure.LOCATION_MODE,
            Settings.Secure.LOCATION_MODE_OFF,
        ) != Settings.Secure.LOCATION_MODE_OFF
    }
}
