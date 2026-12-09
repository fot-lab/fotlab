package io.github.fotlab.fotlab.filebrowser

import io.github.fotlab.fotlab.data.common.FsNodeObject

/**
 * The in-flight viewer hand-off: the media list (in the folder's current sort order) plus **the id
 * of the node that was tapped**.
 *
 * It carries an id, not an index, for the same reason the listing cursor does: an index is a
 * position in a list that can be re-sorted, filtered or refreshed between the tap and the first
 * frame, and then it points at a different photograph. The id survives all of that; if the node is
 * gone by the time the viewer opens, the viewer falls back to the first item instead of showing a
 * neighbour the user never tapped.
 *
 * It lives in `filebrowser`, not in `feature.library`, because both the library and the gallery
 * write it and the shared viewer reads it — a gallery session must not have to import a library
 * type to be readable.
 */
data class ViewerSession(
    val items: List<FsNodeObject>,
    /** The tapped node's `fsNodeId`; `null` only if a caller has nothing better, which opens at the start. */
    val startId: Long?,
)