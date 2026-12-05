package io.github.fotlab.fotlab.feature.library

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.github.fotlab.fotlab.R
import io.github.fotlab.fotlab.ui.SpinningSyncIcon

/**
 * The Library / Recycle Bin fun-bar sync button (`FOTLAB-UIXDES-000004` R10, R11).
 *
 * Both bars fire the same `LibraryCore.refresh()` and carry the same glyph, so the name stays
 * here for the two existing call sites. The bounded, counter-clockwise spin itself lives in
 * [SpinningSyncIcon] together with the camera's refresh button: direction, timing, the one-minute
 * animation ceiling and the re-entrancy guard are defined once and cannot drift between modules.
 *
 * State is per-composable. The two bars are never on screen at the same time (the drawer switches
 * between them), so each bar owns its own sweep; switching views mid-sweep drops the animation
 * along with the bar that owned it. The ceiling stops only the animation, never the reconcile.
 */
@Composable
internal fun SweepSyncIcon(onSweep: suspend () -> Unit) {
    SpinningSyncIcon(
        onRefresh = onSweep,
        contentDescription = stringResource(id = R.string.library_cd_sync),
    )
}
