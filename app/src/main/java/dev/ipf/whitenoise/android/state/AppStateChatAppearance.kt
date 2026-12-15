package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.mutableStateOf
import dev.ipf.whitenoise.android.notifications.ConversationNotificationChannels
import dev.ipf.whitenoise.android.notifications.ConversationVibrationPattern
import dev.ipf.whitenoise.android.notifications.NotificationChannels
import dev.ipf.whitenoise.android.notifications.conversationShortcutId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class AccountActionColorSlot(
    val accountRef: String,
    val theme: BubbleTheme,
)

internal fun WhiteNoiseAppState.actionColorArgb(
    theme: BubbleTheme,
    accountRef: String? = activeAccountRef,
): Long? {
    val account = accountRef?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val slot = AccountActionColorSlot(account, theme)
    return actionColors
        .getOrPut(slot) {
            mutableStateOf(ActionColorPreferences.readColor(preferences, account, theme))
        }.value
}

internal fun WhiteNoiseAppState.updateActionColor(
    theme: BubbleTheme,
    argb: Long?,
) {
    val account = activeAccountRef?.trim()?.takeIf(String::isNotEmpty) ?: return
    ActionColorPreferences.writeColor(preferences, account, theme, argb)
    val color = ActionColorPreferences.readColor(preferences, account, theme)
    actionColors
        .getOrPut(AccountActionColorSlot(account, theme)) { mutableStateOf(color) }
        .value = color
}

/**
 * Local UI preference for the active account's per-group long-message collapse
 * gate (#1180). Default ON preserves the existing Read More behavior for every
 * account/group until the user disables it from that group's details screen.
 */
@Suppress("MaxLineLength")
fun WhiteNoiseAppState.collapseLongMessagesInGroup(groupIdHex: String): Boolean = longMessageCollapseState.collapseLongMessages(activeAccountRef, groupIdHex)

fun WhiteNoiseAppState.updateCollapseLongMessagesInGroup(
    groupIdHex: String,
    enabled: Boolean,
) {
    longMessageCollapseState.updateCollapseLongMessages(activeAccountRef, groupIdHex, enabled)
}

/** Creates the immutable target channel before making it the persisted active choice. */
fun WhiteNoiseAppState.setConversationVibrationPattern(
    groupIdHex: String,
    isDm: Boolean,
    conversationTitle: String,
    pattern: ConversationVibrationPattern,
) {
    val accountRef = activeAccountRef ?: return
    val shortcutId = conversationShortcutId(accountRef, groupIdHex) ?: return
    val canWriteChannel = captureConversationChannelWriteGuard(accountRef, groupIdHex, shortcutId)
    mutationsScope.launch {
        // Channel creation performs NotificationManager Binder calls. Keep
        // them off the UI dispatcher and serialize rapid choices so an
        // older operation cannot overwrite the newest persisted choice.
        conversationVibrationChannelMutex.withLock {
            if (!canWriteChannel()) return@withLock
            val previous = conversationVibrationPreferences.pattern(accountRef, groupIdHex)
            if (previous == pattern) return@withLock
            val activeChannelId =
                withContext(Dispatchers.Default) {
                    runCatchingCancellable {
                        if (!canWriteChannel()) return@runCatchingCancellable null
                        NotificationChannels.ensureChannels(appContext)
                        ConversationNotificationChannels.ensureConversationChannel(
                            context = appContext,
                            parentChannelId = ConversationNotificationChannels.primaryMessageParent(isDm).id,
                            conversationShortcutId = shortcutId,
                            conversationTitle = conversationTitle,
                            vibrationPattern = pattern,
                            sourceVibrationPattern = previous,
                            groupIdHex = groupIdHex,
                            accountRef = accountRef,
                            isWriteAllowed = canWriteChannel,
                        )
                    }.onFailure { error ->
                        appStateDebug(error) {
                            "conversation vibration channel failed group=${groupIdHex.take(8)}"
                        }
                    }.getOrNull()
                }
            // Never persist an app-only value when Android could not create
            // the channel that future posts and settings links need.
            if (activeChannelId != null && canWriteChannel()) {
                conversationVibrationPreferences.setPattern(accountRef, groupIdHex, pattern)
            }
        }
    }
}
