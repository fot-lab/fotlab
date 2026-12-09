package io.github.fotlab.fotlab.ui

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.memory.MemoryCache

/**
 * Which screen family owns a decoded bitmap.
 *
 * Library and Gallery render the same files through the same `NodeThumbnail` composable, so with a
 * single Coil memory cache one screen's scrolling evicted the other's thumbnails: every visit back
 * to a screen it had just left re-decoded its visible cells. Each scope now gets its own
 * [ImageLoader] and therefore its own [MemoryCache]; the two never evict each other.
 *
 * The disk cache stays shared on purpose — Coil keeps one singleton `DiskCache` per directory, and
 * two live instances on the same directory corrupt it.
 */
enum class ImageCacheScope { Library, Gallery }

/**
 * Share of the platform-default memory budget the process-wide loader may use.
 *
 * Kept below 1 so the two scoped loaders can each get a slice without the process total growing
 * past what a single default loader would have had: 1/2 + 1/4 + 1/4 = 1.
 */
private const val APP_LOADER_SHARE = 0.5

/** Share of the process-wide loader's own budget each scoped loader gets (half of it). */
private const val SCOPED_LOADER_SHARE = 0.5

private val LocalScopedImageLoader: ProvidableCompositionLocal<ImageLoader?> =
    staticCompositionLocalOf { null }

/**
 * Route every image request in [content] through the loader owned by [scope].
 *
 * Applied at the navigation-graph level, so a destination and everything it opens (the media
 * viewer included) stay inside one scope even when the same screen serves two features — the
 * shared `filebrowser.FileViewerScreen` is opened by both the library and the gallery, and must
 * still read the bitmaps of the scope that opened it.
 */
@Composable
fun ProvideImageCacheScope(
    scope: ImageCacheScope,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val loader = remember(context, scope) { ScopedImageLoaders.of(context, scope) }
    CompositionLocalProvider(LocalScopedImageLoader provides loader, content = content)
}

/**
 * The [ImageLoader] this subtree must use.
 *
 * Outside [ProvideImageCacheScope] it resolves to the process-wide singleton, so Studio and the
 * camera keep their previous behaviour.
 */
@Composable
fun rememberScopedImageLoader(): ImageLoader {
    val scoped = LocalScopedImageLoader.current
    val context = LocalContext.current.applicationContext
    // Lazy so composing inside a scope never touches the singleton loader at all.
    val fallback = remember(context) { lazy { SingletonImageLoader.get(context) } }
    return scoped ?: fallback.value
}

/**
 * The three loaders that share this process: the default one (Studio, camera) and one per scoped
 * view. All three reuse Coil's components and its single disk cache; only the memory cache differs.
 */
object ScopedImageLoaders {

    @Volatile
    private var library: ImageLoader? = null

    @Volatile
    private var gallery: ImageLoader? = null

    /**
     * Builds the process-wide loader.
     *
     * Installed through [SingletonImageLoader.Factory] on the application, so the budget it is
     * capped to here is the ceiling the scoped loaders are derived from.
     */
    fun appLoader(context: Context): ImageLoader {
        val budget = platformDefaultMemoryCacheBytes(context)
        return ImageLoader.Builder(context)
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizeBytes((budget * APP_LOADER_SHARE).toLong())
                    .build()
            }
            .build()
    }

    /** The loader for [scope], created once per process. */
    fun of(context: Context, scope: ImageCacheScope): ImageLoader = when (scope) {
        ImageCacheScope.Library -> library ?: synchronized(this) {
            library ?: buildScopedLoader(context).also { library = it }
        }
        ImageCacheScope.Gallery -> gallery ?: synchronized(this) {
            gallery ?: buildScopedLoader(context).also { gallery = it }
        }
    }

    private fun buildScopedLoader(context: Context): ImageLoader {
        val base = SingletonImageLoader.get(context)
        // Half of what the process-wide loader itself was allowed, so the three budgets add up to
        // one platform default instead of doubling it.
        val budget = ((base.memoryCache?.maxSize ?: 0L) * SCOPED_LOADER_SHARE).toLong()
        return base.newBuilder()
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizeBytes(budget)
                    .build()
            }
            .build()
    }

    /**
     * What Coil would have granted a single default loader: a share of the app's memory class
     * (20 %, or 15 % on a low-RAM device), resolved by Coil itself so no policy is duplicated here.
     */
    private fun platformDefaultMemoryCacheBytes(context: Context): Long =
        MemoryCache.Builder().maxSizePercent(context).build().maxSize
}