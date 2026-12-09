package io.github.fotlab.fotlab.feature.library

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.res.stringResource
import io.github.fotlab.fotlab.R
import io.github.fotlab.fotlab.filebrowser.RecycleBinScreen
import io.github.fotlab.fotlab.filebrowser.RecycleBinSource
import io.github.fotlab.fotlab.filebrowser.RecycleBinText

/**
 * The Library's recycle bin.
 *
 * The bin itself — two-level batch navigation, isolated selection, confirmation dialogs, fun bar —
 * is [RecycleBinScreen] in the shared `filebrowser` package, so Library and Gallery show the same
 * screen and cannot drift apart. What is left here is the Library's own half: which core the data
 * comes from, how a preview is opened (through [LibraryCore]'s viewer session, viewer-as-screen),
 * and the two empty-state strings (`FOTLAB-DATABS-000002`).
 */
@Composable
fun LibraryRecycleScreen(
    onOpenDrawer: () -> Unit,
    onCycleLayout: () -> Unit,
    // Suspending, so the sync icon can await this sweep and stop its rotation on it (R11).
    onRefresh: suspend () -> Unit,
    onOpenViewer: () -> Unit,
) {
    // The flows must be the same instances across recompositions, so the source is built once; a
    // changing callback is read through rememberUpdatedState instead of rebuilding it.
    val opener by rememberUpdatedState(onOpenViewer)
    val source = remember {
        RecycleBinSource(
            batches = LibraryCore.deletedBatchTimes(),
            batchNodeIds = { time -> LibraryCore.recycleBatchNodeIds(time) },
            batchNodes = { time -> LibraryCore.recycleBatchNodes(time) },
            batchRelations = { time -> LibraryCore.recycleBatchRelations(time) },
            layout = LibraryCore.layoutMode,
            restore = { ids -> LibraryCore.restoreFromBin(ids) },
            deleteForever = { ids -> LibraryCore.deleteForever(ids) },
            openMedia = { items, startId ->
                // Hand the session to the core, then open the viewer destination.
                LibraryCore.setViewerSession(items, startId)
                opener()
            },
        )
    }

    RecycleBinScreen(
        source = source,
        text = RecycleBinText(
            emptyBin = stringResource(id = R.string.library_recycle_bin_empty),
            emptyDirectory = stringResource(id = R.string.library_empty_directory),
        ),
        onOpenDrawer = onOpenDrawer,
        onCycleLayout = onCycleLayout,
        onRefresh = onRefresh,
    )
}