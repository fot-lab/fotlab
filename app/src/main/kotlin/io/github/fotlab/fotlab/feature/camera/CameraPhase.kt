package io.github.fotlab.fotlab.feature.camera

import io.github.fotlab.fotlab.filebrowser.ListingPhase

/**
 * The camera's two extra states, as peers of the shared `Browse` / `Select`.
 *
 * They are defined here rather than in `filebrowser` because they are camera facts: a link that is
 * not up, and the transfer queue. The shared layer only knows the two states every listing surface
 * has, so nothing there needs a `when` over the camera's states — the fun bar is assembled from
 * "current state → bar model" at this screen, which is what lets the camera grow a fifth state
 * without touching shared code.
 *
 * A nested holder, not a type hierarchy: the phases are markers (see [ListingPhase]) and the camera
 * wants them addressable as `CameraPhase.Queue`, next to nothing else.
 */
object CameraPhase {

    /** No link: nothing can be listed, nothing can be acted on. The camera starts here. */
    object Offline : ListingPhase

    /** The transfer queue is on screen. Transfers may be running while the link is down. */
    object Queue : ListingPhase
}