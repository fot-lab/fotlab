package io.github.fotlab.fotlab.feature.library

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import io.github.fotlab.fotlab.filebrowser.ListingLayout
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Durable display-mode preference for the library, stored in a `DataStore` kept separate from the
 * `fs_node` Room database.
 *
 * The stored value stays what it always was — the column count under `library_layout_columns`
 * (`0` = list, `1..3` = grid columns) — so an existing installation keeps its mode. Only the
 * recovered type changed: the mode is a shared [ListingLayout] now, which adds the 4-column step
 * without a data migration.
 *
 * Owned by `LibraryCore`; the screen never touches this class directly.
 */
private val Context.dataStore by preferencesDataStore(name = "library_prefs")

private val KEY_LAYOUT_COLUMNS = ListingLayout.columnsKey("library")

/**
 * Whether the full-screen viewer's detail panel is shown by default. `false` means the panel is
 * hidden when the dialog opens and the user opts in by tapping the info icon (`FOTLAB-UIXDES`,
 * viewer layout). Persisted so the last choice is remembered across launches.
 */
private val KEY_VIEWER_SHOW_INFO = booleanPreferencesKey("library_viewer_show_info")

class LibraryLayoutPreference(context: Context) {

    private val store = context.applicationContext.dataStore

    /** Current display mode, emitting the persisted value or [ListingLayout.DEFAULT]. */
    val layout: Flow<ListingLayout> = store.data.map { prefs ->
        ListingLayout.fromLegacyColumns(prefs[KEY_LAYOUT_COLUMNS] ?: ListingLayout.DEFAULT.columns)
    }

    /** Persist [layout]; called after every cycle (`FOTLAB-UIXDES-000004` R9). */
    suspend fun setLayout(layout: ListingLayout) {
        store.edit { prefs -> prefs[KEY_LAYOUT_COLUMNS] = layout.columns }
    }

    /** Whether the viewer detail panel is shown by default; `false` (hidden) when unset. */
    val showViewerInfo: Flow<Boolean> = store.data.map { prefs ->
        prefs[KEY_VIEWER_SHOW_INFO] ?: false
    }

    /** Persist the viewer detail-panel visibility so the next open remembers it. */
    suspend fun setShowViewerInfo(show: Boolean) {
        store.edit { prefs -> prefs[KEY_VIEWER_SHOW_INFO] = show }
    }
}