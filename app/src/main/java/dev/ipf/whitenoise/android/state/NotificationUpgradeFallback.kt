package dev.ipf.whitenoise.android.state

import android.app.NotificationManager
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.whitenoise.android.notifications.ConversationVibrationPattern
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import dev.ipf.whitenoise.android.notifications.conversationShortcutId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The one Android channel read used by an attempt whose app delivery choices have not finished moving. */
internal data class NotificationUpgradeFallback(
    val predecessors: Set<String>,
    val channelId: String?,
    val blocked: Boolean,
)

/** A failed platform read leaves the retry pending. No new channel is created or assumed to allow an alert. */
internal suspend fun WhiteNoiseAppState.readUpgradeFallbackDelivery(
    update: NotificationUpdateFfi,
    predecessors: Set<String>,
    agentFailure: Boolean,
): NotificationUpgradeFallback? =
    withContext(Dispatchers.IO) {
        val category =
            if (agentFailure) {
                NotificationChannelSpec.chatSettingFor(update)
            } else {
                NotificationChannelSpec.forUpdate(update)
            }
        runCatchingCancellable { resolveUpgradeFallbackDelivery(update, predecessors, category) }
            .onFailure { appStateDebug(it) { "chat upgrade notification channel unavailable" } }
            .getOrNull()
    }

/** The chosen successor child wins Android policy. App-level mute and profile checks still read both chat ids. */
private fun WhiteNoiseAppState.resolveUpgradeFallbackDelivery(
    update: NotificationUpdateFfi,
    predecessors: Set<String>,
    channel: NotificationChannelSpec,
): NotificationUpgradeFallback {
    val owner = update.accountRef
    val successorShortcut = conversationShortcutId(owner, update.groupIdHex)
    val usesSharedScope =
        predecessors.isNotEmpty() &&
            successorShortcut != null &&
            conversationNotificationRouting.usesExplicitSharedScope(channel, successorShortcut)
    if (predecessors.isEmpty() || usesSharedScope) {
        return NotificationUpgradeFallback(predecessors, channelId = null, blocked = false)
    }
    val vibration = conversationVibrationPreferences

    fun existing(
        group: String,
        pattern: ConversationVibrationPattern,
        allowDefault: Boolean,
    ) = conversationShortcutId(owner, group)?.let { shortcut ->
        conversationNotificationRouting.existingChild(
            channel,
            shortcut,
            pattern,
            useDefaultVibrationFallback = allowDefault,
        )
    }

    val originalPatterns = predecessors.associateWith { vibration.pattern(owner, it) }
    val explicit = vibration.explicitPattern(owner, update.groupIdHex)
    val inherited = originalPatterns.values.toSet().singleOrNull()
    val selectedPattern = explicit ?: inherited
    // Until the vibration write succeeds, an unselected default child may coexist with the selected copied child.
    val successor = selectedPattern?.let { existing(update.groupIdHex, it, allowDefault = false) }
    val blocked =
        if (successor != null) {
            successor.importance == NotificationManager.IMPORTANCE_NONE
        } else {
            originalPatterns.any { (group, pattern) ->
                existing(group, pattern, allowDefault = true)?.importance == NotificationManager.IMPORTANCE_NONE
            }
        }
    return NotificationUpgradeFallback(predecessors, successor?.id, blocked)
}
