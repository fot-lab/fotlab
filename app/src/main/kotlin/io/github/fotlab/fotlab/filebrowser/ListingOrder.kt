package io.github.fotlab.fotlab.filebrowser

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The ordered id sequence of one surface — "which items, in which order".
 *
 * The window is always "slice `[i, i+n)` of this sequence", so sorting never touches the window
 * mechanism: it replaces the sequence and the window keeps following the same ids. That is what
 * decouples ordering from everything else, and why a sort does not need to re-enumerate a camera
 * directory.
 *
 * Two entry points, because the two kinds of enumeration differ:
 *
 * - [replace] — first load, directory/storage change, or a finished sort. The new sequence is built
 *   whole, then swapped in one emit, so nothing re-sorts under the user's finger.
 * - [append] — a device enumeration that arrives in batches (PTP `GetObjectHandles` pages). Batches
 *   coalesce into one emit per call; per-handle emits would re-derive the window on every handle and
 *   make the list twitch while it fills.
 *
 * `LongArray` rather than `List<Long>`: 100k ids is 800 KB unboxed, and the sequence is rebuilt
 * wholesale, so there is nothing to gain from a list's object identity.
 */
class ListingOrder {

    private val idsState = MutableStateFlow(LongArray(0))

    /** Current ordered sequence; the window's only input. */
    val ids: StateFlow<LongArray> = idsState.asStateFlow()

    private val revisionState = MutableStateFlow(0L)

    /** Bumped on every change. Diagnostic only — resolution is by id, so nothing gates on this. */
    val revision: StateFlow<Long> = revisionState.asStateFlow()

    /** Current snapshot, for callers that need the array outside a composition. */
    fun currentIds(): LongArray = idsState.value

    /** Swap the whole sequence in. */
    fun replace(newIds: LongArray) {
        idsState.value = newIds.copyOf()
        revisionState.value += 1
    }

    /** Append a batch at the tail. Items already present are skipped (a re-enumerated page). */
    fun append(batch: LongArray) {
        if (batch.isEmpty()) return
        val current = idsState.value
        if (current.isEmpty()) {
            idsState.value = batch.copyOf()
            revisionState.value += 1
            return
        }
        val seen = HashSet<Long>(current.size * 2)
        for (id in current) seen.add(id)
        val fresh = ArrayList<Long>(batch.size)
        for (id in batch) if (seen.add(id)) fresh.add(id)
        if (fresh.isEmpty()) return
        val merged = LongArray(current.size + fresh.size)
        current.copyInto(merged, 0)
        for (i in fresh.indices) merged[current.size + i] = fresh[i]
        idsState.value = merged
        revisionState.value += 1
    }

    /** Clear the sequence (empty directory, disconnect, storage switch). */
    fun clear() {
        idsState.value = LongArray(0)
        revisionState.value += 1
    }

    /** Position of [id] in the current sequence, or -1. The one place an index is derived. */
    fun indexOf(id: Long): Int = idsState.value.indexOf(id)
}