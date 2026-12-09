package io.github.fotlab.fotlab.filebrowser

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.fotlab.fotlab.data.common.FsNodeObject
import io.github.fotlab.fotlab.data.common.MimeFolderDeleted

/**
 * The recycle bin's own two-level list.
 *
 * It is deliberately **not** [ListingPane]. The bin's root shows *batches*: one virtual folder per
 * `time_deleted`, synthesised here and carrying no `fs_node` id at all (`fsNodeId = null`, the
 * timestamp parked in `timeCreated`). The shared pane is built on the rule that every row has a real
 * id — that is what makes its cursor, its scroll restore and its lazy keys position-independent — so
 * a row without one would violate its contract instead of extending it. Keeping the bin on its own
 * list is the honest split: the pane serves the three live listings, this serves the bin.
 *
 * The rest still matches the live listings, because it is the same file browser to the user: the
 * same list + 1/2/3/4-column layout, **no thumbnail in list mode**, long-press to enter selection,
 * tap to toggle while selecting, and middle-truncated names.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun RecycleNodeList(
    nodes: List<FsNodeObject>,
    selectedIds: Set<Long>,
    layoutMode: ListingLayout,
    selectionActive: Boolean,
    onNodeClick: (FsNodeObject) -> Unit,
    onToggleSelect: (FsNodeObject) -> Unit,
    onLongPress: (FsNodeObject) -> Unit,
    modifier: Modifier = Modifier,
    /**
     * Keys for "virtual" nodes that carry no real [FsNodeObject.fsNodeId] — i.e. the per-batch
     * placeholder folders at the bin root. Such a node counts as selected when its
     * [FsNodeObject.timeCreated] (which stores the virtual key) appears in this set. Empty for the
     * in-batch listing, which only ever holds real nodes.
     */
    virtualSelectedKeys: Set<Long> = emptySet(),
) {
    // [selectionActive] is the selection action mode flag, not the bare selection count: a plain tap
    // toggles while the mode is on, opens while it is off (`FOTLAB-UIXDES-000004`). The flag survives
    // an empty selection.
    val cell: @Composable (FsNodeObject) -> Unit = { node ->
        RecycleNodeCell(
            node = node,
            selected = when {
                node.fsNodeId != null -> node.fsNodeId in selectedIds
                node.typeMime == MimeFolderDeleted -> node.timeCreated in virtualSelectedKeys
                else -> false
            },
            isGrid = layoutMode.isGrid,
            selectionActive = selectionActive,
            onNodeClick = onNodeClick,
            onToggleSelect = onToggleSelect,
            onLongPress = onLongPress,
        )
    }
    when {
        layoutMode.isList -> LazyColumn(modifier = modifier) {
            items(nodes, key = { it.fsNodeId ?: it.nameDisplay }) { cell(it) }
        }
        else -> LazyVerticalGrid(
            columns = GridCells.Fixed(layoutMode.columns),
            modifier = modifier,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(8.dp),
        ) {
            items(nodes, key = { it.fsNodeId ?: it.nameDisplay }) { cell(it) }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun RecycleNodeCell(
    node: FsNodeObject,
    selected: Boolean,
    isGrid: Boolean,
    selectionActive: Boolean,
    onNodeClick: (FsNodeObject) -> Unit,
    onToggleSelect: (FsNodeObject) -> Unit,
    onLongPress: (FsNodeObject) -> Unit,
) {
    if (isGrid) {
        // M3 has no official grid cell, so it stays hand-written but framed like a file manager:
        // a square, rounded thumbnail tile inside a Card, the node name + a short date below, and
        // a Checkbox shown during selection. Long-press enters the selection action mode (and
        // selects this node); a plain tap toggles in selection mode, otherwise it opens
        // (`FOTLAB-UIXDES-000004`).
        Card(
            modifier = Modifier.combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = { if (selectionActive) onToggleSelect(node) else onNodeClick(node) },
                onLongClick = { onLongPress(node) },
            ),
            shape = RoundedCornerShape(12.dp),
            colors = CardDefaults.cardColors(
                containerColor = if (selected) {
                    MaterialTheme.colorScheme.secondaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                },
            ),
        ) {
            Box(contentAlignment = Alignment.TopStart, modifier = Modifier.padding(8.dp)) {
                NodeThumbnail(
                    node = node,
                    modifier = Modifier.fillMaxWidth().aspectRatio(1f)
                        .clip(RoundedCornerShape(8.dp)),
                )
                if (selectionActive) {
                    Checkbox(
                        checked = selected,
                        onCheckedChange = { onToggleSelect(node) },
                        modifier = Modifier.padding(4.dp),
                    )
                }
            }
            MiddleEllipsisText(
                text = node.nameDisplay,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 2.dp),
            )
            Text(
                text = node.listingSubtitle(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 8.dp, end = 8.dp, bottom = 8.dp),
            )
        }
    } else {
        // Detail list: the official M3 [ListItem] carries the selected container colour and the
        // proper list-row metrics; the node name is the headline and a short date the supporting
        // line. List mode is deliberately image-free — no thumbnail is requested for the row at
        // all, which is what makes a long directory cheap to scroll (and what keeps this row and
        // the shared pane's list row the same thing). A Checkbox appears during selection.
        // Tapping follows the grid tile's rules (`FOTLAB-UIXDES-000004`): long-press enters the
        // selection action mode, a plain tap toggles in it, otherwise it opens.
        ListItem(
            modifier = Modifier.combinedClickable(
                onClick = { if (selectionActive) onToggleSelect(node) else onNodeClick(node) },
                onLongClick = { onLongPress(node) },
            ),
            // M3's ListItem has no `selected` parameter — the selected tint is
            // expressed through its colours instead.
            colors = ListItemDefaults.colors(
                containerColor = if (selected) {
                    MaterialTheme.colorScheme.secondaryContainer
                } else {
                    Color.Transparent
                },
            ),
            leadingContent = null,
            headlineContent = {
                MiddleEllipsisText(text = node.nameDisplay)
            },
            supportingContent = {
                Text(
                    text = node.listingSubtitle(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            trailingContent = {
                if (selectionActive) {
                    Checkbox(checked = selected, onCheckedChange = { onToggleSelect(node) })
                }
            },
        )
    }
}