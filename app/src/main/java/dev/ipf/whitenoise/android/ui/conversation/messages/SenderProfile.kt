package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.runtime.Composable
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.openAccountProfileWith
import dev.ipf.whitenoise.android.state.openingProfile
import dev.ipf.whitenoise.android.state.presentProfileInGroup
import dev.ipf.whitenoise.android.state.profileGroupContextFor
import dev.ipf.whitenoise.android.ui.conversation.share.SharedUser
import dev.ipf.whitenoise.android.ui.conversation.share.UserShareViewAction

/**
 * Opens [senderHex]'s profile from a message in this conversation (#4892). A group message carries
 * the group context its avatar, sender name and message action share, so that profile can offer the
 * member's last message in this group; a direct message or unresolved sender opens the same
 * ordinary profile as before. From an unanswered invitation it stays part of that invitation (#6279).
 */
internal fun WhiteNoiseAppState.openSenderProfile(
    controller: ConversationController,
    senderHex: String,
) {
    val groupContext = controller.profileGroupContextFor(senderHex)
    controller.openingProfile {
        openAccountProfileWith(senderHex) { npub -> presentProfileInGroup(npub, groupContext) }
    }
}

/** Opens a person mentioned in a message or on an event card of this conversation. */
internal fun ConversationController.openMentionedProfile(bech32: String) {
    openingProfile { appState.presentNostrProfile(bech32) }
}

/** Footer content of an npub-only bubble: "View profile" beside the time, opening [user]'s profile. */
internal fun sharedUserFooterAction(
    user: SharedUser,
    controller: ConversationController,
): @Composable () -> Unit =
    {
        UserShareViewAction { controller.openingProfile { controller.appState.presentProfile(user.npub) } }
    }
