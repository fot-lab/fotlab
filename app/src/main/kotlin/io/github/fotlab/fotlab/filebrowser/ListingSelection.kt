package io.github.fotlab.fotlab.filebrowser

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The selection that drives a listing fun bar (`FOTLAB-UIXDES-000004` R2/R3).
 *
 * **Process-scoped**: each screen owns exactly one instance for as long as the process lives. It is
 * never persisted and never written to saved instance state, so every process starts with an empty
 * selection and nothing is restored behind the app's back (R3, C6).
 *
 * It holds **node identities** (`fs_node_id`), never node copies, so a node whose properties change
 * while selected stays the same selection (C7).
 *
 * It lives in `filebrowser` because the library and the gallery each keep their own instance of the
 * same store — before the move the gallery imported it from `feature.library` and its type name said
 * so. "One instance per screen" is the contract, so the class stays constructible per feature; only
 * the definition is shared.
 */
class ListingSelection internal constructor() {

    private val mutableIds = MutableStateFlow<Set<Long>>(emptySet())

    /** Currently selected node ids. The UI observes this to render the fun bar. */
    val selected: StateFlow<Set<Long>> = mutableIds.asStateFlow()

    val size: Int get() = mutableIds.value.size

    fun isEmpty(): Boolean = mutableIds.value.isEmpty()

    operator fun contains(nodeId: Long): Boolean = nodeId in mutableIds.value

    /** Add the node when absent, remove it when present. */
    fun toggle(nodeId: Long) {
        val current = mutableIds.value
        mutableIds.value = if (nodeId in current) current - nodeId else current + nodeId
    }

    /** Select the node without removing it; no-op when already present. */
    fun select(nodeId: Long) {
        val current = mutableIds.value
        if (nodeId !in current) mutableIds.value = current + nodeId
    }

    /** Select every node of the given directory listing, leaving other selections alone. */
    fun selectAll(candidates: Collection<Long>) {
        mutableIds.value = mutableIds.value + candidates
    }

    /** Swap selected and unselected within the given directory listing. */
    fun invert(candidates: Collection<Long>) {
        val before = mutableIds.value
        mutableIds.value =
            (candidates.filterNot { it in before } + before.filterNot { it in candidates }).toSet()
    }

    fun clear() {
        mutableIds.value = emptySet()
    }
}