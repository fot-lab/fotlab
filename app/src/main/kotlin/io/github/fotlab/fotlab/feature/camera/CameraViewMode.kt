package io.github.fotlab.fotlab.feature.camera

import androidx.annotation.StringRes
import io.github.fotlab.fotlab.R

/**
 * The three views the camera drawer's tabs switch between.
 *
 * `SETTINGS` is the drawer-level camera settings (discovery knobs, PTP std-only),
 * rendered on the main surface like the queue.
 * `STORAGE` is the camera's own file tree — one storage picked from the dynamic
 * storage list the drawer renders (see [PtpStorage]).
 * `QUEUE` is the transfer queue (`FOTLAB-DATABS-000004`) — the transfers the
 * user asked for and the ones still to come.
 *
 * The state lives in the screen, like the library's view mode (`FOTLAB-UIXDES-000004`): it is
 * a presentation choice, not something worth persisting.
 */
enum class CameraViewMode(@StringRes val labelRes: Int) {
    /** Drawer-level settings panel, rendered on the main surface. */
    SETTINGS(R.string.camera_tab_settings),

    /** The transfer queue. */
    QUEUE(R.string.camera_tab_queue),

    /** The camera's storages and the files in them. */
    STORAGE(R.string.camera_tab_storage),
}
