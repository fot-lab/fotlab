package io.github.fotlab.fotlab.feature.library

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Source
import androidx.compose.material.icons.filled.Deselect
import androidx.compose.material.icons.filled.DriveFileRenameOutline
import androidx.compose.material.icons.filled.FlipToBack
import androidx.compose.material.icons.filled.IosShare
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.SaveAlt
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import io.github.fotlab.fotlab.R
import io.github.fotlab.fotlab.feature.studio.StudioEngine
import io.github.fotlab.fotlab.filebrowser.ListingAction
import io.github.fotlab.fotlab.filebrowser.ListingFunBar
import io.github.fotlab.fotlab.filebrowser.ListingFunBarModel
import io.github.fotlab.fotlab.filebrowser.ListingLayout
import io.github.fotlab.fotlab.filebrowser.layoutKeyIcon
import io.github.fotlab.fotlab.filebrowser.ListingMenuAction
import io.github.fotlab.fotlab.filebrowser.ListingPane
import io.github.fotlab.fotlab.filebrowser.ListingSelectionCount
import io.github.fotlab.fotlab.filebrowser.ListingSyncIcon
import io.github.fotlab.fotlab.filebrowser.NodeThumbnail
import io.github.fotlab.fotlab.filebrowser.RenameNodeDialog
import io.github.fotlab.fotlab.filebrowser.isMedia
import io.github.fotlab.fotlab.filebrowser.listingSubtitle
import io.github.fotlab.fotlab.filebrowser.toListingItem
import kotlinx.coroutines.launch
import android.net.Uri
import android.app.Activity
import android.content.Intent
import android.provider.DocumentsContract
import androidx.compose.ui.platform.LocalContext
import io.github.fotlab.fotlab.data.common.FsNodeObject
import io.github.fotlab.fotlab.data.common.MimeFolderDeleted
import io.github.fotlab.fotlab.data.common.isCollection
import io.github.fotlab.fotlab.media.MediaPreference

/** Drawer width: 80% of the module region (`FOTLAB-UIXDES-000002` R3). */
private const val DrawerWidthFraction = 0.8f

/**
 * Height of the Library fun bar — the former M3 top app bar's 64.dp.
 * `internal` because the Recycle Bin lives in a sibling file and reuses the exact height so its
 * own fun bar (and the drawer's bottom-left close row) aligns in place.
 */
internal val LibraryScreenFunBarHeight = 64.dp

/**
 * The two top-level views the drawer switches between. `Library` is the Source Library — the
 * whole library feature built so far. `RecycleBin` shows removed nodes, whose content is not
 * implemented yet and is left empty for now.
 */
private enum class LibraryViewMode { Library, RecycleBin }

