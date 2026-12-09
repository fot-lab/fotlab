package io.github.fotlab.fotlab.filebrowser

/** What a listed entry is, as far as the shared pane's chrome is concerned. */
enum class ListingKind {
    /** A directory: a tap enters it, it is never opened in the viewer. */
    Folder,

    /** A previewable media object: a tap opens the viewer. */
    Media,

    /** A plain file with no previewer (still selectable, no viewer). */
    File,

    /**
     * A row whose metadata/thumbnail has not arrived yet. It **already has a real id** — the
     * enumeration produced it — and stays non-interactive until it is filled in.
     */
    Pending,
}

/**
 * One row or tile in a listing surface.
 *
 * [id] is the entity's identity and the only thing position/selection state ever stores: the PTP
 * object handle for the camera (DLNA object ids are normalised to the same `Long` space upstream),
 * the `fs_node` primary key for library/gallery. **It is never synthesised** — a [ListingKind.Pending]
 * placeholder carries the id the enumeration already returned, because a made-up id would poison
 * the cursor, the order layer and the selection set at once.
 *
 * [payload] is the surface's own object (a `FsNodeObject`, a camera object row, …); the shared pane
 * never reads it.
 */
data class ListingItem<T>(
    val id: Long,
    val name: String,
    val subtitle: String? = null,
    val kind: ListingKind = ListingKind.File,
    val selectable: Boolean = true,
    val payload: T,
) {
    /**
     * Identity for `LazyGrid`/`LazyColumn` reuse. Derived from [id] so it is stable across
     * relayouts; it is **never** stored in position state (only ids are).
     */
    val key: String get() = id.toString()

    /** Whether a long press may enter the selection state from this row. */
    val longPressable: Boolean get() = selectable && kind != ListingKind.Pending

    /** Whether a tap may open something (folder or viewer). */
    val openable: Boolean get() = kind == ListingKind.Folder || kind == ListingKind.Media
}