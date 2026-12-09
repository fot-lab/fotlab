package io.github.fotlab.fotlab.filebrowser

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.github.fotlab.fotlab.R
import io.github.fotlab.fotlab.ui.SpinningSyncIcon

/**
 * The sync button of a listing fun bar (`FOTLAB-UIXDES-000004` R10/R11).
 *
 * It is a thin naming layer over [SpinningSyncIcon]: the bounded, counter-clockwise spin —
 * direction, timing, the one-minute animation ceiling and the re-entrancy guard — lives there,
 * together with the camera's refresh button, so it is defined once and cannot drift between
 * modules. What this adds is the shared content description.
 *
 * It lives in `filebrowser` because the library and the gallery bars both use it; keeping it in
 * `feature.library` made the gallery import a library type (`FOTLAB-STRUCT-000002` R2).
 *
 * State is per-composable: only one bar is ever on screen, so each bar owns its own sweep, and
 * switching views mid-sweep drops the animation along with the bar that owned it. The ceiling stops
 * only the animation, never the reconcile.
 */
@Composable
fun ListingSyncIcon(onSweep: suspend () -> Unit) {
    SpinningSyncIcon(
        onRefresh = onSweep,
        contentDescription = stringResource(id = R.string.library_cd_sync),
    )
}