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
 * off. A stored All never replaces a mentions-only mode MDK already holds, because another device set it.
 * An entry leaves the Android store only after MDK reports the migrated mode, so a failed read or write, a
 * crash or an unknown account leaves it for the next launch, and a rerun writes the same value again.
 */
internal suspend fun WhiteNoiseAppState.migrateLegacyNotifyModes() {
    chatMutePreferences.pendingModes().forEach { (accountRef, groupIdHex, legacy) ->
        val native = chatMuteRepository.settings(accountRef, groupIdHex).getOrNull() ?: return@forEach
        val target =
            when {
                legacy == ChatNotifyMode.ALL && native.mode != ChatNotificationModeFfi.ALL -> null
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
        val confirmed =
            target == null ||
                chatMuteRepository.setMode(accountRef, groupIdHex, target).getOrNull()?.mode == target
        if (confirmed) {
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

/**
 * Saves one chat category choice. Turning on a non-mention category in a mentions-only chat also moves MDK to
 * All, after saving the chat's other non-mention categories off so only the chosen one starts notifying.
 * Returns whether every write was saved.
 */
@Suppress("ReturnCount") // Each write must succeed before the next one runs.
internal suspend fun WhiteNoiseAppState.saveAlertChoice(
    accountRef: String,
    groupIdHex: String,
    channel: NotificationChannelSpec,
    enabled: Boolean,
    mode: ChatNotifyMode,
): Boolean {
    val preferences = conversationAlertPreferences
    val leavesMentionsOnly = enabled && channel in nonMentionChannels && mode == ChatNotifyMode.MENTIONS_ONLY
    val saved =
        withContext(Dispatchers.IO) {
            (!leavesMentionsOnly || preferences.pinMentionsOnlyDefaults(accountRef, groupIdHex, except = channel)) &&
                preferences.setEnabled(accountRef, groupIdHex, channel, enabled)
        }
    if (!saved) return false
    if (!leavesMentionsOnly) return true
    val all = ChatNotificationModeFfi.ALL
    if (chatMuteRepository.setMode(accountRef, groupIdHex, all).getOrNull()?.mode != all) return false
    return withContext(Dispatchers.IO) { chatMutePreferences.confirmNotifyModeMigrated(accountRef, groupIdHex, null) }
}
