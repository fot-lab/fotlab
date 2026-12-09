package io.github.fotlab.fotlab.filebrowser

import androidx.datastore.preferences.core.intPreferencesKey

/**
 * Display mode shared by the three file-listing surfaces (camera / library / gallery).
 *
 * `List` is a single-column list **without** thumbnails; `Columns1`…`Columns4` are 1- to 4-column
 * grids. The ordinal order is exactly the cycle order of the layout key, so [next] is the next
 * entry modulo `entries.size`:
 *
 * ```
 * List → Columns1 → Columns2 → Columns3 → Columns4 → List
 * ```
 *
 * Only the column count is ever persisted (see [columns]); [fromColumns] resolves a stored value
 * back to a mode. A value outside this set falls back to [DEFAULT] (a 3-column grid), which is
 * what the library shipped before the 4-column extension and therefore what an already-stored
 * preference must keep meaning.
 */
enum class ListingLayout(val columns: Int) {

    List(0),
    Columns1(1),
    Columns2(2),
    Columns3(3),
    Columns4(4);

    /** True only for [List]; the pane uses it to skip the thumbnail slot entirely. */
    val isList: Boolean get() = this == List

    /** True for any grid mode. */
    val isGrid: Boolean get() = !isList

    /** Next mode in the fixed cycle order, wrapping around to the first. */
    fun next(): ListingLayout = entries[(ordinal + 1) % entries.size]

    companion object {

        /** The default mode: a 3-column grid (the pre-4-column default, kept for stored values). */
        val DEFAULT: ListingLayout = Columns3

        /** Resolve a stored column count back to a mode; unknown values fall back to [DEFAULT]. */
        fun fromColumns(columns: Int): ListingLayout =
            entries.firstOrNull { it.columns == columns } ?: DEFAULT

        /**
         * Resolve a stored column count for a surface that historically supported only
         * `0..3` (list + up to three columns). Same mapping as [fromColumns]; kept as a named
         * entry point so the migration intent stays visible at the call site.
         */
        fun fromLegacyColumns(columns: Int): ListingLayout = fromColumns(columns)

        /** Preference key suffix used by every surface; the screen name is the prefix. */
        const val KEY_SUFFIX_COLUMNS: String = "layout_columns"

        /** Preference key for one surface, e.g. `library_layout_columns`. */
        fun columnsKey(screen: String) = intPreferencesKey("${screen}_$KEY_SUFFIX_COLUMNS")
    }
}