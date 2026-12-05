package io.github.fotlab.fotlab.media

import android.content.Context
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The display transform implied by an 8-value EXIF Orientation tag.
 *
 * Kept in the media layer (not `feature.studio`) so both the Library viewer and Studio can
 * consume it without a feature -> feature dependency. The three fields mirror the ones
 * [io.github.fotlab.fotlab.ui.ZoomableAsyncImage] already accepts, so a transform can be applied
 * as a draw-time transform on the decoded source with no re-decode.
 */
data class ExifTransform(
    val rotationDegrees: Float = 0f,
    val flipHorizontal: Boolean = false,
    val flipVertical: Boolean = false,
) {
    /** True when nothing is applied — the decoded source is shown as stored. */
    val isIdentity: Boolean
        get() = rotationDegrees % 360f == 0f && !flipHorizontal && !flipVertical

    companion object {
        val Identity = ExifTransform()
    }
}

/**
 * Reads the EXIF Orientation tag and decides which render engine must apply it.
 *
 * The split is the same one Studio already makes when it routes a node: formats Coil can
 * decode (JPEG/WebP/HEIC/HEIF) have their EXIF orientation honoured by Coil itself, so the
 * app must NOT apply it again or the image is rotated twice. Everything else — the raw path
 * that Studio develops through rawler into a PNG, and any other image type whose embedded
 * preview Coil decodes without an EXIF pass — loses the tag and needs an explicit transform.
 */
object ExifOrientation {

    /**
     * MIME types Coil 3.x normalizes for EXIF out of the box (`RESPECT_PERFORMANCE`).
     * These must be left to Coil; applying a transform on top double-rotates them.
     */
    private val coilAutoOrientedMimes = setOf(
        "image/jpeg",
        "image/jpg",
        "image/webp",
        "image/heic",
        "image/heif",
    )

    /**
     * Whether the caller has to apply the EXIF transform itself.
     *
     * A raw container reaches the Library as `application/octet-stream` (the camera download
     * path records raw that way) or as an `image/...` subtype that is not in Coil's whitelist.
     * Both are exactly the formats Studio routes to the rawler/PNG engine, where the tag is
     * dropped — so the answer is "yes" for everything carrying an image-like MIME that Coil
     * does not auto-orient.
     */
    fun needsManualRotation(mime: String): Boolean {
        val imageLike = mime.startsWith("image/") || mime == "application/octet-stream"
        return imageLike && mime !in coilAutoOrientedMimes
    }

    /**
     * Map a raw EXIF Orientation value (1..8) to its display transform.
     *
     * The mapping is the one AndroidX `ExifInterface.getRotationDegrees()` / `isFlipped()`
     * use — the same source Coil's `ExifUtils` reads — so a manually applied transform lands
     * on exactly the same pixels Coil would have produced had it honoured the tag:
     *  - 2 FLIP_HORIZONTAL: mirror X
     *  - 3 ROTATE_180:      180°
     *  - 4 FLIP_VERTICAL:   180° + mirror X  (a vertical mirror)
     *  - 5 TRANSPOSE:       270° + mirror X
     *  - 6 ROTATE_90:       90°
     *  - 7 TRANSVERSE:      90° + mirror X
     *  - 8 ROTATE_270:      270°
     * Unknown / NORMAL (1) / undefined (0) map to identity.
     */
    fun transformOf(value: Int): ExifTransform = when (value) {
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> ExifTransform(flipHorizontal = true)
        ExifInterface.ORIENTATION_ROTATE_180 -> ExifTransform(rotationDegrees = 180f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL ->
            ExifTransform(rotationDegrees = 180f, flipHorizontal = true)
        ExifInterface.ORIENTATION_TRANSPOSE ->
            ExifTransform(rotationDegrees = 270f, flipHorizontal = true)
        ExifInterface.ORIENTATION_ROTATE_90 -> ExifTransform(rotationDegrees = 90f)
        ExifInterface.ORIENTATION_TRANSVERSE ->
            ExifTransform(rotationDegrees = 90f, flipHorizontal = true)
        ExifInterface.ORIENTATION_ROTATE_270 -> ExifTransform(rotationDegrees = 270f)
        else -> ExifTransform.Identity
    }

    /**
     * Read the orientation tag from a `content://` URI off the main thread.
     * Any failure (missing stream, malformed tag, unreadable file) degrades to identity —
     * a bad EXIF tag must never keep an image off the screen.
     */
    suspend fun read(context: Context, uri: Uri): ExifTransform = withContext(Dispatchers.IO) {
        runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                transformOf(
                    ExifInterface(stream).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL,
                    ),
                )
            }
        }.getOrNull() ?: ExifTransform.Identity
    }
}
