package io.github.fotlab.fotlab.filebrowser

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Phase + layout + selection for one listing surface.
 *
 * This is an **inheritable base**, not a shared instance: each surface's core creates its own
 * subclass and adds its own fields (window, directory stack, storage). The base holds only what is
 * genuinely identical across surfaces, and it holds **no position state** — that lives in the
 * surface's own `ListingWindow`, one per surface.
 *
 * The base knows two phases, [Browse] and [Select]; a surface with more (the camera's `Offline` and
 * `Queue`) drives them through [enter] and owns their fun bar tables. No `when` over phases exists
 * here, so adding a phase never edits this file.
 *
 * Selection follows the shared rules: a long press enters [Select] and picks the row; a tap in
 * [Select] toggles; the close action leaves [Select] and clears; **clearing the last selection does
 * not leave** the state — only the explicit exit does.
 */
open class ListingState(initialLayout: ListingLayout = ListingLayout.DEFAULT) {

    private val phaseState = MutableStateFlow<ListingPhase>(Browse)

    /** Current phase; starts at [Browse]. A surface that can be disconnected calls [enter] early. */
    val phase: StateFlow<ListingPhase> = phaseState.asStateFlow()

    private val layoutState = MutableStateFlow(initialLayout)

    /** Current display mode. */
    val layout: StateFlow<ListingLayout> = layoutState.asStateFlow()

    private val selectedState = MutableStateFlow<Set<Long>>(emptySet())

    /** Selected ids. Identity, never positions. */
    val selected: StateFlow<Set<Long>> = selectedState.asStateFlow()

    /**
     * Called after every layout change so the owner can persist it. The owner supplies the write
     * (suspend DataStore edit inside its own scope); the base never touches storage itself.
     */
    var onLayoutPersisted: ((ListingLayout) -> Unit)? = null

    /** Move to an arbitrary phase (a surface's own states included). Clears selection when leaving [Select]. */
    fun enter(phase: ListingPhase) {
        val leavingSelect = phaseState.value === Select && phase !== Select
        phaseState.value = phase
        if (leavingSelect) selectedState.value = emptySet()
    }

    /** Whether the current phase is [Select]. */
    fun isSelecting(): Boolean = phaseState.value === Select

    /** Long press: enter [Select] and pick [item]. A second long press just adds to the selection. */
    fun onLongPress(item: ListingItem<*>) {
        if (!item.longPressable) return
        if (phaseState.value !== Select) phaseState.value = Select
        selectedState.value = selectedState.value + item.id
    }

    /** Tap while selecting: toggle one row. Never changes the phase (an empty selection stays). */
    fun toggle(id: Long) {
        if (phaseState.value !== Select) return
        val current = selectedState.value
        selectedState.value = if (id in current) current - id else current + id
    }

    /** Select every id in [ids] (the visible/known set the surface passes in). Enters [Select]. */
    fun selectAll(ids: Collection<Long>) {
        phaseState.value = Select
        selectedState.value = ids.toSet()
    }

    /** Invert the selection over [ids]. Enters [Select]. */
    fun invert(ids: Collection<Long>) {
        phaseState.value = Select
        val current = selectedState.value
        selectedState.value = ids.filterNot { it in current }.toSet()
    }

    /** Clear the selection but stay in [Select] (shared rule: emptying does not leave the mode). */
    fun clearSelection() {
        selectedState.value = emptySet()
    }

    /**
     * Replace the selection wholesale, for a surface that computed the set itself ("the rows in this
     * batch", "the rows matching this filter"). Identity only — the set is ids, so nothing here can
     * be positional.
     */
    fun replaceSelection(ids: Collection<Long>) {
        selectedState.value = ids.toSet()
    }

    /** Leave [Select] and clear. */
    fun exitSelection() {
        selectedState.value = emptySet()
        if (phaseState.value === Select) phaseState.value = Browse
    }

    /** Advance the layout cycle and report it for persistence. */
    fun cycleLayout() {
        val next = layoutState.value.next()
        layoutState.value = next
        onLayoutPersisted?.invoke(next)
    }

    /** Apply a stored layout (read once at construction by the owner, or later). */
    fun restoreLayout(layout: ListingLayout) {
        layoutState.value = layout
    }

    /** Drop the selection without touching the phase (directory change keeps the user in Browse). */
    fun dropSelection() {
        selectedState.value = emptySet()
    }
}