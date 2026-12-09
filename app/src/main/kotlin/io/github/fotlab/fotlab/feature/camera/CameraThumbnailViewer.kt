package io.github.fotlab.fotlab.feature.camera

import android.graphics.BitmapFactory
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.Image
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.fotlab.fotlab.feature.camera.model.PtpObject
import io.github.fotlab.fotlab.filebrowser.NeighbourPrefetchEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Full-screen viewer over the camera's own thumbnails.
 *
 * **Deliberately not a full-resolution viewer.** The device's 160×120 thumbnail is scaled up: it is
 * the one image every model can produce with a single command, it costs ~19 KB instead of a
 * multi-megabyte transfer over Wi-Fi, and it needs no extra PTP method (no `GetObject` on the
 * whole file, no partial reads). The point of this viewer is "which frame is this, and where is it
 * among its neighbours?" — not pixel inspection.
 *
 * Paging rules, which are the reason this is a separate composable rather than an overlay:
 *
 * - **Only the page being looked at is fetched.** The pager keeps no neighbour pages composed
 *   (`beyondViewportPageCount = 0`), so a swipe composes exactly one page.
 * - **Both neighbours are prefetched** after the current page resolves, so a swipe does not stall.
 *   A prefetched page is not fetched again (the map is checked first); pages that are pushed out of
 *   the window are simply dropped — the rule is "fetch on demand", never "keep the window filled".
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
    // Fetched thumbnails of this viewing session, keyed by handle. Bounded by use, not by policy:
    // only pages that were actually shown or prefetched are in here.
    val images = remember { mutableStateMapOf<Long, ImageBitmap>() }
    val failures = remember { mutableStateMapOf<Long, Boolean>() }

    suspend fun ensure(handle: Long) {
        if (images.containsKey(handle) || failures.containsKey(handle)) return
        val bytes = runCatching { CameraCore.thumbnail(handle) }.getOrNull()
        if (bytes == null) {
            failures[handle] = true
            return
        }
        val decoded = withContext(Dispatchers.Default) {
            runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
        }
        if (decoded != null) images[handle] = decoded.asImageBitmap() else failures[handle] = true
    }

    // Current page first, then its two neighbours, through the same policy library and gallery use —
    // only the fetch differs (a PTP thumbnail here, a Coil request there).
    NeighbourPrefetchEffect(
        currentIndex = pagerState.currentPage,
        count = media.size,
        isReady = { index ->
            val handle = media.getOrNull(index)?.handle
            handle != null && (images.containsKey(handle) || failures.containsKey(handle))
        },
        prefetch = { index -> media.getOrNull(index)?.let { ensure(it.handle) } },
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
                val bitmap = item?.let { images[it.handle] }
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    when {
                        bitmap != null -> Image(
                            bitmap = bitmap,
                            contentDescription = null,
                            // Fit, not Crop: an enlarged 160×120 thumbnail is small, and cropping it
                            // would hide the edges of the frame the user is trying to recognise.
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize(),
                        )
                        item == null -> Unit
                        failures.containsKey(item.handle) -> Text(
                            text = item.name,
                            color = Color.White,
                            modifier = Modifier.padding(24.dp),
                        )
                        else -> Text(
                            text = item.name,
                            color = Color.White,
                            modifier = Modifier.padding(24.dp),
                        )
                    }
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