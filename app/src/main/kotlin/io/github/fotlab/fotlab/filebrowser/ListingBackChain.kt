package io.github.fotlab.fotlab.filebrowser

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable

/**
 * One back handler for the whole listing surface, instead of several competing ones.
 *
 * Compose registers `BackHandler`s in composition order and the most recently registered enabled one
 * wins, which makes "does back close the drawer, leave the folder, or exit selection?" depend on
 * which composable happened to be composed last — invisible in code review, wrong on a device.
 *
 * Here the caller states its steps in priority order and exactly one handler is installed: the first
 * step whose [ListingBackStep.enabled] is true. If no step applies, no handler is installed at all
 * and the system's default back runs (leaving the screen), which is what a surface at the bottom of
 * its own stack should do.
 *
 * The order is part of each screen's contract. The camera, for example:
 * `drawer open → close drawer  >  Select → exit selection  >  Queue → Browse  >  folder stack non-empty → pop`
 * — the drawer first because it covers the screen, then the mode that the drawer is not part of, then
 * the content stack. Library is the same minus the camera-only steps.
 */
@Composable
fun ListingBackChain(vararg steps: ListingBackStep) {
    val active = steps.firstOrNull { it.enabled }
    BackHandler(enabled = active != null) {
        active?.onBack?.invoke()
    }
}

/** One back step: whether it applies right now, and what it does when it does. */
data class ListingBackStep(
    val enabled: Boolean,
    val onBack: () -> Unit,
)