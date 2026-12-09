package io.github.fotlab.fotlab.filebrowser

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect

/**
 * Prefetching the pages around the one being looked at — the same behaviour on every surface, with
 * a different backend behind it.
 *
 * The rule is the same for the camera and for the local library: **the viewer composes only the page
 * on screen, and warms exactly its two neighbours.** It never fills a window, and it never re-asks
 * for something already in hand. What differs is only what "fetch" means:
 *
 * - camera: `CameraCore.thumbnail(handle)` over PTP/IP — a 160×120 command, ~19 KB;
 * - library/gallery: a Coil request for the node's `content://` URI, which lands in the same caches
 *   the viewer's `AsyncImage` reads from, so the neighbour is already decoded when the user swipes.
 *
 * Putting the *policy* here and the *fetch* in the caller is what keeps the three screens from
 * drifting one at a time: the day the prefetch radius changes, it changes once.
 */
@Composable
fun NeighbourPrefetchEffect(
    /** Page on screen. */
    currentIndex: Int,
    /** Page count; guards the ends so a prefetch never asks for a page that is not there. */
    count: Int,
    /** Backend-specific "already have it" test; returning true skips the fetch. */
    isReady: (Int) -> Boolean = { false },
    /** Backend-specific fetch. Called for the current page first, then its neighbours. */
    prefetch: suspend (Int) -> Unit,
) {
    LaunchedEffect(currentIndex, count) {
        if (currentIndex !in 0 until count) return@LaunchedEffect
        // Current page first: if this cancels (user swiped away), the neighbours were not queued
        // ahead of the thing the user is actually looking at.
        if (!isReady(currentIndex)) prefetch(currentIndex)
        // Order matters: forwards is the common direction, backwards is nearly always warm already
        // (it was the "next" page one step ago).
        (currentIndex + 1).takeIf { it < count }?.let { next ->
            if (!isReady(next)) prefetch(next)
        }
        (currentIndex - 1).takeIf { it >= 0 }?.let { previous ->
            if (!isReady(previous)) prefetch(previous)
        }
    }
}

/**
 * The ids around [id] within [ids], closest first — what a `ScrollTarget` carries so the pane can
 * still land somewhere sensible when the id itself is gone.
 *
 * Radius 2 by default: the item, then its immediate neighbours on both sides, which is what covers
 * "the anchored row was deleted" without turning the fallback into a scan.
 */
fun neighbourIds(ids: LongArray, id: Long, radius: Int = 2): List<Long> {
    val index = ids.indexOf(id)
    if (index < 0) return emptyList()
    val result = ArrayList<Long>(radius * 2)
    for (step in 1..radius) {
        ids.getOrNull(index - step)?.let(result::add)
        ids.getOrNull(index + step)?.let(result::add)
    }
    return result
}