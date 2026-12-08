package io.github.fotlab.fotlab.feature.library

import io.github.fotlab.fotlab.data.common.FsNodeObject
import io.github.fotlab.fotlab.data.common.MimeCollection
import io.github.fotlab.fotlab.data.common.MimeFolderDeleted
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import android.net.Uri
import coil3.compose.AsyncImage
import io.github.fotlab.fotlab.media.ExifOrientation
import io.github.fotlab.fotlab.media.ExifTransform
import io.github.fotlab.fotlab.ui.rememberScopedImageLoader

/** Fraction of the square the folder glyph fills; the remainder is the inset. */
private const val FolderGlyphFraction = 0.64f

/** Fraction of the square a MIME-type glyph fills; the remainder is the inset. */
private const val MimeGlyphFraction = 0.56f

/**
 * Square thumbnail for a library node, in the spirit of Material Files: a real thumbnail for
 * image/video media (decoded from the node's `content://` URI by Coil), a folder glyph for
 * collections, and a MIME-type icon otherwise.
 *
 * Thumbnails are loaded through [AsyncImage], which owns the memory **and** disk cache as well
 * as bitmap pooling — so we neither hand-manage a cache nor re-decode a node on every recomposition
 * or cold start. The memory cache is not the process-wide one: each screen family provides its own
 * loader ([rememberScopedImageLoader]), so Library and Gallery never evict each other's cells. The
 * frame is always a square with a default [MaterialTheme.colorScheme.surfaceVariant]
 * background, and every thumbnail uses [ContentScale.Fit] so the whole content stays visible inside
 * it — for non-square images the letterboxed bands show that background rather than the library behind it.
 */
@Composable
internal fun NodeThumbnail(node: FsNodeObject, modifier: Modifier = Modifier) {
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

/** True for image and video MIME types, which get a real decoded thumbnail. */
internal fun isMedia(mime: String): Boolean = mime.startsWith("image/") || mime.startsWith("video/")

/** Pick the Material icon that represents a MIME type the way a file manager does. */
private fun mimeIcon(mime: String): ImageVector = when {
    mime.startsWith("image/") -> Icons.Filled.Image
    mime.startsWith("video/") -> Icons.Filled.Movie
    mime.startsWith("audio/") -> Icons.Filled.Audiotrack
    mime.startsWith("application/pdf") -> Icons.Filled.PictureAsPdf
    else -> Icons.Filled.InsertDriveFile
}
