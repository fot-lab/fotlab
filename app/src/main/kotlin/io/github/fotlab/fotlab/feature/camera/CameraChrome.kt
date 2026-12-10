package io.github.fotlab.fotlab.feature.camera

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Deselect
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FlipToBack
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Queue
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Source
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.fotlab.fotlab.R
import io.github.fotlab.fotlab.feature.camera.model.PtpStorage
import io.github.fotlab.fotlab.filebrowser.ListingAction
import io.github.fotlab.fotlab.filebrowser.ListingFunBar
import io.github.fotlab.fotlab.filebrowser.ListingFunBarModel
import io.github.fotlab.fotlab.filebrowser.ListingLayout
import io.github.fotlab.fotlab.filebrowser.ListingMenuAction
import io.github.fotlab.fotlab.filebrowser.ListingSelectionCount
import io.github.fotlab.fotlab.filebrowser.layoutKeyIcon
import io.github.fotlab.fotlab.ui.SpinningSyncIcon

/** Height shared by the camera fun bar and the drawer's in-place close row. */
internal val CameraScreenFunBarHeight = 64.dp

/**
 * The camera fun bar: module-owned, pinned to the bottom of the screen's content region
 * (`FOTLAB-UIXDES-000002` R1).
 *
 * The leading cluster carries the three affordances that are always meaningful: the drawer
 * toggle (the three-line glyph opens the drawer, the close glyph closes it again), the layout
 * switch (list and 1–4 columns, the same cycle the library and gallery use) and the refresh that
 * re-reads the folder currently on screen.
 *
 * The trailing cluster carries the overflow menu — the selection trio, shared with the
 * library — plus two slots whose glyph depends on whether anything is selected. With a
 * selection they offer download and delete; without one they offer upload and new folder.
 * The two pairs are mutually exclusive by construction: upload and download are the two ends
 * of one transfer, and a new folder and a delete are the two ends of one destructive action.
 *
 * **The queue has its own face.** In the queue view the bar drops the layout switch and the
 * refresh — neither means anything there — and, once the user has picked rows with a long
 * press, it offers the three actions that apply to the selection: cancel, retry and delete.
 * The drawer toggle and the overflow menu stay in place in every mode: the overflow also
 * carries the queue's two remaining states, pause and resume.
 */
