package dev.ipf.whitenoise.android.ui.medialibrary

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.media.ConversationMediaViewerPage

/**
 * Builds conversation media viewer pages only while a media viewer host is mounted, avoiding
 * whole-timeline media scans on chat open and ordinary timeline updates.
 */
@Composable
internal fun rememberConversationViewerPages(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    myAccountId: String? = appState.activeAccount?.accountIdHex,
): List<ConversationMediaViewerPage> {
    val visuals = rememberSharedMediaTilesState(controller, appState, myAccountId).value.visuals
    return remember(visuals) { visuals.toConversationViewerPages() }
}
