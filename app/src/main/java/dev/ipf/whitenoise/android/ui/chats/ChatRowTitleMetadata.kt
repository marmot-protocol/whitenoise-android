package dev.ipf.whitenoise.android.ui.chats

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationActivity
import dev.ipf.whitenoise.android.core.OfficialAccounts
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.KnownAgentAccounts
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.AgentAccountBadge
import dev.ipf.whitenoise.android.ui.common.LocalKnownAgentAccounts
import dev.ipf.whitenoise.android.ui.common.OfficialVerifiedBadge
import dev.ipf.whitenoise.android.ui.group.disappearingMessagesLabel

/** True when a chat list row represents a direct chat with a known AI agent account. */
internal fun shouldShowChatRowAgentBadge(
    isDm: Boolean,
    avatarAccount: String?,
    knownAgents: KnownAgentAccounts,
): Boolean = isDm && knownAgents.contains(avatarAccount)

/**
 * Quiet title-adjacent status markers for a chat row: compact verified and AI agent badges for 1:1 chats,
 * live dictation/voice activity, mute, disappearing timer, and ended membership.
 */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
internal fun ChatRowTitleMetadata(
    item: ChatListItem,
    appState: WhiteNoiseAppState,
    accountRef: String?,
    activeAccountIdHex: String?,
    avatarAccount: String?,
    dictationActivity: ConversationDictationActivity?,
    isMuted: Boolean,
) {
    val isDm = item.isDm()
    if (isDm && OfficialAccounts.isOfficialAccount(avatarAccount)) {
        OfficialVerifiedBadge(compact = true)
    }
    if (shouldShowChatRowAgentBadge(isDm, avatarAccount, LocalKnownAgentAccounts.current)) {
        AgentAccountBadge(compact = true)
    }
    dictationActivity?.let { ChatRowDictationStatus(it) }
    ChatRowVoiceStatus(appState.chatListVoiceActivity(accountRef, item))
    if (isMuted) {
        ChatRowTitleStatus(R.drawable.ic_notifications_off, stringResource(R.string.chat_muted_badge))
    }
    if (item.group.disappearingMessageSecs > 0uL) {
        val duration = disappearingMessagesLabel(item.group.disappearingMessageSecs)
        ChatRowTitleStatus(R.drawable.ic_timer, "${stringResource(R.string.disappearing_messages)}: $duration")
    }
    if (!item.group.pendingConfirmation) {
        chatRowMembershipStatus(item, activeAccountIdHex)?.let { status ->
            ChatRowTitleStatus(R.drawable.ic_logout, stringResource(status))
        }
    }
}

/** Quiet title-adjacent native status marker; descriptions distinguish muted, timed and ended membership. */
@Suppress("FunctionNaming")
@Composable
private fun ChatRowTitleStatus(
    @DrawableRes icon: Int,
    description: String,
) {
    Icon(
        painter = painterResource(icon),
        contentDescription = description,
        modifier = Modifier.size(16.dp),
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