@Composable
internal fun CameraScreenFunBar(
    drawerOpen: Boolean,
    queueMode: Boolean,
    queueSelectionActive: Boolean,
    // Whether the listing is in selection action mode (library/gallery parity): drawer + layout +
    // sync swap to close + count while this is on, exactly like the library bar does.
    selectionModeActive: Boolean,
    selectionCount: Int,
    // The current display mode, not a list/grid boolean: the key has five modes to cycle, and its
    // glyph has to answer for the one it is in (`FOTLAB-UIXDES-000004` R9).
    layout: ListingLayout,
    gridEnabled: Boolean,
    refreshEnabled: Boolean,
    // Whether the refresh's work is still running outside the call — the camera's listing is a
    // stream that outlives `onRefresh`, so the glyph has to follow the stream instead.
    refreshBusy: Boolean,
    hasSelection: Boolean,
    deleteEnabled: Boolean,
    uploadEnabled: Boolean,
    downloadEnabled: Boolean,
    createFolderEnabled: Boolean,
    onToggleDrawer: () -> Unit,
    onToggleGrid: () -> Unit,
    // Suspending, not a plain callback: the shared icon owns the refresh's lifetime, so its
    // counter-clockwise rotation can be scoped to it — the same contract the Library bars use.
    onRefresh: suspend () -> Unit,
    onSelectAll: () -> Unit,
    onInvert: () -> Unit,
    onSelectNone: () -> Unit,
    onCreateFolder: () -> Unit,
    onDelete: () -> Unit,
    onDownload: () -> Unit,
    onUpload: () -> Unit,
    // The close button in selection mode exits the mode (parity with library/gallery).
    onExitSelection: () -> Unit,
    // The queue's multi-selection: the three actions that apply to the selected rows.
    onCancelSelected: () -> Unit,
    onRetrySelected: () -> Unit,
    onDeleteSelected: () -> Unit,
    // The two states a selected row can be moved between, in the overflow menu.
    onPauseSelected: () -> Unit,
    onResumeSelected: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // The bar itself is the shared `filebrowser.ListingFunBar`; what lives here is the camera's
    // assembly of it from the current phase. The queue has its own face: no layout switch, no
    // refresh (neither means anything there), and once rows are picked, cancel / retry / delete.
    // The queue's own two states: a selected row can be held back, and a held-back row can be put
    // back into the queue. Read as values (not inside a `buildList` lambda) so the localised
    // strings are resolved in composition.
    val queueOverflow = if (queueMode) {
        listOf(
            ListingMenuAction(
                id = "queue_pause",
                label = stringResource(id = R.string.camera_queue_action_pause),
                icon = Icons.Filled.Pause,
                onClick = onPauseSelected,
            ),
            ListingMenuAction(
                id = "queue_resume",
                label = stringResource(id = R.string.camera_queue_action_resume),
                icon = Icons.Filled.PlayArrow,
                onClick = onResumeSelected,
            ),
        )
    } else {
        emptyList()
    }
    val model = ListingFunBarModel(
        actions = when {
            queueMode -> if (queueSelectionActive) {
                listOf(
                    ListingAction(
                        id = "queue_cancel",
                        icon = Icons.Filled.Cancel,
                        contentDescription = stringResource(id = R.string.camera_queue_action_cancel),
                        onClick = onCancelSelected,
                    ),
                    ListingAction(
                        id = "queue_retry",
                        icon = Icons.Filled.Refresh,
                        contentDescription = stringResource(id = R.string.camera_queue_action_retry),
                        onClick = onRetrySelected,
                    ),
                    ListingAction(
                        id = "queue_delete",
                        icon = Icons.Filled.Delete,
                        contentDescription = stringResource(id = R.string.camera_queue_action_delete),
                        onClick = onDeleteSelected,
                    ),
                )
            } else {
                emptyList()
            }
            else -> listOf(
                // Slot A: upload without a selection, download with one. The two are the two ends
                // of one transfer, so they share the slot.
                ListingAction(
                    id = if (hasSelection) "download" else "upload",
                    icon = if (hasSelection) Icons.Filled.Download else Icons.Filled.Upload,
                    contentDescription = stringResource(
                        id = if (hasSelection) R.string.camera_cd_download else R.string.camera_cd_upload,
                    ),
                    enabled = if (hasSelection) downloadEnabled else uploadEnabled,
                    onClick = if (hasSelection) onDownload else onUpload,
                ),
                // Slot B: a new folder without a selection, delete with one.
                ListingAction(
                    id = if (hasSelection) "delete" else "new_folder",
                    icon = if (hasSelection) Icons.Filled.Delete else Icons.Filled.CreateNewFolder,
                    contentDescription = stringResource(
                        id = if (hasSelection) R.string.camera_cd_delete else R.string.camera_cd_new_folder,
                    ),
                    enabled = if (hasSelection) deleteEnabled else createFolderEnabled,
                    onClick = if (hasSelection) onDelete else onCreateFolder,
                ),
            )
        },
        overflow = listOf(
            ListingMenuAction(
                id = "select_all",
                label = stringResource(id = R.string.common_selection_select_all),
                icon = Icons.Filled.SelectAll,
                onClick = onSelectAll,
            ),
            ListingMenuAction(
                id = "invert",
                label = stringResource(id = R.string.common_selection_invert),
                icon = Icons.Filled.FlipToBack,
                onClick = onInvert,
            ),
            ListingMenuAction(
                id = "select_none",
                label = stringResource(id = R.string.common_selection_select_none),
                icon = Icons.Filled.Deselect,
                onClick = onSelectNone,
            ),
        ) + queueOverflow,
        overflowContentDescription = stringResource(id = R.string.camera_cd_more_options),
    )

    ListingFunBar(model = model, modifier = modifier) {
        // The leading cluster swaps on selection action mode — exactly like library and gallery:
        // drawer + layout + sync while idle, close + count while selecting. The mode lives in the
        // state machine, so the bar cannot drift from the list: both agree on when the mode is on.
        val inSelectLeading = selectionModeActive || queueSelectionActive
        if (inSelectLeading) {
            IconButton(onClick = onExitSelection) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = stringResource(id = R.string.library_cd_clear_selection),
                )
            }
            ListingSelectionCount(selectionCount)
        } else {
            // The drawer toggle keeps the slot filled in both states: the three-line glyph opens
            // the drawer, the close glyph closes it again.
            IconButton(onClick = onToggleDrawer) {
                Icon(
                    imageVector = if (drawerOpen) Icons.Filled.Close else Icons.Filled.Menu,
                    contentDescription = stringResource(
                        id = if (drawerOpen) {
                            R.string.common_drawer_close
                        } else {
                            R.string.common_drawer_open
                        },
                    ),
                )
            }

            // The layout switch and the refresh belong to the storage view; the queue has neither
            // a layout nor a folder to re-read, so the bar carries the drawer toggle alone there.
            if (!queueMode) {
                IconButton(onClick = onToggleGrid, enabled = gridEnabled) {
                    Icon(
                        // The glyph names the layout the screen is in, through the one mapping all
                        // three surfaces share — the camera used to draw the opposite one here, so
                        // a grid looked like a list in its own bar.
                        imageVector = layout.layoutKeyIcon,
                        contentDescription = stringResource(id = R.string.camera_cd_layout_mode),
                    )
                }

                SpinningSyncIcon(
                    onRefresh = onRefresh,
                    contentDescription = stringResource(id = R.string.camera_cd_refresh),
                    enabled = refreshEnabled,
                    busy = refreshBusy,
                )
            }
        }
    }
}

