package io.github.fotlab.fotlab.filebrowser

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch

/**
 * Turns a source that emits whole snapshots into a coalesced snapshot stream, one sink call per
 * window rather than one per emission.
 *
 * Extracted from the camera's original `listingJob` + `listingToken` + 80 ms merge: the point is
 * that a fast producer (a PTP page, a Room invalidation, a batch of handles) must not drive the
 * list's recomposition at its own rate. Cancelling is explicit and token-safe — a new launch
 * cancels the previous job, so a stale snapshot can never land after a newer one.
 *
 * The controller is per surface (created by that surface's core with its own scope); it holds no
 * state that two surfaces could share.
 */
class ListingStreamController(private val scope: CoroutineScope) {

    private val busyState = MutableStateFlow(false)

    /** Whether a source is currently being collected. Drives a progress/refresh affordance. */
    val busy: StateFlow<Boolean> = busyState.asStateFlow()

    private var job: Job? = null

    /**
     * Collect [source] and hand coalesced snapshots to [onSnapshot], at most one per [coalesceMs].
     *
     * @param coalesceMs merge window; 80 ms matches the camera's existing behaviour.
     */
    @OptIn(FlowPreview::class)
    fun <T> launch(source: Flow<List<T>>, coalesceMs: Long = 80, onSnapshot: (List<T>) -> Unit) {
        job?.cancel()
        busyState.value = true
        job = scope.launch {
            try {
                source.sample(coalesceMs).collect { onSnapshot(it) }
            } finally {
                busyState.value = false
            }
        }
    }

    /** Stop collecting. Safe to call when idle. */
    fun cancel() {
        job?.cancel()
        job = null
        busyState.value = false
    }
}