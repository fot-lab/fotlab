package io.github.fotlab.fotlab.filebrowser

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.ViewList
import androidx.compose.ui.graphics.vector.ImageVector

/**
 * The glyph of the layout key — the icon immediately right of the drawer toggle on every listing
 * surface (`FOTLAB-UIXDES-000004` R9).
 *
 * It names the layout the surface **is in**, not the one a tap would switch to: the list glyph in
 * [ListingLayout.List], the grid glyph in any column count. The bar is icon-only, so this glyph is
 * the only thing that says which of the five modes is current.
 *
 * It lives here instead of in each bar because the one-line `if` drifted exactly once already: the
 * camera had the two branches swapped (grid mode drew the list glyph), which made its key look like
 * it disagreed with the library's while both were cycling the same five modes. One mapping, applied
 * by camera, library and gallery, cannot drift again.
 */
val ListingLayout.layoutKeyIcon: ImageVector
    get() = if (isList) Icons.Filled.ViewList else Icons.Filled.GridView