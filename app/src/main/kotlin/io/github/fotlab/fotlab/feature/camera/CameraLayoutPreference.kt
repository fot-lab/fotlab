package io.github.fotlab.fotlab.feature.camera

import android.content.Context
import io.github.fotlab.fotlab.filebrowser.ListingLayout
import io.github.fotlab.fotlab.filebrowser.ListingPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow

/**
 * The camera's persisted layout preference, the mechanism library and gallery already use: its own
 * DataStore file (`camera_prefs`), its own key, the column count as the stored value.
 *
 * Thin on purpose — the storage lives in [ListingPrefs] so all three screens persist the same thing
 * the same way, and this class exists only to give the camera a name for it beside its core.
 *
 * @param scope must outlive the screen (the core's scope): DataStore owns a long-lived actor.
 */
class CameraLayoutPreference(context: Context, scope: CoroutineScope) {

    private val prefs = ListingPrefs(context, ListingPrefs.CAMERA, scope, ListingPrefs.CAMERA_STORE)

    /** Persisted layout, or the 3-column default. */
    val layout: Flow<ListingLayout> = prefs.layout

    /** Persist [layout] after a cycle. */
    suspend fun setLayout(layout: ListingLayout) = prefs.setLayout(layout)
}