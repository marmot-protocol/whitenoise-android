package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.OfficialAccounts
import dev.ipf.whitenoise.android.core.conversationHeaderTitle
import dev.ipf.whitenoise.android.core.selectedChatPresentationTitle
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.agent.rememberAgentSessionHeaderTitle

/** The header's name, and the chat's own name the avatar's fallback letter follows, as in the chat list. */
@Immutable
internal data class ConversationHeaderTitles(
    val title: String,
    val avatarTitle: String,
)

/**
 * MDK prepares the conversation title inside the live window; the app's own projection covers the time before the
 * first replacement or a seam with no window. A DM peer's private nickname is Android-owned and outranks both, per
 * [conversationHeaderTitle] (#2766). An agent's session title only changes the header, never the avatar letter.
 */
@Composable
internal fun rememberConversationHeaderTitles(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    groupTitleCopy: GroupTitleCopy,
): ConversationHeaderTitles {
    // A title an agent chooses gets the same brand check as a peer's profile name, so it cannot pose as official.
    val sessionTitle =
        rememberAgentSessionHeaderTitle(appState, controller)?.takeUnless {
            OfficialAccounts.isSuspectedBrandImpersonator(controller.dmNicknamePeerAccount, it)
        }

    fun title(agentSessionTitle: String?) =
        conversationHeaderTitle(
            dmPeerAccountIdHex = controller.dmNicknamePeerAccount,
            contactNickname = appState::contactNickname,
            preparedTitle = selectedChatPresentationTitle(controller.window.header?.selected, groupTitleCopy),
            projectedTitle = { controller.title(groupTitleCopy) },
            agentSessionTitle = agentSessionTitle,
        )
    return ConversationHeaderTitles(title = title(sessionTitle), avatarTitle = title(null))
}