/**
 * Library screen (UI) — the first independent screen, owned by the `feature/library`
 * package alongside its lower layer [LibraryCore] (`FOTLAB-STRUCT-000001`).
 *
 * The screen fills the whole region below the shell's nav bar and splits it into two sibling
 * regions: the content region, and its own fun bar below it. Everything else the screen adds
 * belongs to one of them. The two regions are laid out by a module-level Material3 `Scaffold`
 * nested inside the shell's root `Scaffold` (content + `bottomBar` slot), permitted by
 * `FOTLAB-UIXDES-000002` R3 under its conditions (a)–(c): the drawer wraps the Scaffold, the
 * navigation-bar inset is consumed exactly once, and the bar stays module-owned. In Recycle Bin
 * mode the bin renders its own nested Scaffold and fun bar, so this outer one shows no bar and
 * zeroes its content insets for the bin to own them.
 *
 * The drawer is the native Material3 [ModalNavigationDrawer] wrapped around both regions: it
 * slides over the content and the screen's fun bar, and it can never reach the shell's nav
 * bar region, which lies outside the module region. Its sheet is the Material3 [DrawerSheet]
 * at 80% of the module width, and it carries the close button in its own bottom-left corner,
 * at the exact spot the fun bar's menu icon occupies while closed (`FOTLAB-UIXDES-000002` R6).
 * Edge-swipe gestures are disabled (`gesturesEnabled = false`): the drawer opens only via the
 * fun bar's menu icon and closes via its own X button (plus back / scrim tap); the standard M3
 * slide motion is kept for both.
 *
 * The fun bar follows `FOTLAB-UIXDES-000002` (drawer icon at the far left, overflow at the far
 * right) and fills its leading cluster and two action slots as `FOTLAB-UIXDES-000004`
 * prescribes: a layout-toggle icon (grid / 田字) and a refresh icon sit right of the drawer
 * icon and cycle / reconcile the content; import + new collection show when nothing is selected,
 * export + delete when something is. The overflow menu anchors at the fun bar and therefore
 * opens upward (drop-up) while the bar sits at the screen's bottom edge.
 *
 * The selection itself lives in [LibraryCore.selection] — a process-scoped object. This
 * screen only reads it with plain `remember`; it is never saved with `rememberSaveable`
 * and never restored (`FOTLAB-UIXDES-000004` R3/C6). The display mode is likewise owned by
 * the core and read here (`FOTLAB-UIXDES-000004` R9); the refresh fires a core reconcile
 * (`FOTLAB-UIXDES-000004` R10).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    onNavigateToStudio: () -> Unit,
    onOpenViewer: () -> Unit,
) {
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    // The directory the user is looking at, as a real node id. The top level is the root node
    // (LibraryRoot.ID), not a null "no directory" sentinel — so the same code path lists the
    // root and any folder, and every action (delete gate, import, new folder) names a real parent.
    var currentDirectoryId by remember { mutableStateOf(LibraryRoot.ID) }
    // Which top-level view the drawer selected; defaults to the Source Library (built so far).
    var viewMode by remember { mutableStateOf(LibraryViewMode.Library) }
    var deleteConfirmation by remember { mutableStateOf(false) }
    // Set when a delete press is blocked because a selected node is not a direct child of the
    // directory on screen; drives the "cannot delete" dialog.
    var deleteInvalid by remember { mutableStateOf(false) }
    // Node awaiting a rename from the single-selection edit action; null = dialog closed.
    var renameTarget by remember { mutableStateOf<FsNodeObject?>(null) }
    val scope = rememberCoroutineScope()
    val newCollectionName = stringResource(id = R.string.library_new_collection_name)

    // Process-scoped state owned by the core: read here, never stored here.
    val selectedIds by LibraryCore.selection.selected.collectAsState()
    val selectionModeActive by LibraryCore.selectionModeActive.collectAsState()
    val layoutMode by LibraryCore.layoutMode.collectAsState()

    // Publish the directory the user is currently viewing (normal Library view, never Recycle) so
    // other screens can import into it (`FOTLAB-UIXDES-000004`).
    LaunchedEffect(currentDirectoryId) {
        LibraryCore.setCurrentDirectory(currentDirectoryId)
    }

    val children by remember(currentDirectoryId) {
        LibraryCore.childrenOf(currentDirectoryId)
    }.collectAsState(initial = emptyList())

    val context = LocalContext.current
    val mediaPref = remember { MediaPreference(context) }
    // Per-SAF "last document URI" for imports. The system picker only remembers one global last
    // directory, so import shares the same remembered location as the Studio open-file action (both
    // are "import into the library"). Feeding it back as EXTRA_INITIAL_URI keeps the import picker
    // from fighting the LUT / LCP / DCP / export pickers over the same starting folder.
    val lastImportUri by mediaPref.lastImportUri.collectAsState(initial = null)

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val picked = mutableListOf<Uri>()
            result.data?.clipData?.let { clip ->
                for (i in 0 until clip.itemCount) picked += clip.getItemAt(i).uri
            } ?: result.data?.data?.let { picked += it }
            if (picked.isNotEmpty()) {
                // Remember read access across process death so the next import opens here.
                picked.forEach { uri ->
                    runCatching {
                        context.contentResolver.takePersistableUriPermission(
                            uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION,
                        )
                    }
                }
                scope.launch {
                    mediaPref.setLastImportUri(picked.first().toString())
                    LibraryCore.importUris(currentDirectoryId, picked)
                }
            }
        }
    }

    // Drawer first, then the directory: back closes the drawer before leaving a folder.
    // The directory back is only for the Library view; the Recycle Bin drives its own back stack.
    BackHandler(enabled = drawerState.isOpen) { scope.launch { drawerState.close() } }
    BackHandler(enabled = !drawerState.isOpen && viewMode == LibraryViewMode.Library && currentDirectoryId != LibraryRoot.ID) { currentDirectoryId = LibraryRoot.ID }

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = false,
        drawerContent = {
            LibraryDrawer(
                viewMode = viewMode,
                onSelectView = { viewMode = it },
                onClose = { scope.launch { drawerState.close() } },
            )
        },
    ) {
        // Module-level Scaffold nested inside the shell's root Scaffold (allowed by
        // FOTLAB-UIXDES-000002 R3, conditions a–c): it lives inside the drawer content subtree
        // so the drawer covers the fun bar; the bar stays module-owned and non-persistent.
        // It consumes only the navigation-bar inset the shell does not (the shell zeroed its own
        // contentWindowInsets). In Recycle Bin mode the bin renders its own nested Scaffold and
        // fun bar, so here we show no bar and zero the insets — the bin's Scaffold must be the
        // single layer that measures to the screen's bottom edge and consumes that inset.
        val isLibraryView = viewMode == LibraryViewMode.Library
        Scaffold(
            contentWindowInsets = if (isLibraryView) WindowInsets.navigationBars else WindowInsets(0, 0, 0, 0),
            bottomBar = {
                if (isLibraryView) {
                    LibraryScreenFunBar(
                        selectionModeActive = selectionModeActive,
                        selectionSize = selectedIds.size,
                        candidateIds = children.mapNotNull { it.fsNodeId },
                        // The bar's layout key draws the glyph of the mode the screen is in, through
                        // the one mapping shared with camera and gallery (`FOTLAB-UIXDES-000004` R9).
                        layout = layoutMode,
                        onCycleLayout = { scope.launch { LibraryCore.cycleLayoutMode() } },
                        // Handed over un-launched: the icon owns the sweep's lifetime so its
                        // rotation can be scoped to it (R11).
                        onRefresh = { LibraryCore.refresh() },
                        onOpenDrawer = { scope.launch { drawerState.open() } },
                        onImport = {
                            importLauncher.launch(
                                Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                                    addCategory(Intent.CATEGORY_OPENABLE)
                                    type = "*/*"
                                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                                    lastImportUri?.let {
                                        putExtra(DocumentsContract.EXTRA_INITIAL_URI, Uri.parse(it))
                                    }
                                },
                            )
                        },
                        onCreateCollection = {
                            scope.launch {
                                LibraryCore.createCollection(
                                    parentId = currentDirectoryId,
                                    name = newCollectionName,
                                )
                            }
                        },
                        onExitSelection = { LibraryCore.exitSelectionMode() },
                        onRename = {
                            // Exactly one node is selected (the edit icon only shows then): open its
                            // rename dialog with the current name prefilled.
                            val id = selectedIds.singleOrNull()
                            renameTarget = children.firstOrNull { it.fsNodeId == id }
                        },
                        // Same wiring as the viewer's "open in Studio": resolve the single selected node,
                        // hand its uri to the studio engine, and switch to Studio. Lets files the viewer
                        // cannot preview reach Studio's decoder in one tap from the bar.
                        onOpenInStudio = {
                            val id = selectedIds.singleOrNull()
                            children.firstOrNull { it.fsNodeId == id }?.uriStorage
                                ?.let { StudioEngine.setCurrentNode(it) }
                            onNavigateToStudio()
                        },
                        // Export shape is undecided (`FOTLAB-UIXDES-000004` Q6): the slot is
                        // present as required by R4, the behaviour is added when Q6 is settled.
                        onExport = { /* TODO: export, pending Q6 */ },
                        onDelete = {
                            scope.launch {
                                // Gate: only nodes directly under the directory on screen may be deleted
                                // from here; recursion into subfolders is not re-checked (`FOTLAB-UIXDES-000004`).
                                if (LibraryCore.selectionDirectlyUnder(currentDirectoryId)) {
                                    deleteConfirmation = true
                                } else {
                                    deleteInvalid = true
                                }
                            }
                        },
                    )
                }
            },
        ) { innerPadding ->
            // Content region only: the fun bar sits in the Scaffold's bottomBar slot; the viewer
            // lives in its own navigation destination now, not an overlay here.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .consumeWindowInsets(innerPadding),
            ) {
                when (viewMode) {
                    LibraryViewMode.Library -> {
                        // Shared pane (`filebrowser`): lazy, identity-driven, and list mode never asks
                        // for an image. Rows are built once per directory change from the DAO order,
                        // which is this screen's sequence — the pane itself only ever sees ids.
                        val listingItems = remember(children) { children.map { it.toListingItem() } }
                        val listingIds = remember(listingItems) { listingItems.map { it.id }.toLongArray() }
                        val emptyText = stringResource(id = R.string.library_empty_directory)
                        ListingPane(
                            ids = listingIds,
                            itemAt = { index, _ -> listingItems.getOrNull(index) },
                            layout = layoutMode,
                            selected = selectedIds,
                            selecting = selectionModeActive,
                            onActivate = { item ->
                                val node = item.payload
                                when {
                                    node.isCollection() ->
                                        node.fsNodeId?.let { currentDirectoryId = it }
                                    isMedia(node.typeMime) -> {
                                        // Open the viewer on the tapped media, paging through the
                                        // folder's media in its current sort order. The session is
                                        // handed over through the core, then the screen navigates to
                                        // the viewer destination (viewer-as-screen). The hand-off
                                        // carries the node's id, not its index.
                                        val media = children.filter { isMedia(it.typeMime) }
                                        LibraryCore.setViewerSession(media, item.id)
                                        onOpenViewer()
                                    }
                                    else -> LibraryCore.selection.toggle(item.id)
                                }
                            },
                            onToggle = { item -> LibraryCore.selection.toggle(item.id) },
                            // Long press enters the selection action mode and selects the node as its
                            // first pick (`FOTLAB-UIXDES-000004` selection action mode). A collection is
                            // selectable too: it can be deleted like any other node, and the delete
                            // walks its subtree (`FOTLAB-DATABS-000002` R12; `FOTLAB-UIXDES-000004` Q4).
                            onLongPress = { item -> item.payload.fsNodeId?.let { LibraryCore.enterSelectionMode(it) } },
                            thumbSlot = { item, thumbModifier ->
                                NodeThumbnail(node = item.payload, modifier = thumbModifier)
                            },
                            window = LibraryCore.window,
                            modifier = Modifier.fillMaxSize(),
                            emptySlot = {
                                Text(text = emptyText, modifier = Modifier.padding(16.dp))
                            },
                        )
                    }
                    // Recycle Bin: removed nodes, grouped by their shared delete-batch timestamp.
                    LibraryViewMode.RecycleBin -> {
                        LibraryRecycleScreen(
                            onOpenDrawer = { scope.launch { drawerState.open() } },
                            onCycleLayout = { scope.launch { LibraryCore.cycleLayoutMode() } },
                            onRefresh = { LibraryCore.refresh() },
                            onOpenViewer = onOpenViewer,
                        )
                    }
                }
            }
        }
    }

    if (deleteConfirmation) {
        AlertDialog(
            onDismissRequest = { deleteConfirmation = false },
            title = { Text(text = stringResource(id = R.string.library_delete_title)) },
            text = { Text(text = stringResource(id = R.string.library_delete_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleteConfirmation = false
                        scope.launch { LibraryCore.deleteSelected() }
                    },
                ) {
                    Text(text = stringResource(id = R.string.common_action_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteConfirmation = false }) {
                    Text(text = stringResource(id = R.string.common_action_cancel))
                }
            },
        )
    }

    if (deleteInvalid) {
        AlertDialog(
            onDismissRequest = { deleteInvalid = false },
            title = { Text(text = stringResource(id = R.string.library_delete_invalid_title)) },
            text = { Text(text = stringResource(id = R.string.library_delete_invalid_message)) },
            confirmButton = {
                TextButton(onClick = { deleteInvalid = false }) {
                    Text(text = stringResource(id = R.string.common_action_ok))
                }
            },
        )
    }

    if (renameTarget != null) {
        RenameNodeDialog(
            initialName = renameTarget!!.nameDisplay,
            onDismiss = { renameTarget = null },
            onConfirm = { newName ->
                scope.launch {
                    renameTarget!!.fsNodeId?.let { LibraryCore.renameNode(it, newName) }
                    renameTarget = null
                }
            },
        )
    }
}

