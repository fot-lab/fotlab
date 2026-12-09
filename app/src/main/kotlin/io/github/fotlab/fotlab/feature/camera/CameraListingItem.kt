package io.github.fotlab.fotlab.feature.camera

import io.github.fotlab.fotlab.filebrowser.ListingItem
import io.github.fotlab.fotlab.filebrowser.ListingKind
import io.github.fotlab.fotlab.feature.camera.model.PtpFormats
import io.github.fotlab.fotlab.feature.camera.model.PtpObject

/**
 * Map a camera object to the shared pane's row model.
 *
 * The id is the PTP object handle — the device's own identity for the object, unique within the
 * session. A pending row keeps the handle the enumeration already returned (see
 * [PtpObject.pending]); it is a real id with no metadata yet, never a synthetic placeholder, which
 * is what lets the cursor, the selection set and the viewer all address it.
 *
 * The subtitle is the size, as the camera's list showed before. A pending row has none, and a folder
 * has none either — a folder's size means nothing here.
 */
fun PtpObject.toListingItem(): ListingItem<PtpObject> = ListingItem(
    id = handle,
    name = name,
    subtitle = when {
        pending || isFolder -> null
        else -> formatSize(sizeBytes)
    },
    kind = when {
        pending -> ListingKind.Pending
        isFolder -> ListingKind.Folder
        PtpFormats.isMedia(format) -> ListingKind.Media
        else -> ListingKind.File
    },
    // A folder is navigated, never selected — the camera has no folder delete/download, and the
    // transfer actions take object handles, which a folder is not. A pending row cannot be acted on
    // either: its metadata has not arrived. Everything else is selectable.
    selectable = !pending && !isFolder,
    payload = this,
)

/**
 * A size the way a camera's file list shows it: whole units, no decimals below a kilobyte.
 *
 * Kept here rather than pulled from a formatter because the camera had its own string resource
 * (`camera_label_size`) printing the raw byte count; this is the same information, shortened so a
 * grid tile's second line fits.
 */
private fun formatSize(bytes: Long): String = when {
    bytes >= 1_000_000_000L -> "${bytes / 1_000_000_000L} GB"
    bytes >= 1_000_000L -> "${bytes / 1_000_000L} MB"
    bytes >= 1_000L -> "${bytes / 1_000L} KB"
    else -> "$bytes B"
}