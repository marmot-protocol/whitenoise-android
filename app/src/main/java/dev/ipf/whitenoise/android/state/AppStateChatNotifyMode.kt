package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatNotificationModeFfi
import dev.ipf.whitenoise.android.notifications.ConversationAlertPreferences
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The categories a mentions-only chat keeps silent unless the user turned one on. */
private val nonMentionChannels = ConversationAlertPreferences.supportedChannels - NotificationChannelSpec.MENTIONS

/** Maps MDK's per-chat mode onto the host's display value. */
internal fun ChatNotificationModeFfi.toChatNotifyMode(): ChatNotifyMode =
    when (this) {
        ChatNotificationModeFfi.ALL -> ChatNotifyMode.ALL
        ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY -> ChatNotifyMode.MENTIONS_ONLY
    }

/**
 * Saves each unset non-mention category of one chat as off, so the chat keeps the quiet a mentions-only mode gave
 * it after MDK switches to All. Returns whether every choice was saved.
 */
private fun ConversationAlertPreferences.pinMentionsOnlyDefaults(
    accountRef: String,
    groupIdHex: String,
    except: NotificationChannelSpec? = null,
): Boolean =
    nonMentionChannels
        .filter { it != except && choice(accountRef, groupIdHex, it) == null }
        .all { setEnabled(accountRef, groupIdHex, it, false) }

/**
 * Moves every Android-stored All/Only-mentions choice into MDK's per-chat mode (#5283), for every account.
 *
 * Only-mentions becomes MDK's direct-mentions-only, unless the user had turned on a non-mention category for that
 * chat: MDK would drop those messages, so the chat moves to All and its other non-mention categories are saved
 * off. MDK keeps this mode per device and never syncs it, so nothing else can have set it.
 * An entry leaves the Android store only after MDK reports the migrated mode, so a failed write, a
 * crash or an unknown account leaves it for the next launch, and a rerun writes the same value again.
 */
internal suspend fun WhiteNoiseAppState.migrateLegacyNotifyModes() {
    chatMutePreferences.pendingModes().forEach { (accountRef, groupIdHex, legacy) ->
        val target =
            when {
                legacy != ChatNotifyMode.MENTIONS_ONLY -> ChatNotificationModeFfi.ALL
                !hasEnabledNonMentionChoice(accountRef, groupIdHex) -> ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY
                else -> {
                    val pinned =
                        withContext(Dispatchers.IO) {
                            conversationAlertPreferences.pinMentionsOnlyDefaults(accountRef, groupIdHex)
                        }
                    if (!pinned) return@forEach
                    ChatNotificationModeFfi.ALL
                }
            }
        if (chatMuteRepository.setMode(accountRef, groupIdHex, target).getOrNull()?.mode == target) {
            withContext(Dispatchers.IO) {
                chatMutePreferences.confirmNotifyModeMigrated(accountRef, groupIdHex, legacy)
            }
        }
    }
}

/** Whether the user turned on a non-mention category for this chat. */
private fun WhiteNoiseAppState.hasEnabledNonMentionChoice(
    accountRef: String,
    groupIdHex: String,
): Boolean = nonMentionChannels.any { conversationAlertPreferences.choice(accountRef, groupIdHex, it) == true }

/**
 * The chat's notification mode for display: a choice still waiting to migrate, otherwise MDK's mode. Null when
 * MDK cannot be read.
 */
internal suspend fun WhiteNoiseAppState.conversationNotifyModeOrNull(
    accountRef: String,
    groupIdHex: String,
): ChatNotifyMode? =
    chatMutePreferences.pendingMode(accountRef, groupIdHex)?.takeIf { it == ChatNotifyMode.MENTIONS_ONLY }
        ?: chatMuteRepository
            .settings(accountRef, groupIdHex)
            .getOrNull()
            ?.mode
            ?.toChatNotifyMode()

/** The mode MDK last confirmed for this chat in this process, or null when none was written. */
internal fun WhiteNoiseAppState.lastWrittenNotifyMode(
    accountRef: String,
    groupIdHex: String,
): ChatNotifyMode? = chatMuteRepository.modeWrites.value[accountRef to groupIdHex]?.toChatNotifyMode()

/**
 * Saves one chat category choice. Turning on a non-mention category reads MDK's mode first. In a mentions-only
 * chat it saves the chat's other non-mention categories off, moves MDK to All, and only then saves the choice, so
 * a failed MDK write leaves the switch off. Returns false when any step fails or the mode cannot be read.
 */
@Suppress("ReturnCount") // Each write must succeed before the next one runs.
internal suspend fun WhiteNoiseAppState.saveAlertChoice(
    accountRef: String,
    groupIdHex: String,
    channel: NotificationChannelSpec,
    enabled: Boolean,
): Boolean {
    val preferences = conversationAlertPreferences
    if (enabled && channel in nonMentionChannels) {
        val mode = conversationNotifyModeOrNull(accountRef, groupIdHex) ?: return false
        if (mode == ChatNotifyMode.MENTIONS_ONLY && !leaveMentionsOnly(accountRef, groupIdHex, channel)) return false
    }
    return withContext(Dispatchers.IO) { preferences.setEnabled(accountRef, groupIdHex, channel, enabled) }
}

/** Saves the other non-mention categories off, then moves MDK to All. Returns whether both were confirmed. */
private suspend fun WhiteNoiseAppState.leaveMentionsOnly(
    accountRef: String,
    groupIdHex: String,
    channel: NotificationChannelSpec,
): Boolean {
    val pinned =
        withContext(Dispatchers.IO) {
            conversationAlertPreferences.pinMentionsOnlyDefaults(accountRef, groupIdHex, except = channel)
        }
    val all = ChatNotificationModeFfi.ALL
    return pinned &&
        chatMuteRepository.setMode(accountRef, groupIdHex, all).getOrNull()?.mode == all &&
        withContext(Dispatchers.IO) { chatMutePreferences.confirmNotifyModeMigrated(accountRef, groupIdHex, null) }
}
