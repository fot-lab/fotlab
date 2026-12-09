package io.github.fotlab.fotlab.filebrowser

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The browsing window of **one** surface: where the list is, and which page the viewer was on.
 *
 * One instance per surface, created by that surface's own core (`CameraListingState`,
 * `LibraryListingState`, …). The shared package hands out the type only — no `object`, no static
 * cache, no singleton — because a shared window would let one surface's "exit viewer" scroll
 * another surface to a wrong place, intermittently and only on a device.
 *
 * Everything here is identity-based: [anchor] and [viewedId] carry ids, never indices. The single
 * conversion to an index happens inside `ListingPane` via [resolveCursor].
 */
class ListingWindow {

    private val anchorState = MutableStateFlow<Cursor?>(null)

    /** First visible item of the list, as reported on scroll idle. `null` = nothing to restore. */
    val anchor: StateFlow<Cursor?> = anchorState.asStateFlow()

    private val viewedIdState = MutableStateFlow<Long?>(null)

    /** The item the viewer is currently showing. Never an index, never a page number. */
    val viewedId: StateFlow<Long?> = viewedIdState.asStateFlow()

    private val pendingScrollState = MutableStateFlow<ScrollTarget?>(null)

    /** A scroll request waiting to be consumed once by the pane. */
    val pendingScroll: StateFlow<ScrollTarget?> = pendingScrollState.asStateFlow()

    /** Record the list's first visible item (called on scroll idle, throttled by the pane). */
    fun report(anchor: Cursor) {
        anchorState.value = anchor
    }

    /** Record the viewer's current page. */
    fun onPageViewed(id: Long) {
        viewedIdState.value = id
    }

    /** Ask the pane to move to [target] once; the pane clears it with [consumeScroll]. */
    fun requestScrollTo(target: ScrollTarget) {
        pendingScrollState.value = target
    }

    /** Clear the pending request after the pane has applied it. */
    fun consumeScroll() {
        pendingScrollState.value = null
    }

    /** Drop everything — used when the directory/storage changes, so a stale cursor cannot fire. */
    fun reset() {
        anchorState.value = null
        viewedIdState.value = null
        pendingScrollState.value = null
    }
}