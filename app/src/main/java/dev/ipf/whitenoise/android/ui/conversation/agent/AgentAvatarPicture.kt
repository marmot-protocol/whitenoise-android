package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.Dp
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.automaticMediaBlockedFor
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberConversationSenderAvatarPicture

/**
 * The picture MarmotKit stores for agent [pubkeyHex], read the way a message sender's is so an agent surface draws it
 * on its first frame instead of waiting on the profile URL. Null while the agent is not among the chat's identities;
 * the caller then keeps the URL path. A blocked agent never starts an acquisition.
 */
@Composable
internal fun rememberAgentAvatarPicture(
    pubkeyHex: String,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    size: Dp? = null,
): ImageBitmap? =
    key(pubkeyHex) {
        val allowRemoteFetch = !controller.automaticMediaBlockedFor(pubkeyHex)
        rememberConversationSenderAvatarPicture(pubkeyHex, controller, appState, allowRemoteFetch, size)
    }

/** [rememberAgentAvatarPicture] for every overview's agent and [unavailableHex], one picture per agent. */
@Composable
internal fun rememberAgentAvatarPictures(
    overviews: List<AgentOverview>,
    unavailableHex: String?,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
): Map<String, ImageBitmap?> =
    (overviews.map { it.agentPubkeyHex } + listOfNotNull(unavailableHex))
        .distinct()
        .associateWith { rememberAgentAvatarPicture(it, controller, appState) }
