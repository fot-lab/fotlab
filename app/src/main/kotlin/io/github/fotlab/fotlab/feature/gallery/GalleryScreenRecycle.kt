package io.github.fotlab.fotlab.feature.gallery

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
 * The Gallery's recycle bin.
 *
 * The bin itself — two-level batch navigation, isolated selection, confirmation dialogs, fun bar —
 * is [RecycleBinScreen] in the shared `filebrowser` package, so Gallery and Library show the same
 * screen and cannot drift apart. What is left here is the Gallery's own half: which core the data
 * comes from, how a preview is opened (through [GalleryCore]'s viewer session), and the two
 * empty-state strings (`FOTLAB-DATABS-000002`).
 */
@Composable
fun GalleryRecycleScreen(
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
            batches = GalleryCore.deletedBatchTimes(),
            batchNodeIds = { time -> GalleryCore.recycleBatchNodeIds(time) },
            batchNodes = { time -> GalleryCore.recycleBatchNodes(time) },
            batchRelations = { time -> GalleryCore.recycleBatchRelations(time) },
            layout = GalleryCore.layoutMode,
            restore = { ids -> GalleryCore.restoreFromBin(ids) },
            deleteForever = { ids -> GalleryCore.deleteForever(ids) },
            openMedia = { items, startId ->
                GalleryCore.setViewerSession(items, startId)
                opener()
            },
        )
    }

    RecycleBinScreen(
        source = source,
        text = RecycleBinText(
            emptyBin = stringResource(id = R.string.gallery_recycle_bin_empty),
            emptyDirectory = stringResource(id = R.string.gallery_empty_directory),
        ),
        onOpenDrawer = onOpenDrawer,
        onCycleLayout = onCycleLayout,
        onRefresh = onRefresh,
    )
}