package dev.ipf.whitenoise.android.ui.medialibrary

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.media.FullScreenMediaViewer
import dev.ipf.whitenoise.android.ui.conversation.media.rememberMediaViewerChromeIconProvider
import dev.ipf.whitenoise.android.ui.conversation.media.rememberMediaViewerForwardActions

/** Reconciles the open viewer against the current filtered tiles while history pages settle. */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
@NonRestartableComposable
internal fun SharedLibraryViewer(
    visualTiles: List<SharedMediaTile>,
    viewerSelection: SharedMediaViewerSelection,
    isLoading: Boolean,
    rangeLoading: Boolean,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    onJumpToMessage: (String) -> Unit,
) {
    val viewerChromeIcons = rememberMediaViewerChromeIconProvider()
    val forwardActions = rememberMediaViewerForwardActions(controller, appState)
    val viewerStart = viewerSelection.source
    val viewerPages = remember(visualTiles) { visualTiles.toGalleryViewerPages() }
    val viewerIndex =
        viewerStart?.let { (messageId, attachmentIndex) ->
            viewerPages.indexOfFirst { it.messageIdHex == messageId && it.attachmentIndex == attachmentIndex }
        }
    if (!isLoading && viewerIndex != null && viewerIndex >= 0) {
        FullScreenMediaViewer(
            controller = controller,
            appState = appState,
            pages = viewerPages,
            startIndex = viewerIndex,
            onDismiss = viewerSelection::clear,
            icons = viewerChromeIcons.value,
            forwardActions = forwardActions,
            onGoToMessage = { page ->
                viewerSelection.clear()
                onJumpToMessage(page.messageIdHex)
            },
            onCurrentPageChange = { viewerSelection.select(it.messageIdHex, it.attachmentIndex) },
        )
    }
    LaunchedEffect(rangeLoading, viewerPages, viewerStart) {
        viewerSelection.reconcile(rangeLoading, viewerPages)
    }
}
