package io.github.fotlab.fotlab.navigation.library

import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import io.github.fotlab.fotlab.data.common.FsNodeObject
import io.github.fotlab.fotlab.feature.library.LibraryCore
import io.github.fotlab.fotlab.feature.library.LibraryScreen
import io.github.fotlab.fotlab.filebrowser.FileViewerScreen
import io.github.fotlab.fotlab.feature.studio.StudioEngine
import io.github.fotlab.fotlab.navigation.studio.StudioDestination
import io.github.fotlab.fotlab.ui.ImageCacheScope
import io.github.fotlab.fotlab.ui.ProvideImageCacheScope

/**
 * Route owned by the library feature; the shell only assembles the graph
 * (`FOTLAB-UIXDES-000001` R4).
 */
object LibraryDestination {
    const val ROUTE = "library"
}

/** Full-screen media viewer, opened as its own destination (`FOTLAB-UIXDES`, viewer-as-screen). */
object ViewerDestination {
    const val ROUTE = "library/viewer"
}

/**
 * The feature's single assembly entry point. The shell calls this and never
 * looks inside.
 *
 * [navController] is threaded in so the viewer's "open in Studio" action can switch the
 * bottom navigation to Studio the same way a nav-bar tap would (`FOTLAB-UIXDES`, viewer layout).
 */
fun NavGraphBuilder.libraryGraph(navController: NavHostController) {
    composable(route = LibraryDestination.ROUTE) {
        ProvideImageCacheScope(ImageCacheScope.Library) {
            LibraryScreen(
                onNavigateToStudio = {
                    navController.navigate(StudioDestination.ROUTE) {
                        popUpTo(navController.graph.startDestinationId) {
                            saveState = true
                        }
                        launchSingleTop = true
                        restoreState = true
                    }
                },
                onOpenViewer = { navController.navigate(ViewerDestination.ROUTE) },
            )
        }
    }

    composable(route = ViewerDestination.ROUTE) {
        ProvideImageCacheScope(ImageCacheScope.Library) {
            FileViewerScreen(
                onDismiss = { navController.popBackStack() },
                onOpenInStudio = { node, exifTransform ->
                    // Equivalent to: leave the viewer, switch to Studio (nav bar), and open the
                    // tapped image there (`FOTLAB-UIXDES`, viewer layout). The viewer's EXIF
                    // transform is handed over so Studio's initial rotate/flip matches what was
                    // just on screen; it is identity for Coil-oriented formats.
                    node.uriStorage?.let { StudioEngine.setCurrentNode(it, exifTransform) }
                    navController.navigate(StudioDestination.ROUTE) {
                        popUpTo(navController.graph.startDestinationId) {
                            saveState = true
                        }
                        launchSingleTop = true
                        restoreState = true
                    }
                },
                // The viewer lives in `filebrowser` and has no default session source, so the
                // library injects its own: the taps are written into LibraryCore by the listing.
                viewerSession = LibraryCore.viewerSession,
                viewerShowInfo = LibraryCore.viewerShowInfo,
                onSetViewerShowInfo = { LibraryCore.setViewerShowInfo(it) },
            )
        }
    }
}
