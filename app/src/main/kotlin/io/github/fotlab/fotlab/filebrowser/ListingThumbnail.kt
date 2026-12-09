package io.github.fotlab.fotlab.filebrowser

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Audiotrack
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import coil3.compose.AsyncImage
import io.github.fotlab.fotlab.data.common.FsNodeObject
import io.github.fotlab.fotlab.data.common.MimeCollection
import io.github.fotlab.fotlab.data.common.MimeFolderDeleted
import io.github.fotlab.fotlab.media.ExifOrientation
import io.github.fotlab.fotlab.media.ExifTransform
import io.github.fotlab.fotlab.ui.rememberScopedImageLoader

/**
 * The `thumbSlot` implementation for the two node-backed surfaces (library and gallery), plus the
 * MIME predicate both of them and the shared row model agree on.
 *
 * It lives in the shared package for the same reason the pane does: library and gallery showed the
 * same square cell, and keeping two copies meant every rendering change had to be made twice — the
 * EXIF-in-composition cost fixed here had to be fixed in both. The camera does **not** use this: its
 * images come from PTP thumbnails, so it supplies its own slot.
 *
 * Only grids call this. `ListingPane` never invokes `thumbSlot` in list mode, which is what makes a
 * list of 100k rows request zero images.
 */

/** Fraction of the square the folder glyph fills; the remainder is the inset. */
private const val FolderGlyphFraction = 0.64f

/** Fraction of the square a MIME-type glyph fills; the remainder is the inset. */
private const val MimeGlyphFraction = 0.56f

/** True for image and video MIME types, which get a real decoded thumbnail. */
fun isMedia(mime: String): Boolean = mime.startsWith("image/") || mime.startsWith("video/")

/**
 * Square thumbnail for a listed node: a real thumbnail for image/video media (decoded from the
 * node's `content://` URI by Coil), a folder glyph for collections, and a MIME-type icon otherwise.
 *
 * Thumbnails are loaded through [AsyncImage], which owns the memory **and** disk cache as well as
 * bitmap pooling — so we neither hand-manage a cache nor re-decode a node on every recomposition or
 * cold start. The memory cache is not the process-wide one: each screen family provides its own
 * loader ([rememberScopedImageLoader]), so library and gallery never evict each other's cells. The
 * frame is always a square with a default [MaterialTheme.colorScheme.surfaceVariant] background, and
 * every thumbnail uses [ContentScale.Fit] so the whole content stays visible inside it — for
 * non-square images the letterboxed bands show that background rather than the list behind it.
 */
@Composable
fun NodeThumbnail(node: FsNodeObject, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier.background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) {
        when {
            node.typeMime == MimeCollection || node.typeMime == MimeFolderDeleted -> {
                Icon(
                    imageVector = Icons.Filled.Folder,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxSize(FolderGlyphFraction),
                )
            }
            isMedia(node.typeMime) -> {
                val uri = node.uriStorage?.let(Uri::parse)
                if (uri != null) {
                    val context = LocalContext.current
                    // Raw-like formats carry their orientation only in the EXIF tag, which Coil's
                    // default strategy does not honour for those MIMEs. Rotate the decoded preview
                    // as a draw-time transform; Coil-oriented formats stay at identity (no double
                    // rotation). The result is cached by Coil on disk as before.
                    //
                    // Known cost, tracked for the streaming pass: this runs one `ExifOrientation.read`
                    // per composed cell, before the image has even started decoding. Moving it into
                    // the request/decoder side is a rendering-layer change, not a pane change.
                    val transform by produceState(
                        initialValue = ExifTransform.Identity,
                        key1 = uri,
                        key2 = node.typeMime,
                    ) {
                        value = if (ExifOrientation.needsManualRotation(node.typeMime)) {
                            ExifOrientation.read(context, uri)
                        } else {
                            ExifTransform.Identity
                        }
                    }
                    AsyncImage(
                        model = uri,
                        contentDescription = null,
                        imageLoader = rememberScopedImageLoader(),
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                rotationZ = transform.rotationDegrees
                                scaleX = if (transform.flipHorizontal) -1f else 1f
                                scaleY = if (transform.flipVertical) -1f else 1f
                            },
                        placeholder = rememberVectorPainter(Icons.Filled.Image),
                        error = rememberVectorPainter(Icons.Filled.Image),
                    )
                } else {
                    MimeIcon(node.typeMime)
                }
            }
            else -> MimeIcon(node.typeMime)
        }
    }
}

/**
 * Warm Coil's caches for a node without composing a thumbnail — the viewer's neighbour prefetch.
 *
 * It enqueues the same request shape the tile uses, so the decoded bitmap lands in the very caches
 * `AsyncImage` reads from: by the time the user swipes to that page it is a memory hit, not a decode.
 * Non-media nodes are skipped — a folder has nothing to decode.
 */
@Composable
fun rememberNodeImagePrefetch(): suspend (FsNodeObject) -> Unit {
    val loader = rememberScopedImageLoader()
    val context = LocalContext.current
    return remember(loader, context) {
        { node ->
            if (isMedia(node.typeMime)) {
                val uri = node.uriStorage?.let(Uri::parse)
                if (uri != null) {
                    loader.enqueue(
                        coil3.request.ImageRequest.Builder(context)
                            .data(uri)
                            .build(),
                    )
                }
            }
        }
    }
}

/** MIME-type glyph shown when there is no real thumbnail to decode. */
@Composable
private fun MimeIcon(mimeType: String) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Icon(
            imageVector = mimeIcon(mimeType),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.fillMaxSize(MimeGlyphFraction),
        )
    }
}

/** Pick the Material icon that represents a MIME type the way a file manager does. */
private fun mimeIcon(mime: String): ImageVector = when {
    mime.startsWith("image/") -> Icons.Filled.Image
    mime.startsWith("video/") -> Icons.Filled.Movie
    mime.startsWith("audio/") -> Icons.Filled.Audiotrack
    mime.startsWith("application/pdf") -> Icons.Filled.PictureAsPdf
    else -> Icons.Filled.InsertDriveFile
}