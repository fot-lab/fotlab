package io.github.fotlab.fotlab.feature.camera

import io.github.fotlab.fotlab.filebrowser.Browse
import io.github.fotlab.fotlab.filebrowser.ListingLayout
import io.github.fotlab.fotlab.filebrowser.ListingState
import io.github.fotlab.fotlab.filebrowser.ListingWindow

/**
 * The camera's listing state: phase + layout + selection, plus its own browsing window.
 *
 * The state machine is deliberately **flat** — one field, four values, no nesting:
 *
 * ```
 * Offline ⇄ Browse ⇄ Select
 *              ⇅
 *            Queue
 * ```
 *
 * `Select` is the shared one (a long press enters it, the close action or back leaves it), so the
 * camera cannot drift from library and gallery on how selection starts or ends. `Offline` and
 * `Queue` are the camera's own ([CameraPhase]) and are entered explicitly, never derived from a
 * combination of flags: that derivation is what used to make "empty selection" double as "not in
 * selection mode", and made the fun bar disagree with the list.
 *
 * Position lives in [window], which is this screen's alone.
 */
class CameraListingState(initialLayout: ListingLayout = ListingLayout.DEFAULT) :
    ListingState(initialLayout) {

    /** First visible row and viewer page, in ids. One per screen; never shared. */
    val window: ListingWindow = ListingWindow()

    /**
     * Follow the link. Losing it drops to [CameraPhase.Offline] (which clears any selection);
     * regaining it returns to [Browse] from Offline only — a live queue or an ongoing selection is
     * left where the user put it.
     */
    fun onConnection(connected: Boolean) {
        if (!connected) {
            enter(CameraPhase.Offline)
        } else if (phase.value === CameraPhase.Offline) {
            enter(Browse)
        }
    }

    /** The drawer's queue tab. */
    fun toQueue() {
        enter(CameraPhase.Queue)
    }

    /**
     * Leaving the queue: back to browsing when the link is up, otherwise to [CameraPhase.Offline] —
     * the queue is readable while disconnected, the camera's files are not.
     */
    fun leaveQueue(connected: Boolean) {
        enter(if (connected) Browse else CameraPhase.Offline)
    }

    /** Leaving a folder or the screen: never stay in [Select] across that boundary. */
    fun toBrowse() {
        enter(Browse)
    }
}