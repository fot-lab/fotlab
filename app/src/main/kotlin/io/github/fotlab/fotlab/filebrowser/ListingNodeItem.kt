package io.github.fotlab.fotlab.filebrowser

import io.github.fotlab.fotlab.data.common.FsNodeObject
import io.github.fotlab.fotlab.data.common.isCollection
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Turning a node into a row is the same operation on library and gallery — same id, same name, same
 * subtitle, same folder/media/file classification — so it lives here instead of being written twice
 * (which is how the two screens had already drifted once).
 *
 * The dates are formatted with the default locale, exactly as the library did before; nothing here
 * touches media or I/O, so it is safe to call from composition.
 */
private val listingDateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())

/** Secondary line under a node name: last-modified (falling back to created) as a short date. */
fun FsNodeObject.listingSubtitle(): String =
    listingDateFormat.format(Date(timeModified ?: timeCreated))

/**
 * Map a stored node to the shared pane's row model.
 *
 * [ListingItem.id] is the node's own primary key — never a position and never synthesised. Every
 * real `fs_node` row has one, so a missing key is a data bug; it fails loudly instead of inventing
 * an id the cursor and the selection set could not trust.
 */
fun FsNodeObject.toListingItem(): ListingItem<FsNodeObject> {
    val id = fsNodeId ?: error("listed node without a primary key")
    return ListingItem(
        id = id,
        name = nameDisplay,
        subtitle = listingSubtitle(),
        kind = when {
            isCollection() -> ListingKind.Folder
            isMedia(typeMime) -> ListingKind.Media
            else -> ListingKind.File
        },
        payload = this,
    )
}