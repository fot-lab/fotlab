package io.github.fotlab.fotlab.navigation.gallery

import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import io.github.fotlab.fotlab.data.common.FsNodeObject
import io.github.fotlab.fotlab.feature.gallery.GalleryCore
import io.github.fotlab.fotlab.feature.gallery.GalleryScreen
import io.github.fotlab.fotlab.feature.library.LibraryViewerScreen
import io.github.fotlab.fotlab.feature.studio.StudioEngine
import io.github.fotlab.fotlab.navigation.studio.StudioDestination
import io.github.fotlab.fotlab.ui.ImageCacheScope
import io.github.fotlab.fotlab.ui.ProvideImageCacheScope

object GalleryDestination {
    const val ROUTE = "gallery"
}

object GalleryViewerDestination {
    const val ROUTE = "gallery/viewer"
}

fun NavGraphBuilder.galleryGraph(navController: NavHostController) {
    composable(route = GalleryDestination.ROUTE) {
        ProvideImageCacheScope(ImageCacheScope.Gallery) {
            GalleryScreen(
                onOpenViewer = { navController.navigate(GalleryViewerDestination.ROUTE) },
            )
        }
    }

    composable(route = GalleryViewerDestination.ROUTE) {
        // The viewer's session source is injected: the gallery writes its taps into GalleryCore,
        // so the reused viewer must read GalleryCore — its LibraryCore default would never see
        // a gallery session and dismiss after the 1 s wait. It also stays in the gallery image
        // scope, so opening a photo full-screen never evicts (or is evicted by) library thumbnails.
        ProvideImageCacheScope(ImageCacheScope.Gallery) {
            LibraryViewerScreen(
                onDismiss = { navController.popBackStack() },
                onOpenInStudio = { node, exifTransform ->
                    node.uriStorage?.let { StudioEngine.setCurrentNode(it, exifTransform) }
                    navController.navigate(StudioDestination.ROUTE) {
                        popUpTo(navController.graph.startDestinationId) {
                            saveState = true
                        }
                        launchSingleTop = true
                        restoreState = true
                    }
                },
                viewerSession = GalleryCore.viewerSession,
                viewerShowInfo = GalleryCore.viewerShowInfo,
                onSetViewerShowInfo = { GalleryCore.setViewerShowInfo(it) },
            )
        }
    }
}
