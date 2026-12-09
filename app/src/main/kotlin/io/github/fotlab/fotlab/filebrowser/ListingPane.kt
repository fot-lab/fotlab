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
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * The one listing pane: list or 1–4 column grid, shared by camera, library and gallery.
 *
 * Two properties are load-bearing, not stylistic:
 *
 * 1. **It is lazy.** Only visible rows are composed, so [thumbSlot] is called only for what the user
 *    can see, and leaving the screen cancels the request with the composition. The pane therefore
 *    takes `ids` + `itemAt` and never a materialised `List<ListingItem>` — a list of 100k items built
 *    per recomposition would cost a large allocation *and* would compose every row once.
 * 2. **`List` never asks for an image.** In list mode [thumbSlot] is not called at all: rows are
 *    name + subtitle (+ selection checkbox). That is why switching to list is instant and produces
 *    zero image requests on every surface.
 *
 * Position handling: [window] (each surface's own) is reported on scroll idle as `Cursor(id, offset)`
 * and consumed once when a `ScrollTarget` is pending. Indices exist only inside this composable, via
 * [resolveCursor] — nothing index-shaped ever leaves the pane.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun <T> ListingPane(
    /** Ordered ids, exactly `ListingOrder.ids`. Length = row count. */
    ids: LongArray,
    /**
     * Build one row on demand. Called only for visible rows. `null` means "no row for this id (yet)",
     * and the pane simply draws nothing for that index — the honest answer while a directory is
     * being replaced or a placeholder is still unfilled. Keys never come from here, so a transient
     * miss cannot desynchronise the lazy layout.
     */
    itemAt: (index: Int, id: Long) -> ListingItem<T>?,
    layout: ListingLayout,
    /** Ids currently selected; identity only. */
    selected: Set<Long>,
    /** Whether the surface is in its selection state (a tap toggles instead of opening). */
    selecting: Boolean,
    onActivate: (ListingItem<T>) -> Unit,
    onToggle: (ListingItem<T>) -> Unit,
    onLongPress: (ListingItem<T>) -> Unit,
    /** Per-surface image provider, invoked per visible grid tile; never in list mode. */
    thumbSlot: @Composable (ListingItem<T>, Modifier) -> Unit,
    modifier: Modifier = Modifier,
    /** The surface's own window; `null` for surfaces that do not restore position. */
    window: ListingWindow? = null,
    contentPadding: PaddingValues = PaddingValues(8.dp),
    emptySlot: @Composable () -> Unit = {},
) {
    if (ids.isEmpty()) {
        emptySlot()
        return
    }

    val listState = rememberLazyListState()
    val gridState = rememberLazyGridState()

    // A surface may opt out of position handling; keep a stable empty flow so the collect below is
    // unconditional (remember must not be called inside the null branch).
    val noTargets = remember { MutableStateFlow<ScrollTarget?>(null) }
    val pendingFlow = window?.pendingScroll ?: noTargets
    val pendingTarget by pendingFlow.collectAsState()

    // Consume a pending scroll exactly once. Resolution is by id, so a re-sorted sequence still
    // lands on the same item; a vanished one falls back through its neighbours.
    LaunchedEffect(pendingTarget, ids, layout) {
        val target = pendingTarget ?: return@LaunchedEffect
        val resolved = resolveScrollTarget(ids, target)
        if (resolved == null) {
            window?.consumeScroll()
        } else {
            if (layout.isList) {
                listState.scrollToItem(resolved.first, resolved.second)
            } else {
                gridState.scrollToItem(resolved.first, resolved.second)
            }
            window?.consumeScroll()
        }
    }

    // Report the first visible item when the scroll settles. Identity leaves the pane; the index
    // stays here.
    LaunchedEffect(window, layout, ids) {
        val owner = window ?: return@LaunchedEffect
        snapshotFlow {
            if (layout.isList) {
                Triple(
                    listState.isScrollInProgress,
                    listState.firstVisibleItemIndex,
                    listState.firstVisibleItemScrollOffset,
                )
            } else {
                Triple(
                    gridState.isScrollInProgress,
                    gridState.firstVisibleItemIndex,
                    gridState.firstVisibleItemScrollOffset,
                )
            }
        }.collect { (scrolling, index, offset) ->
            if (!scrolling && index in ids.indices) {
                owner.report(Cursor(ids[index], offset))
            }
        }
    }

    fun selectedOf(item: ListingItem<T>): Boolean = item.id in selected

    if (layout.isList) {
        LazyColumn(modifier = modifier) {
            items(
                count = ids.size,
                // Identity, straight from the id — never from the row builder (see [itemAt]).
                key = { index -> ids[index].toString() },
            ) { index ->
                val item = itemAt(index, ids[index]) ?: return@items
                ListRow(
                    item = item,
                    selected = selectedOf(item),
                    selecting = selecting,
                    onActivate = onActivate,
                    onToggle = onToggle,
                    onLongPress = onLongPress,
                )
            }
        }
    } else {
        LazyVerticalGrid(
            columns = GridCells.Fixed(layout.columns),
            modifier = modifier,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = contentPadding,
        ) {
            items(
                count = ids.size,
                key = { index -> ids[index].toString() },
            ) { index ->
                val item = itemAt(index, ids[index]) ?: return@items
                GridTile(
                    item = item,
                    selected = selectedOf(item),
                    selecting = selecting,
                    onActivate = onActivate,
                    onToggle = onToggle,
                    onLongPress = onLongPress,
                    thumbSlot = thumbSlot,
                )
            }
        }
    }
}

/** One list row: name + subtitle, checkbox while selecting, **no thumbnail** by contract. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun <T> ListRow(
    item: ListingItem<T>,
    selected: Boolean,
    selecting: Boolean,
    onActivate: (ListingItem<T>) -> Unit,
    onToggle: (ListingItem<T>) -> Unit,
    onLongPress: (ListingItem<T>) -> Unit,
) {
    val interactive = item.kind != ListingKind.Pending
    val click = if (!interactive) {
        Modifier
    } else {
        Modifier.combinedClickable(
            // In the selection state a tap toggles, but only for a row that can be selected — a
            // folder on a surface that does not select folders is inert there rather than quietly
            // joining the selection set.
            onClick = {
                if (selecting) {
                    if (item.selectable) onToggle(item)
                } else {
                    onActivate(item)
                }
            },
            onLongClick = { if (item.longPressable) onLongPress(item) },
        )
    }
    val subtitle = item.subtitle
    val supporting: (@Composable () -> Unit)? = if (subtitle != null) {
        {
            Text(
                text = subtitle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    } else {
        null
    }
    val trailing: (@Composable () -> Unit)? = if (selecting) {
        {
            Checkbox(
                checked = selected,
                onCheckedChange = { onToggle(item) },
                enabled = item.selectable,
            )
        }
    } else {
        null
    }
    ListItem(
        modifier = click,
        colors = ListItemDefaults.colors(
            containerColor = if (selected) {
                MaterialTheme.colorScheme.secondaryContainer
            } else {
                Color.Transparent
            },
        ),
        headlineContent = {
            MiddleEllipsisText(text = item.name)
        },
        supportingContent = supporting,
        trailingContent = trailing,
    )
}

/** One grid tile: square thumbnail + name + subtitle, checkbox overlay while selecting. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun <T> GridTile(
    item: ListingItem<T>,
    selected: Boolean,
    selecting: Boolean,
    onActivate: (ListingItem<T>) -> Unit,
    onToggle: (ListingItem<T>) -> Unit,
    onLongPress: (ListingItem<T>) -> Unit,
    thumbSlot: @Composable (ListingItem<T>, Modifier) -> Unit,
) {
    val interactive = item.kind != ListingKind.Pending
    val click = if (!interactive) {
        Modifier
    } else {
        Modifier.combinedClickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            onClick = {
                if (selecting) {
                    if (item.selectable) onToggle(item)
                } else {
                    onActivate(item)
                }
            },
            onLongClick = { if (item.longPressable) onLongPress(item) },
        )
    }
    Card(
        modifier = click,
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
            thumbSlot(
                item,
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(8.dp)),
            )
            if (selecting) {
                Checkbox(
                    checked = selected,
                    onCheckedChange = { onToggle(item) },
                    enabled = item.selectable,
                    modifier = Modifier.padding(4.dp),
                )
            }
        }
        MiddleEllipsisText(
            text = item.name,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 2.dp),
        )
        val subtitle = item.subtitle
        if (subtitle != null) {
            Text(
                text = subtitle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 8.dp, end = 8.dp, bottom = 8.dp),
            )
        }
    }
}

/**
 * Middle-truncation now lives in `MiddleEllipsisText.kt`, shared with the recycle-bin list.
 */