/**
 * The library drawer sheet: the Material3 [DrawerSheet] at 80% of the module width
 * (`FOTLAB-UIXDES-000002` R3), holding module-private content only (R5).
 *
 * [DrawerSheet] supplies the M3 container treatment — surface colour, the rounded trailing
 * edge and the tonal elevation — so the sheet reads as a proper M3 modal drawer while it
 * slides. The slide and the scrim fade follow the M3 standard motion (standard easing,
 * `FastOutSlowInEasing`), which [ModalNavigationDrawer] provides out of the box.
 *
 * The close button sits in the sheet's own bottom-left corner, at the position the fun bar's
 * three-line icon occupies while the drawer is closed: the affordance the user pressed is
 * replaced in place by its counterpart (`FOTLAB-UIXDES-000002` R6). The close row shares the
 * fun bar's 64.dp height and the same navigation-bar inset, so the two icons land on exactly
 * the same spot.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LibraryDrawer(
    viewMode: LibraryViewMode,
    onSelectView: (LibraryViewMode) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ModalDrawerSheet(
        modifier = modifier
            .fillMaxHeight()
            .fillMaxWidth(DrawerWidthFraction),
    ) {
        // Row 1: Recycle Bin — shows removed nodes (content not built yet, left empty).
        DrawerNavItem(
            icon = Icons.Filled.Delete,
            label = stringResource(id = R.string.library_recycle_bin),
            contentDescription = stringResource(id = R.string.library_cd_recycle_bin),
            selected = viewMode == LibraryViewMode.RecycleBin,
            onClick = {
                onSelectView(LibraryViewMode.RecycleBin)
                onClose()
            },
        )
        // Row 2: Library (Source Library) — the library feature built so far.
        DrawerNavItem(
            icon = Icons.Filled.Source,
            label = stringResource(id = R.string.library_library),
            contentDescription = stringResource(id = R.string.library_cd_library),
            selected = viewMode == LibraryViewMode.Library,
            onClick = {
                onSelectView(LibraryViewMode.Library)
                onClose()
            },
        )

        // Push the close affordance to the bottom-left, level with the fun bar's menu icon.
        Spacer(modifier = Modifier.weight(1f))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.navigationBars)
                .height(LibraryScreenFunBarHeight),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = onClose,
                modifier = Modifier.padding(start = 4.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = stringResource(id = R.string.common_drawer_close),
                )
            }
        }
    }
}

/**
 * A single drawer navigation row: a leading icon plus its label, with the selected row
 * tinted by the M3 secondary container. Tapping switches the top-level view and closes the drawer.
 */
