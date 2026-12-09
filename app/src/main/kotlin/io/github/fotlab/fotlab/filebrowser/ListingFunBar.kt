package io.github.fotlab.fotlab.filebrowser

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Bar height shared by the three surfaces; the same metric the library already used. */
val ListingFunBarHeight: Dp = 64.dp

/** One icon action in the bar's action slots. */
data class ListingAction(
    /** Stable id, used as the menu/action key; never shown. */
    val id: String,
    val icon: ImageVector,
    val contentDescription: String,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
)

/** One entry of the trailing overflow menu. */
data class ListingMenuAction(
    val id: String,
    val label: String,
    val icon: ImageVector? = null,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
)

/**
 * Everything the bar renders. Assembled **by the surface** from its current phase — the shared bar
 * knows nothing about phases, cameras or libraries, so a new phase is a new assembly at the call
 * site (see `ListingPhase`).
 */
data class ListingFunBarModel(
    /** Action slots between the leading cluster and the overflow, left to right. */
    val actions: List<ListingAction> = emptyList(),
    /** Trailing overflow entries; empty hides the overflow button. */
    val overflow: List<ListingMenuAction> = emptyList(),
    /** Accessibility label of the overflow button; the surface passes its localised string. */
    val overflowContentDescription: String = "More options",
)

/**
 * The bottom bar of a listing surface: leading cluster (supplied by the caller), a flexible gap, the
 * action slots, then the overflow.
 *
 * Everything is data-driven because the same composable serves three screens with four or more
 * phases; enabling/disabling is a property of the actions the caller assembled, not a branch inside
 * the bar.
 */
@Composable
fun ListingFunBar(
    model: ListingFunBarModel,
    modifier: Modifier = Modifier,
    height: Dp = ListingFunBarHeight,
    leading: @Composable RowScope.() -> Unit = {},
) {
    var overflowOpen by remember { mutableStateOf(false) }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.navigationBars)
                .height(height),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            leading()

            Spacer(modifier = Modifier.weight(1f))

            for (action in model.actions) {
                IconButton(onClick = action.onClick, enabled = action.enabled) {
                    Icon(
                        imageVector = action.icon,
                        contentDescription = action.contentDescription,
                    )
                }
            }

            if (model.overflow.isNotEmpty()) {
                Box {
                    IconButton(onClick = { overflowOpen = true }) {
                        Icon(
                            imageVector = Icons.Filled.MoreVert,
                            contentDescription = model.overflowContentDescription,
                        )
                    }
                    DropdownMenu(
                        expanded = overflowOpen,
                        onDismissRequest = { overflowOpen = false },
                    ) {
                        for (entry in model.overflow) {
                            val leadingIcon: (@Composable () -> Unit)? = entry.icon?.let { icon ->
                                { Icon(imageVector = icon, contentDescription = null) }
                            }
                            DropdownMenuItem(
                                text = { Text(text = entry.label) },
                                leadingIcon = leadingIcon,
                                enabled = entry.enabled,
                                onClick = {
                                    overflowOpen = false
                                    entry.onClick()
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * The selection count, as it sits in the leading cluster.
 *
 * The count shares the 48.dp vertical slot of the icon buttons so it lands on their centre line, and
 * font padding is dropped because digits have no descenders — leaving it on pushes the numerals above
 * the centre by about half a character. Both details were fixed in the library bar first; having one
 * composable means the camera, the recycle bin and the library cannot drift apart on them.
 */
@Composable
fun ListingSelectionCount(count: Int) {
    Box(
        modifier = Modifier
            .height(48.dp)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = count.toString(),
            style = MaterialTheme.typography.titleLarge.copy(
                platformStyle = PlatformTextStyle(includeFontPadding = false),
            ),
        )
    }
}

/** The leading cluster while selecting: the close button plus [ListingSelectionCount]. */
@Composable
fun RowScope.ListingSelectionLeading(
    count: Int,
    exitContentDescription: String,
    onExit: () -> Unit,
    closeIcon: ImageVector,
) {
    IconButton(onClick = onExit) {
        Icon(imageVector = closeIcon, contentDescription = exitContentDescription)
    }
    ListingSelectionCount(count)
}