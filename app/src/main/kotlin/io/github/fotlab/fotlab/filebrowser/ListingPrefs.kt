package io.github.fotlab.fotlab.filebrowser

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStoreFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Layout persistence for one surface.
 *
 * Each surface gets its **own** DataStore file (`camera_prefs`, `library_prefs`, …) and its own key,
 * so a layout change on one screen can never rewrite another's. The class holds the store instance,
 * so it must be created once per surface (by that surface's core) and never shared.
 *
 * [screen] is the file/key prefix; only the column count is stored — [ListingLayout.fromColumns]
 * recovers the mode, and an unknown/absent value falls back to the 3-column default, which is what
 * a device upgrading from the three-column era already means.
 *
 * @param scope must outlive the surface (an application or core scope); DataStore owns a
 *   long-lived actor, so passing a composition scope would tear it down on every recomposition
 *   key change.
 *
 * **One instance per file.** DataStore refuses two live instances on the same file, so a surface
 * that already has its own preferences class (library and gallery do — they keep their existing
 * stores and only retype the stored value) must not also construct this class for the same screen
 * name. This class exists for surfaces that need a new store (the camera).
 */
class ListingPrefs(
    context: Context,
    private val screen: String,
    scope: CoroutineScope,
    /**
     * The DataStore file, defaulting to `${screen}_prefs`.
     *
     * A surface that already owns a preferences file for its own settings must pass a different
     * name: the camera stores its connection settings in `camera_prefs`, so its layout goes to
     * `camera_layout_prefs`. Two live DataStore instances on one file throw at start-up, and this
     * is the place that makes that impossible to do by accident.
     */
    storeName: String = "${screen}_prefs",
) {

    private val store: DataStore<Preferences> = PreferenceDataStoreFactory.create(
        scope = scope,
        produceFile = { context.applicationContext.preferencesDataStoreFile(storeName) },
    )

    private val columnsKey = ListingLayout.columnsKey(screen)

    /** Persisted layout, or [ListingLayout.DEFAULT] when nothing is stored yet. */
    val layout: Flow<ListingLayout> = store.data.map { prefs ->
        ListingLayout.fromColumns(prefs[columnsKey] ?: ListingLayout.DEFAULT.columns)
    }

    /** Persist [layout] after a cycle. */
    suspend fun setLayout(layout: ListingLayout) {
        store.edit { prefs -> prefs[columnsKey] = layout.columns }
    }

    companion object {
        /** Screen prefixes, so the file/key names cannot drift between screens. */
        const val CAMERA = "camera"
        const val LIBRARY = "library"
        const val GALLERY = "gallery"

        /**
         * The camera's layout file. Distinct from `camera_prefs`, which already belongs to
         * `CameraPreference` — see [ListingPrefs]'s `storeName`.
         */
        const val CAMERA_STORE = "camera_layout_prefs"
    }
}