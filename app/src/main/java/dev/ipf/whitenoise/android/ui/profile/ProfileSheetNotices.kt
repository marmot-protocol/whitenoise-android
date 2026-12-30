package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.Composable
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationNoticeDestination
import dev.ipf.whitenoise.android.state.TransientNotice
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.LocalTopNoticeScope

/**
 * The chat whose own notices a profile shows besides the app-wide ones. A profile opened in [groupChat] shows that
 * chat's on every page, because the shell mounts it beside the chat and covers the chat's place for them, and because
 * the answer to a change made here can come after the user went on to another page. A profile can also show
 * [promotionNotice], which its own promotion in some other group ended with, without adopting that group's notices.
 */
@Composable
internal fun profileNoticeScope(
    appState: WhiteNoiseAppState,
    promotionNotice: TransientNotice?,
    groupChat: ConversationController?,
): ConversationNoticeDestination? {
    val promoted = appState.transientNotice?.takeIf { it === promotionNotice }?.conversation
    val chat = groupChat?.boundAccountRef?.let { ConversationNoticeDestination(it, groupChat.group.groupIdHex) }
    return promoted ?: chat ?: LocalTopNoticeScope.current
}