/**
 * The camera drawer, at 80% of the module width (`FOTLAB-UIXDES-000002` R3). Its bottom-left
 * close button shares the fun bar's height and inset so opening the drawer replaces the menu
 * icon in place (R6). Content is module-private (R5).
 *
 * Navigation is one vertical list — the same shape library and gallery use. Three fixed
 * entries top the list: **Settings**, **Queue**, then the dynamic storage list — one row
 * per [PtpStorage], visible even when there is only one.
 *
 * Unlike the old TabRow, the drawer does not embed settings content directly. The settings
 * entry switches the main surface to [CameraViewMode.SETTINGS], the same way queue does —
 * surface-side, drawer-side only carries a navigation row.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CameraDrawer(
    viewMode: CameraViewMode,
    storages: List<PtpStorage>,
    selectedStorage: Long?,
    onSelectView: (CameraViewMode) -> Unit,
    onSelectStorage: (Long) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ModalDrawerSheet(
        modifier = modifier
            .fillMaxHeight()
            .fillMaxWidth(0.8f),
    ) {
        // ── Fixed navigation entries ────────────────────────────────────────
        DrawerNavItem(
            icon = Icons.Filled.Settings,
            label = stringResource(id = R.string.camera_tab_settings),
            contentDescription = stringResource(id = R.string.camera_cd_tab_settings),
            selected = viewMode == CameraViewMode.SETTINGS,
            onClick = { onSelectView(CameraViewMode.SETTINGS); onClose() },
        )
        DrawerNavItem(
            icon = Icons.Filled.Queue,
            label = stringResource(id = R.string.camera_tab_queue),
            contentDescription = stringResource(id = R.string.camera_cd_tab_queue),
            selected = viewMode == CameraViewMode.QUEUE,
            onClick = { onSelectView(CameraViewMode.QUEUE); onClose() },
        )

        // ── Dynamic storage list ─────────────────────────────────────────────
        Text(
            text = stringResource(id = R.string.camera_drawer_storages_section),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
        )
        storages.forEach { storage ->
            DrawerNavItem(
                icon = Icons.Filled.Source,
                label = storageLabel(storage),
                contentDescription = stringResource(id = R.string.camera_cd_tab_storage),
                selected = viewMode == CameraViewMode.STORAGE && selectedStorage == storage.id,
                onClick = {
                    onSelectStorage(storage.id)
                    onSelectView(CameraViewMode.STORAGE)
                    onClose()
                },
            )
        }

        Spacer(modifier = Modifier.weight(1f))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.navigationBars)
                .height(CameraScreenFunBarHeight),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onClose) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = stringResource(id = R.string.common_drawer_close),
                )
            }
        }
    }
}

/** Single drawer navigation row: icon + label, selected row tinted by the secondary container. */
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

