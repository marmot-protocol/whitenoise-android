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
    val predecessors: NotificationUpgradePredecessors,
    val channelId: String?,
    val blocked: Boolean,
)

/**
 * Confirmed predecessors supply profile aliases and channel choices.
 * Unresolved entries supply final-attempt vetoes.
 */
internal data class NotificationUpgradePredecessors(
    val confirmed: Set<String>,
    val unresolved: Set<String> = emptySet(),
    val hasUnconfirmedRelationship: Boolean = false,
) {
    val vetoes: Set<String> = if (unresolved.isEmpty()) confirmed else confirmed + unresolved

    companion object {
        val None = NotificationUpgradePredecessors(emptySet())
    }
}

/** A failed platform read leaves the retry pending. No new channel is created or assumed to allow an alert. */
internal suspend fun WhiteNoiseAppState.readUpgradeFallbackDelivery(
    update: NotificationUpdateFfi,
    predecessors: NotificationUpgradePredecessors,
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

/** A confirmed replacement can explicitly opt out of its old custom child. */
private fun WhiteNoiseAppState.usesSharedReplacementChannel(
    update: NotificationUpdateFfi,
    predecessors: NotificationUpgradePredecessors,
    channel: NotificationChannelSpec,
): Boolean {
    val shortcut = conversationShortcutId(update.accountRef, update.groupIdHex) ?: return false
    return predecessors.confirmed.isNotEmpty() &&
        conversationNotificationRouting.usesExplicitSharedScope(channel, shortcut)
}

/** Keeps the confirmed successor's channel choice and checks unresolved Android blocks independently. */
private fun WhiteNoiseAppState.resolveUpgradeFallbackDelivery(
    update: NotificationUpdateFfi,
    predecessors: NotificationUpgradePredecessors,
    channel: NotificationChannelSpec,
): NotificationUpgradeFallback {
    val owner = update.accountRef
    val usesSharedScope = usesSharedReplacementChannel(update, predecessors, channel)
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

    val unresolvedBlock =
        predecessors.unresolved.any { group ->
            existing(group, vibration.pattern(owner, group), allowDefault = true)?.importance ==
                NotificationManager.IMPORTANCE_NONE
        }
    if (predecessors.confirmed.isEmpty() || usesSharedScope) {
        val incoming =
            if (predecessors.hasUnconfirmedRelationship && !usesSharedScope) {
                existing(update.groupIdHex, vibration.pattern(owner, update.groupIdHex), allowDefault = true)
            } else {
                null
            }
        val incomingBlocked = incoming?.importance == NotificationManager.IMPORTANCE_NONE
        return NotificationUpgradeFallback(predecessors, incoming?.id, blocked = unresolvedBlock || incomingBlocked)
    }
    val originalPatterns = predecessors.confirmed.associateWith { vibration.pattern(owner, it) }
    val explicit = vibration.explicitPattern(owner, update.groupIdHex)
    val inherited = originalPatterns.values.toSet().singleOrNull()
    val selectedPattern = explicit ?: inherited
    // Until the vibration write succeeds, an unselected default child may coexist with the selected copied child.
    val successor = selectedPattern?.let { existing(update.groupIdHex, it, allowDefault = false) }
    val blocked =
        if (successor != null) {
            successor.importance == NotificationManager.IMPORTANCE_NONE
        } else {
            // A missing vibration child cannot bypass a block on this chat via the shared category.
            // Its default child may veto delivery, but cannot make an unselected channel audible.
            val default = ConversationVibrationPattern.SYSTEM_DEFAULT
            val fallback = if (selectedPattern == default) null else existing(update.groupIdHex, default, false)
            fallback?.importance == NotificationManager.IMPORTANCE_NONE ||
                originalPatterns.any { (group, pattern) ->
                    existing(group, pattern, allowDefault = true)?.importance == NotificationManager.IMPORTANCE_NONE
                }
        }
    return NotificationUpgradeFallback(predecessors, successor?.id, blocked || unresolvedBlock)
}
