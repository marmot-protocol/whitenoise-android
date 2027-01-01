package dev.ipf.whitenoise.android.ui.chats

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationActivity
import dev.ipf.whitenoise.android.audio.VoiceNoteActivity
import dev.ipf.whitenoise.android.audio.VoiceNoteKey
import dev.ipf.whitenoise.android.audio.chatListActivity
import dev.ipf.whitenoise.android.core.OfficialAccounts
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.KnownAgentAccounts
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.AgentIdentityBadge
import dev.ipf.whitenoise.android.ui.common.LocalKnownAgentAccounts
import dev.ipf.whitenoise.android.ui.common.OfficialVerifiedBadge
import dev.ipf.whitenoise.android.ui.common.isMyAgent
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
    val knownAgentChat = shouldShowChatRowAgentBadge(isDm, avatarAccount, LocalKnownAgentAccounts.current)
    if (knownAgentChat || (isDm && isMyAgent(avatarAccount))) {
        AgentIdentityBadge(avatarAccount, compact = true)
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

/** Reads voice notes passively: drawing the chat list never creates a recorder. */
internal fun WhiteNoiseAppState.chatListVoiceActivity(
    accountRef: String?,
    item: ChatListItem,
): VoiceNoteActivity {
    val account = accountRef ?: return VoiceNoteActivity.None
    return voiceNotes.activity(VoiceNoteKey(account, item.group.groupIdHex))
}

/** The chat's voice note outside the chat: the waveform glyph, red while recording and accent while it waits unsent. */
@Composable
internal fun ChatRowVoiceStatus(activity: VoiceNoteActivity) {
    if (activity == VoiceNoteActivity.None) return
    val recording = activity == VoiceNoteActivity.Recording
    Icon(
        painter = painterResource(R.drawable.ic_voice_note),
        contentDescription =
            stringResource(if (recording) R.string.voice_row_recording else R.string.voice_row_unsent),
        modifier =
            Modifier
                .size(16.dp)
                .testTag(if (recording) "chat.row.voice.recording" else "chat.row.voice.unsent"),
        tint = if (recording) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
    )
}

/** Reads dictation passively: drawing the chat list never creates a speech controller. */
internal fun WhiteNoiseAppState.chatListDictationActivity(
    accountRef: String?,
    item: ChatListItem,
): ConversationDictationActivity? =
    accountRef?.let {
        initializedConversationDictation()?.chatListActivity(it, item.group.groupIdHex)
    }

/** Live dictation marker: the app's dictation mic, red while speech is captured and accent while it becomes text. */
@Composable
internal fun ChatRowDictationStatus(activity: ConversationDictationActivity) {
    val listening = activity == ConversationDictationActivity.Listening
    Icon(
        painter = painterResource(R.drawable.ic_mic),
        contentDescription =
            stringResource(if (listening) R.string.dictation_listening else R.string.dictation_processing),
        modifier =
            Modifier
                .size(16.dp)
                .testTag(if (listening) "chat.row.dictation.listening" else "chat.row.dictation.transcribing"),
        tint = if (listening) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
    )
}