/**
 * The settings panel — the drawer's Settings tab landed on the main surface.
 *
 * Collects the camera module's own settings from [CameraCore] and renders the three
 * knobs (discovery timeout, keepalive, PTP std-only). Previously these sat inside the
 * drawer; now they are one drawer tab away from the queue and the storage list.
 */
@Composable
internal fun CameraSettingsPanel() {
    val settings by CameraCore.settings.collectAsState()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
    ) {
        Text(
            text = stringResource(id = R.string.camera_drawer_settings_title),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
        Text(
            text = stringResource(id = R.string.camera_drawer_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp),
        )

        Column(modifier = Modifier.padding(vertical = 4.dp)) {
            StepperSetting(
                title = stringResource(id = R.string.camera_setting_mdns_timeout),
                supporting = stringResource(id = R.string.camera_setting_mdns_timeout_supporting),
                value = settings.mdnsTimeoutSeconds,
                step = 1,
                minimum = CameraSettings.MIN_MDNS_TIMEOUT_SECONDS,
                maximum = CameraSettings.MAX_MDNS_TIMEOUT_SECONDS,
                onChange = { CameraCore.setMdnsTimeoutSeconds(it) },
            )

            StepperSetting(
                title = stringResource(id = R.string.camera_setting_keepalive),
                supporting = stringResource(id = R.string.camera_setting_keepalive_supporting),
                value = settings.keepaliveIntervalSeconds,
                step = 5,
                minimum = CameraSettings.MIN_KEEPALIVE_INTERVAL_SECONDS,
                maximum = CameraSettings.MAX_KEEPALIVE_INTERVAL_SECONDS,
                onChange = { CameraCore.setKeepaliveIntervalSeconds(it) },
            )

            SwitchSetting(
                title = stringResource(id = R.string.camera_setting_ptp_std_only),
                supporting = stringResource(id = R.string.camera_setting_ptp_std_only_supporting),
                checked = settings.ptpStdOnly,
                onChange = { CameraCore.setPtpStdOnly(it) },
            )
        }
    }
}

/** Storage label: its description when the device reports one, otherwise its id. */
private fun storageLabel(storage: PtpStorage): String =
    storage.description.ifBlank { storage.id.toString() }

/**
 * One boolean setting row: a title, a supporting line and a Switch toggle.
 *
 * A switch rather than a checkbox on purpose — the value is a live preference that
 * takes effect on the next session start, and a switch communicates "next state"
 * more clearly than a checkbox does.
 */
@Composable
private fun SwitchSetting(
    title: String,
    supporting: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = supporting,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onChange,
        )
    }
}

/**
 * One numeric setting row: a title, a supporting line, the current value and a pair of
 * step buttons.
 *
 * A stepper rather than a free-text field on purpose — the two values are bounded and
 * coarse (seconds), and a stepper cannot produce an out-of-range or unparsable value.
 * The value is clamped to [minimum]..[maximum] here, so the buttons stop at the ends
 * rather than silently storing something the clamp would undo.
 */
@Composable
private fun StepperSetting(
    title: String,
    supporting: String,
    value: Int,
    step: Int,
    minimum: Int,
    maximum: Int,
    onChange: (Int) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 8.dp, top = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = supporting,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(
            onClick = { onChange((value - step).coerceAtLeast(minimum)) },
            enabled = value > minimum,
        ) {
            Icon(
                imageVector = Icons.Filled.Remove,
                contentDescription = stringResource(id = R.string.camera_setting_decrease, title),
            )
        }
        Text(
            text = stringResource(id = R.string.camera_setting_seconds, value),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.width(48.dp),
            textAlign = TextAlign.Center,
        )
        IconButton(
            onClick = { onChange((value + step).coerceAtMost(maximum)) },
            enabled = value < maximum,
        ) {
            Icon(
                imageVector = Icons.Filled.Add,
                contentDescription = stringResource(id = R.string.camera_setting_increase, title),
            )
        }
    }
}
