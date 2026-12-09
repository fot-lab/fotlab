package io.github.fotlab.fotlab.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.floor

/**
 * The shared sync / refresh button: the bounded busy-indicator animation used by every fun bar
 * that refreshes a listing (Library / Gallery / Recycle Bin through `filebrowser.ListingSyncIcon`,
 * Camera through `CameraChrome` directly).
 *
 * Keeping the animation here means the direction, timing, ceiling and re-entrancy rule exist in
 * exactly one place; the two modules only supply their own content description and `enabled`
 * state. The state is per-composable, so two bars on screen at different times still own
 * independent sweeps.
 *
 * **Direction is counter-clockwise.** Compose's positive `rotationZ` is clockwise, so the angle
 * runs `0 → -360` and the settle target is the next whole turn *downward*. Reversing only the
 * drawing sign would leave the stored angle meaning the opposite of what it renders; making the
 * animated value itself negative keeps the state honest.
 *
 * **The spin is a visible re-entrancy guard, not a progress report.** One full turn per second
 * reads as a spinner. A press while a spin is up is ignored rather than queued: a second refresh
 * would race the first for the same rows and make the stop time meaningless. That is also why
 * `busy` blocks the press: work already in flight owns the button.
 *
 * **The one-minute ceiling bounds the animation, never the work.** The timeout only clears
 * `spinning`; it deliberately does not wrap `onRefresh` in `withTimeout`, which would cancel a
 * reconcile half-applied. Whichever comes first — the refresh returning or the ceiling — stops
 * the icon. A stop mid-turn eases forward in the same (counter-clockwise) direction to the next
 * whole turn and then resets upright, so the glyph never freezes at a random tilt.
 */
@Composable
fun SpinningSyncIcon(
    onRefresh: suspend () -> Unit,
    contentDescription: String,
    enabled: Boolean = true,
    busy: Boolean = false,
    modifier: Modifier = Modifier,
) {
    var spinning by remember { mutableStateOf(false) }
    // `Animatable`, not `rememberInfiniteTransition`: an infinite transition has no natural stop
    // and can only be muted by ignoring its value, which freezes the angle wherever it landed.
    val rotation = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    // `busy` lets the owner keep the glyph turning for work that outlives the call. A caller whose
    // refresh starts a background stream and returns has nothing left to await, so without this the
    // spin would stop the moment the request was issued.
    val active = spinning || busy

    // Keyed on the combined flag: either source starts the loop; both clearing cancels it mid-turn
    // and hands over to the settle branch below.
    LaunchedEffect(active) {
        if (active) {
            while (true) {
                // Re-anchor every turn so a long refresh cannot accumulate float error.
                rotation.snapTo(0f)
                rotation.animateTo(
                    targetValue = -360f,
                    animationSpec = tween(durationMillis = 1_000, easing = LinearEasing),
                )
            }
        } else {
            // Continue downward to the next whole turn, then render `% 360f` as upright. `floor`
            // (not `ceil`) is the counterpart of the negative spin direction.
            val nextWholeTurn = floor(rotation.value / 360f) * 360f
            val remaining = nextWholeTurn - rotation.value
            if (remaining < 0f) {
                rotation.animateTo(
                    targetValue = nextWholeTurn,
                    animationSpec = tween(
                        durationMillis = (abs(remaining) / 360f * 1_000f).toInt().coerceAtLeast(1),
                        easing = LinearEasing,
                    ),
                )
            }
            rotation.snapTo(0f)
        }
    }

    IconButton(
        onClick = {
            if (spinning || busy || !enabled) return@IconButton
            spinning = true
            scope.launch {
                try {
                    onRefresh()
                } finally {
                    // Reached on success and on throw; clearing an already-false flag (the ceiling
                    // got there first) is a harmless no-op.
                    spinning = false
                }
            }
            // The ceiling, deliberately not wrapping `onRefresh` — see the KDoc above.
            scope.launch {
                delay(SPIN_CEILING_MS)
                spinning = false
            }
        },
        enabled = enabled,
        modifier = modifier,
    ) {
        Icon(
            imageVector = Icons.Filled.Sync,
            contentDescription = contentDescription,
            modifier = Modifier.graphicsLayer { rotationZ = rotation.value % 360f },
        )
    }
}

/** Longest the icon spins, in milliseconds — one minute (`FOTLAB-UIXDES-000004` R11/C12). */
private const val SPIN_CEILING_MS = 60_000L
