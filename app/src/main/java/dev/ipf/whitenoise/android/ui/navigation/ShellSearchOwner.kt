package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import dev.ipf.whitenoise.android.ui.chats.SearchNavigationOwner
import dev.ipf.whitenoise.android.ui.conversation.ConversationSurfaceState

/** One callback that always reads the latest search owner, so an opening chat gives the chat list no new input. */
@Composable
internal fun MainShellStateHolder.rememberSearchOwner(
    shellGeneration: () -> Long?,
    globalSearch: MainShellGlobalSearchStateHolder,
    surface: ConversationSurfaceState,
): () -> SearchNavigationOwner? {
    val latestOwner by rememberUpdatedState { shellNavigator.searchOwner(shellGeneration(), globalSearch, surface) }
    return remember { { latestOwner() } }
}
