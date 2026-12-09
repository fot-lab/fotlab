package io.github.fotlab.fotlab.filebrowser

/**
 * Where the user is inside a listing: **which item**, plus the pixel offset inside that item.
 *
 * There is deliberately no index field. An index is a coordinate in one particular ordering of one
 * particular sequence; the moment the sequence changes (re-sort, insert, delete, filter, different
 * directory, a different sequence altogether) the same index silently addresses a different item.
 * Keeping it out of the type means callers cannot choose to trust it — the choice that produced the
 * whole class of bugs this model replaced.
 */
data class Cursor(val id: Long, val offsetPx: Int = 0)

/**
 * A one-shot request to move the pane to [cursor]. [neighbours] are the ids that were adjacent to
 * the cursor when the request was made (nearest first), used only if [cursor]'s item no longer
 * exists — e.g. it was deleted while the viewer was open.
 */
data class ScrollTarget(
    val cursor: Cursor,
    val neighbours: List<Long> = emptyList(),
)

/**
 * The **only** place a sequence index is produced. Returns `(index, offsetPx)`, or `null` when
 * nothing should be scrolled.
 *
 * Resolution is three steps, all by identity:
 *
 * 1. the cursor's own [Cursor.id] is present → that index, with its saved offset;
 * 2. otherwise walk [neighbours] in order → first id still present, offset dropped (the item is a
 *    different one, so a pixel offset measured inside the old item means nothing);
 * 3. otherwise the first row — and if the sequence is empty, `null`: an empty directory has no
 *    position, it is not "index 0".
 */
fun resolveCursor(
    ids: LongArray,
    cursor: Cursor?,
    neighbours: List<Long> = emptyList(),
): Pair<Int, Int>? {
    if (cursor == null || ids.isEmpty()) return null
    val exact = ids.indexOf(cursor.id)
    if (exact >= 0) return exact to cursor.offsetPx
    for (id in neighbours) {
        val hit = ids.indexOf(id)
        // A different item: keep its top edge, not the old item's inner offset.
        if (hit >= 0) return hit to 0
    }
    return 0 to 0
}

/** Convenience overload for a [ScrollTarget]; same rules. */
fun resolveScrollTarget(ids: LongArray, target: ScrollTarget?): Pair<Int, Int>? =
    resolveCursor(ids, target?.cursor, target?.neighbours.orEmpty())