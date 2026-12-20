package dev.ipf.whitenoise.android.ui.conversation.messages

import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.openAccountProfileWith
import dev.ipf.whitenoise.android.state.presentProfileInGroup
import dev.ipf.whitenoise.android.state.profileGroupContextFor

/**
 * Opens [senderHex]'s profile from a message in this conversation (#4892). A group message carries
 * the group context its avatar, sender name and message action share, so that profile can offer the
 * member's last message in this group; a direct message or unresolved sender opens the same
 * ordinary profile as before.
 */
internal fun WhiteNoiseAppState.openSenderProfile(
    controller: ConversationController,
    senderHex: String,
) {
    val groupContext = controller.profileGroupContextFor(senderHex)
    openAccountProfileWith(senderHex) { npub -> presentProfileInGroup(npub, groupContext) }
}
