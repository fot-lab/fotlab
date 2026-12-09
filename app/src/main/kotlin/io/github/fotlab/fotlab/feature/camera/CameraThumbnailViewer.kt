package io.github.fotlab.fotlab.feature.camera

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.fotlab.fotlab.R
import io.github.fotlab.fotlab.feature.camera.model.PtpObject
import io.github.fotlab.fotlab.filebrowser.NeighbourPrefetchEffect

/**
 * Full-screen viewer over the camera's own thumbnails.
 *
 * **Deliberately not a full-resolution viewer.** The device's 160×120 thumbnail is scaled up: it is
 * the one image every model can produce with a single command, it costs ~19 KB instead of a
 * multi-megabyte transfer over Wi-Fi, and it needs no extra PTP method (no `GetObject` on the
 * whole file, no partial reads). The point of this viewer is "which frame is this, and where is it
 * among its neighbours?" — not pixel inspection.
 *
 * **It shares the grid's cache, and therefore usually fetches nothing.** The picture a tile already
 * shows is the picture this opens on: [CameraThumbnails] is keyed by handle and owned by neither
 * composable, so tapping a loaded tile paints in the same frame. The round trip only happens for a
 * page whose thumbnail is not in hand yet, and the page says so while it waits instead of showing
 * the file name as if that were the content.
 *
 * Paging rules, which are the reason this is a separate composable rather than an overlay:
 *
 * - **Only the page being looked at is composed.** The pager keeps no neighbour pages composed
 *   (`beyondViewportPageCount = 0`), so a swipe composes exactly one page.
 * - **Both neighbours are warmed** after the current page resolves, through the same shared
 *   prefetch policy library and gallery use; a warmed page is not fetched again, and an evicted one
 *   is not chased. Warming writes into the shared cache, so those frames are also warm in the grid
 *   when the viewer closes.
 * - **Handles, not indices.** The start is a handle; if it is not in [media] the viewer does not
 *   open at all rather than opening a wrong frame.
 * - **The exit reports the handle that was on screen**, so the list can put the user back on the
 *   frame they were looking at. Reporting is the caller's job ([onDismiss]).
 */
@Composable
fun CameraThumbnailViewer(
    media: List<PtpObject>,
    startId: Long,
    onDismiss: (lastViewedId: Long) -> Unit,
    /** Reports the page on screen, so the list knows where the user is while the viewer is open. */
    onPageViewed: (Long) -> Unit = {},
) {
    val startIndex = remember(media, startId) { media.indexOfFirst { it.handle == startId } }
    if (startIndex < 0) {
        // The frame is gone (deleted, or a stale handle): close instead of showing another image.
        LaunchedEffect(startId) { onDismiss(media.firstOrNull()?.handle ?: startId) }
        return
    }

    val pagerState = rememberPagerState(initialPage = startIndex, pageCount = { media.size })

    // Current page first, then its two neighbours, through the same policy library and gallery use —
    // only the fetch differs (a PTP thumbnail here, a Coil request there).
    NeighbourPrefetchEffect(
        currentIndex = pagerState.currentPage,
        count = media.size,
        isReady = { index ->
            val handle = media.getOrNull(index)?.handle
            handle == null || CameraThumbnails.peek(handle) != null || CameraThumbnails.hasFailed(handle)
        },
        prefetch = { index ->
            media.getOrNull(index)
                ?.takeIf { it.hasThumbnail }
                ?.let { CameraThumbnails.load(it.handle) }
        },
    )

    // The list is told which page is on screen, so it can restore this position on exit.
    LaunchedEffect(pagerState.currentPage, media) {
        media.getOrNull(pagerState.currentPage)?.let { onPageViewed(it.handle) }
    }

    var closing by remember { mutableStateOf(false) }

    Dialog(
        onDismissRequest = {
            if (!closing) {
                closing = true
                onDismiss(media.getOrNull(pagerState.currentPage)?.handle ?: startId)
            }
        },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black),
        ) {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize(),
                // Only the page on screen is composed: swiping composes one page, never a window.
                beyondViewportPageCount = 0,
                key = { index -> media.getOrNull(index)?.handle ?: index.toLong() },
            ) { page ->
                val item = media.getOrNull(page)
                if (item != null) {
                    ViewerPage(item = item, modifier = Modifier.fillMaxSize())
                }
            }

            Text(
                text = "${pagerState.currentPage + 1} / ${media.size}",
                color = Color.White,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(24.dp),
            )
        }
    }
}

/**
 * One page: the frame's thumbnail, or an honest statement that there is none.
 *
 * Three states, and they are deliberately distinguishable — a missing picture used to be rendered
 * as the file name, which reads as "this is the photo" instead of "the photo is not here yet".
 */
@Composable
private fun ViewerPage(item: PtpObject, modifier: Modifier = Modifier) {
    var bitmap by remember(item.handle) { mutableStateOf(CameraThumbnails.peek(item.handle)) }
    var unavailable by remember(item.handle) {
        mutableStateOf(!item.hasThumbnail || CameraThumbnails.hasFailed(item.handle))
    }
    LaunchedEffect(item.handle, item.hasThumbnail) {
        if (bitmap != null || unavailable) return@LaunchedEffect
        val loaded = CameraThumbnails.load(item.handle)
        bitmap = loaded
        unavailable = loaded == null
    }

    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        val shown = bitmap
        when {
            shown != null -> Image(
                bitmap = shown,
                contentDescription = null,
                // Fit, not Crop: an enlarged 160×120 thumbnail is small, and cropping it would hide
                // the edges of the frame the user is trying to recognise.
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )

            unavailable -> Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(24.dp),
            ) {
                Text(
                    text = item.name,
                    color = Color.White,
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = stringResource(id = R.string.camera_viewer_no_thumbnail),
                    color = Color.White.copy(alpha = 0.7f),
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            else -> Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.padding(24.dp),
            ) {
                CircularProgressIndicator(
                    color = Color.White,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(32.dp),
                )
                Text(
                    text = item.name,
                    color = Color.White.copy(alpha = 0.85f),
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}