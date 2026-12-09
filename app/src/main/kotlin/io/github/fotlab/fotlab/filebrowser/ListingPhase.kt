package io.github.fotlab.fotlab.filebrowser

/**
 * One state of a listing surface's flat state machine.
 *
 * The shared layer defines only the two states that all three surfaces have — [Browse] and
 * [Select]. A surface with more states defines them itself as additional peers (the camera's
 * `Offline` and `Queue` live in `feature.camera`), and the shared code never enumerates the
 * possibilities: the fun bar is assembled from "current state → bar model", so a new state adds a
 * new table at the call site and nothing here changes.
 *
 * This is a marker interface on purpose — no data, no behaviour. State lives in each surface's
 * own `ListingState` instance, never in the type.
 */
interface ListingPhase

/** Browsing: a tap opens (folder → enter, media → viewer), a long press enters [Select]. */
object Browse : ListingPhase

/** Multi-select: a tap toggles, the close action (or back) leaves. */
object Select : ListingPhase