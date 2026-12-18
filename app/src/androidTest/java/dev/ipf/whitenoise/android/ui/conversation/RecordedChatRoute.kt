package dev.ipf.whitenoise.android.ui.conversation

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.unit.toSize
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.ChatListBodyFrame
import dev.ipf.whitenoise.android.ui.chats.ChatListTopBar
import dev.ipf.whitenoise.android.ui.chats.ChatRow
import dev.ipf.whitenoise.android.ui.navigation.ConversationRouteAnimatedContent
import dev.ipf.whitenoise.android.ui.navigation.conversationRouteHeaderMotion
import dev.ipf.whitenoise.android.ui.navigation.rememberConversationRouteTransition

/** Uses the measured production row and live chat route on the activity's actual frame clock. */
@Composable
@Suppress("FunctionNaming")
internal fun RecordedChatRoute(
    startOnList: Boolean,
    appState: WhiteNoiseAppState,
    chat: ChatListItem,
    conversation: @Composable (() -> Unit) -> Unit,
) {
    if (!startOnList) {
        conversation {}
        return
    }
    var selected by remember { mutableStateOf<String?>(null) }
    var origin by remember { mutableStateOf<Rect?>(null) }
    BackHandler(enabled = selected != null) { selected = null }
    ConversationRouteAnimatedContent(
        transition = rememberConversationRouteTransition(selected, suppressMotion = false),
        routeForwardDirection = 1,
        suppressMotion = false,
        contentKey = { it ?: "list" },
        activatingBounds = { if (it != null) origin else null },
    ) { destination ->
        if (destination == null) {
            Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                // Keep the row below the chat header's clip throughout the measured handoff.
                Column(Modifier.conversationRouteHeaderMotion()) {
                    ChatListTopBar(
                        appState = appState,
                        searchOpen = false,
                        searchQuery = "",
                        searchFocusRequester = remember { FocusRequester() },
                        onSearchQueryChange = {},
                        onSearchOpen = {},
                        onSearchClose = {},
                        onMic = {},
                        onOpenSettings = {},
                        onSwitchAccount = {},
                    )
                }
                ChatListBodyFrame(ttsTransport = {}, modifier = Modifier.fillMaxSize()) {
                    ChatRow(
                        item = chat,
                        appState = appState,
                        titleOverride = "Motion test chat",
                        rowTestTag = "motion-row",
                        onClick = { selected = "conversation" },
                        onOpenProfile = {},
                        modifier =
                            Modifier.onGloballyPositioned {
                                origin = Rect(it.positionOnScreen(), it.size.toSize())
                            },
                    )
                }
            }
        } else {
            conversation { selected = null }
        }
    }
}