@Composable
private fun DrawerNavItem(
    icon: ImageVector,
    label: String,
    contentDescription: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (selected) {
                    Modifier.background(MaterialTheme.colorScheme.secondaryContainer)
                } else {
                    Modifier
                },
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            modifier = Modifier.size(24.dp),
        )
        Spacer(modifier = Modifier.width(16.dp))
        Text(text = label, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun LibraryScreenFunBar(
    selectionModeActive: Boolean,
    selectionSize: Int,
    candidateIds: List<Long>,
    layout: ListingLayout,
    onCycleLayout: () -> Unit,
    // Suspending, not a plain callback: the icon's rotation is scoped to this sweep, so it has to
    // be able to await the sweep's end and stop on it (`FOTLAB-UIXDES-000004` R11).
    onRefresh: suspend () -> Unit,
    onOpenDrawer: () -> Unit,
    onImport: () -> Unit,
    onCreateCollection: () -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit,
    onExitSelection: () -> Unit,
    onRename: () -> Unit,
    onOpenInStudio: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val selection = LibraryCore.selection

    // The bar itself — surface, height, navigation-bar inset, action slots, overflow menu — is the
    // shared `filebrowser.ListingFunBar`; what stays here is this screen's assembly of it. The slots
    // swap on the selection action mode, not on the count: import + new collection when the mode is
    // off, export + delete when it is on (`FOTLAB-UIXDES-000004` R1). The overflow keeps the
    // select-all / invert / select-none trio in both modes.
    val model = ListingFunBarModel(
        actions = if (!selectionModeActive) {
            listOf(
                ListingAction(
                    id = "import",
                    // Import: the arrow coming from outside down into the tray — data enters the
                    // app (`FOTLAB-UIXDES-000005` R2).
                    icon = Icons.Filled.SaveAlt,
                    contentDescription = stringResource(id = R.string.common_action_import),
                    onClick = onImport,
                ),
                ListingAction(
                    id = "new_collection",
                    icon = Icons.Filled.CreateNewFolder,
                    contentDescription = stringResource(id = R.string.common_action_new_folder),
                    onClick = onCreateCollection,
                ),
            )
        } else {
            listOf(
                ListingAction(
                    id = "export",
                    // Export: the arrow rising out of the box — data leaves the app.
                    icon = Icons.Filled.IosShare,
                    contentDescription = stringResource(id = R.string.common_action_export),
                    onClick = onExport,
                ),
                ListingAction(
                    id = "delete",
                    icon = Icons.Filled.Delete,
                    contentDescription = stringResource(id = R.string.common_action_delete_selection),
                    onClick = onDelete,
                ),
            )
        },
        overflow = listOf(
            ListingMenuAction(
                id = "select_all",
                label = stringResource(id = R.string.common_selection_select_all),
                icon = Icons.Filled.SelectAll,
                onClick = { selection.selectAll(candidateIds) },
            ),
            ListingMenuAction(
                id = "invert",
                label = stringResource(id = R.string.common_selection_invert),
                icon = Icons.Filled.FlipToBack,
                onClick = { selection.invert(candidateIds) },
            ),
            ListingMenuAction(
                id = "select_none",
                label = stringResource(id = R.string.common_selection_select_none),
                icon = Icons.Filled.Deselect,
                onClick = { selection.clear() },
            ),
        ),
        overflowContentDescription = stringResource(id = R.string.common_action_more_options),
    )

    ListingFunBar(model = model, modifier = modifier) {
        // Leading cluster swaps on the selection action mode: with the mode off it is drawer + grid
        // + sync; once the mode is on the drawer becomes a Close (exit the mode) and the grid slot
        // becomes a rename pencil plus open-in-Studio (single) or the bare count (several) — sync is
        // hidden while selecting. The bar has no title, so the count is shown only here. The mode is
        // independent of the selection count: it stays on after everything is deselected, so the
        // Close is the only way out.
        if (!selectionModeActive) {
            IconButton(onClick = onOpenDrawer) {
                Icon(
                    imageVector = Icons.Filled.Menu,
                    contentDescription = stringResource(id = R.string.common_drawer_open),
                )
            }
            IconButton(onClick = onCycleLayout) {
                Icon(
                    imageVector = layout.layoutKeyIcon,
                    contentDescription = stringResource(id = R.string.library_cd_layout_mode),
                )
            }
            // The refresh icon spins for the length of the reconcile it starts, and stops on
            // whichever comes first: the reconcile returning, or its one-minute animation ceiling
            // (`FOTLAB-UIXDES-000004` R10/R11).
            ListingSyncIcon(onSweep = onRefresh)
        } else {
            IconButton(onClick = onExitSelection) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = stringResource(id = R.string.library_cd_clear_selection),
                )
            }
            if (selectionSize == 1) {
                IconButton(onClick = onRename) {
                    Icon(
                        imageVector = Icons.Filled.DriveFileRenameOutline,
                        contentDescription = stringResource(id = R.string.library_cd_rename),
                    )
                }
                // Open the single selected node in Studio straight from the bar. This is the quick
                // path for files the viewer cannot preview: it routes them into Studio's decoder
                // the same way the viewer's "open in Studio" does.
                IconButton(onClick = onOpenInStudio) {
                    Icon(
                        imageVector = Icons.Filled.AddPhotoAlternate,
                        contentDescription = stringResource(id = R.string.library_viewer_cd_open_in_studio),
                    )
                }
            } else {
                ListingSelectionCount(selectionSize)
            }
        }
    }
}
