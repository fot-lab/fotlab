package io.github.fotlab.fotlab.feature.camera

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Decoded camera thumbnails — one cache for the whole camera surface.
 *
 * The grid used to keep each thumbnail in the cell's own composition state, so scrolling one screen
 * away and back re-ran a PTP round trip for every tile: the picture was never lost by policy, it was
 * lost because the composable holding it was disposed. The viewer had the mirror-image problem — its
 * own map, filled on open — so opening it showed a file name until a fresh round trip came back.
 *
 * Both now read this cache, which is the whole point: the picture a tile shows is the picture the
 * viewer expands, fetched once.
 *
 * Three properties make it behave:
 *
 * - **Byte-bounded, not count-bounded.** A 160×120 ARGB bitmap is ~75 KB, so the budget buys
 *   roughly 800 frames — far more than a screenful in any column count, and it degrades sensibly on
 *   devices whose camera returns larger previews.
 * - **In-flight requests are shared and survive the caller.** A cell that scrolls out cancels only
 *   its *wait*; the request still completes into the cache, so coming back paints immediately
 *   instead of starting over. Two cells asking for the same handle share one command — the link is
 *   serial anyway, and duplicates would queue behind each other for nothing.
 * - **Failures are remembered, and forgotten with the session.** A handle the device cannot answer
 *   is not asked again for the rest of the session (no retry storm while scrolling). Handles are
 *   per-session identities, so [clear] runs on disconnect and when the active link is dropped: a
 *   recycled handle on the next camera must not resolve to this camera's picture.
 */
internal object CameraThumbnails {

    /** Budget for decoded frames: ~800 thumbnails at the usual 160×120. */
    private const val MAX_BYTES = 64 * 1024 * 1024

    /** How many failed handles to remember before the oldest is forgotten. */
    private const val MAX_FAILURES = 256

    private val cache = object : LruCache<Long, ImageBitmap>(MAX_BYTES) {
        override fun sizeOf(key: Long, value: ImageBitmap): Int = value.asAndroidBitmap().byteCount
    }

    private val failures = LruCache<Long, Unit>(MAX_FAILURES)

    /**
     * The fetch scope. Long-lived on purpose: a request must outlive the composable that asked for
     * it, or every scroll gesture would cancel its own work.
     */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val gate = Mutex()

    /** Requests in flight, so concurrent askers share one command. */
    private val inflight = mutableMapOf<Long, Pending>()

    /**
     * Bumped by [clear]. A fetch started against an older generation still decodes, but does not
     * write into the cache — its handle belongs to a session that is gone.
     */
    @Volatile
    private var generation = 0

    private class Pending(val generation: Int, val request: Deferred<ImageBitmap?>)

    /** A decoded thumbnail, if it is already in hand. Never fetches. */
    fun peek(handle: Long): ImageBitmap? = cache.get(handle)

    /** Whether this session already failed to produce this handle's thumbnail. */
    fun hasFailed(handle: Long): Boolean = failures.get(handle) != null

    /**
     * The thumbnail for [handle]: from the cache when possible, otherwise one shared fetch.
     *
     * `null` means "this session cannot show it" — no session, no thumbnail on the device, or a
     * decode failure. Callers paint their own placeholder rather than retrying in a loop.
     */
    suspend fun load(handle: Long): ImageBitmap? {
        peek(handle)?.let { return it }
        if (hasFailed(handle)) return null
        val gen = generation
        val request = gate.withLock {
            inflight[handle]
                ?.takeIf { it.generation == gen }
                ?.request
                ?: scope.async { fetch(handle, gen) }.also { inflight[handle] = Pending(gen, it) }
        }
        // Awaiting is cancellable; the request is not. Scrolling away stops the wait, not the fetch.
        return request.await()
    }

    /**
     * Drop everything. Called when the link goes: handles are session identities, so this camera's
     * pictures must not answer for the next one's.
     */
    fun clear() {
        generation += 1
        cache.evictAll()
        failures.evictAll()
    }

    private suspend fun fetch(handle: Long, gen: Int): ImageBitmap? {
        val bitmap = try {
            val bytes = CameraCore.thumbnail(handle)
            if (bytes == null) {
                null
            } else {
                withContext(Dispatchers.Default) {
                    runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
                        ?.asImageBitmap()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // A dead link or a device that refuses this handle: same outcome from here, "no picture".
            null
        } finally {
            withContext(NonCancellable) { gate.withLock { inflight.remove(handle) } }
        }
        if (gen == generation) {
            if (bitmap == null) failures.put(handle, Unit) else cache.put(handle, bitmap)
        }
        return bitmap
    }
}