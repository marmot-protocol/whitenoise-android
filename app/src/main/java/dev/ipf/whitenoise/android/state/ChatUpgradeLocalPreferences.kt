package dev.ipf.whitenoise.android.state

import android.content.Context
import dev.ipf.whitenoise.android.notifications.copyUpgradedChannels
import dev.ipf.whitenoise.android.translation.TRANSLATION_CHAT_KEY_PREFIX
import dev.ipf.whitenoise.android.translation.TRANSLATION_PREFERENCES_LOCK
import dev.ipf.whitenoise.android.translation.TRANSLATION_PREFERENCES_NAME
import dev.ipf.whitenoise.android.ui.conversation.WAVE_DISMISSAL_PREFERENCES_LOCK
import dev.ipf.whitenoise.android.ui.conversation.WAVE_DISMISSAL_PREFERENCES_NAME
import kotlinx.coroutines.sync.withLock

/** Move the choices required for the first post, independently of folders and other local display settings. */
internal fun WhiteNoiseAppState.moveChatDeliveryChoices(
    account: String,
    previousId: String,
    target: String,
    current: () -> Boolean,
    notificationChoicesReady: (String) -> Unit,
): ChatUpgradeDelivery {
    val platformMoved =
        runCatchingCancellable {
            appContext.copyUpgradedChannels(account, previousId, target, conversationNotificationRouting, current)
        }.onFailure { appStateDebug(it) { "chat platform upgrade pending" } }.isSuccess
    if (!current()) return ChatUpgradeDelivery(platformMoved = false, profileFailure = null)
    chatMutePreferences.moveNotifyMode(account, previousId, target, current)
    conversationAlertPreferences.moveAlertChoices(account, previousId, target, current)
    if (platformMoved) {
        // Fallback still needs the old selection to find the selected Android child until its copy exists.
        conversationVibrationPreferences.moveVibrationPattern(account, previousId, target, current)
    }
    memberMutePreferences.moveMemberMutes(account, previousId, target, current)
    val profileFailure =
        runCatchingCancellable { notificationProfiles.moveAllowedChat(account, previousId, target, current) }
            .exceptionOrNull()
    if (platformMoved && profileFailure == null && current()) notificationChoicesReady(target)
    return ChatUpgradeDelivery(platformMoved, profileFailure)
}

/**
 * Moves the remaining device-local per-chat preferences across an MLS group upgrade (#5402) without clobbering newer
 * choices already saved on [target]. Keystore-backed stores throw if unavailable so [ChatUpgradeResources] retries.
 */
internal suspend fun WhiteNoiseAppState.moveRemainingChatPreferences(
    account: String,
    previousId: String,
    target: String,
    stillCurrent: () -> Boolean,
) {
    var firstFailure: Throwable? = null
    val steps: List<suspend () -> Unit> =
        listOf(
            { agentMessageTargetPreferences.moveGroup(account, previousId, target, stillCurrent) },
            { moveWaveHiDismissals(appContext, account, previousId, target, stillCurrent) },
            { moveTranslationChoices(appContext, account, previousId, target, stillCurrent) },
            { moveHiddenMessagesForGroup(account, previousId, target, stillCurrent) },
        )
    for (step in steps) {
        if (!stillCurrent()) break
        val failure = runCatchingCancellable { step() }.exceptionOrNull()
        if (failure != null && firstFailure == null) firstFailure = failure
    }
    firstFailure?.let { throw it }
}

/** Enumerates groups that hold any of the remaining device-local per-chat preferences for [owner]. */
internal fun WhiteNoiseAppState.remainingChatPreferenceIds(
    owner: String,
    inventoryUnavailable: () -> Unit = {},
): Set<String> {
    val hiddenIds =
        runCatching {
            MessageHidePreferences
                .accountKeyPrefix(owner)
                ?.let(hiddenMessagesStore::groupIdsForAccount)
                .orEmpty()
        }.onFailure { inventoryUnavailable() }.getOrDefault(emptySet())
    return LegacyBubbleColors.chatGroupIds(preferences.all, owner) +
        LongMessageCollapsePreferences.chatGroupIds(preferences, owner) +
        WideGroupMessagesPreferences.chatGroupIds(preferences, owner) +
        agentMessageTargetPreferences.chatGroupIds(owner) +
        waveHiDismissalGroupIds(appContext, owner) +
        translationChoiceGroupIds(appContext, owner) +
        hiddenIds
}

/** Moves wave-hi dismissal markers across an MLS group upgrade without overwriting newer choices on [currentId]. */
internal fun moveWaveHiDismissals(
    context: Context,
    account: String,
    previousId: String,
    currentId: String,
    stillCurrent: () -> Boolean = { true },
) {
    val invalid =
        account.isBlank() ||
            previousId.isBlank() ||
            currentId.isBlank() ||
            previousId.equals(currentId, ignoreCase = true)
    if (invalid) return
    val preferences =
        context.applicationContext.getSharedPreferences(WAVE_DISMISSAL_PREFERENCES_NAME, Context.MODE_PRIVATE)
    val prefix = "${account.length}:$account:"
    synchronized(WAVE_DISMISSAL_PREFERENCES_LOCK) {
        val matching =
            preferences.all.entries.filter { (key, _) ->
                key.startsWith(prefix) &&
                    key.removePrefix(prefix).let { rest ->
                        rest.contains(':') && rest.substringBefore(':').equals(previousId, ignoreCase = true)
                    }
            }
        if (matching.isEmpty()) return
        val previous = matching.associate { it.toPair() }.toMutableMap()
        val editor = preferences.edit()
        matching.forEach { (oldKey, value) ->
            val messageId = oldKey.removePrefix(prefix).substringAfter(':')
            val newKey = "$prefix$currentId:$messageId"
            if ((value as? Boolean) == true && !preferences.contains(newKey)) {
                previous[newKey] = null
                editor.putBoolean(newKey, true)
            }
            editor.remove(oldKey)
        }
        if (!stillCurrent()) return
        if (!editor.commit()) {
            preferences.restoreScopedPreferenceValues(previous)
            error("wave dismissal move not saved")
        }
    }
}

/** Returns group IDs with stored wave-hi dismissal entries for [account]. */
internal fun waveHiDismissalGroupIds(
    context: Context,
    account: String,
): Set<String> {
    if (account.isBlank()) return emptySet()
    val preferences =
        context.applicationContext.getSharedPreferences(WAVE_DISMISSAL_PREFERENCES_NAME, Context.MODE_PRIVATE)
    val prefix = "${account.length}:$account:"
    return synchronized(WAVE_DISMISSAL_PREFERENCES_LOCK) {
        preferences.all.keys
            .filter { it.startsWith(prefix) }
            .mapNotNullTo(mutableSetOf()) { key ->
                val rest = key.removePrefix(prefix)
                rest.substringBefore(':', "").takeIf { rest.contains(':') && it.isNotBlank() }
            }
    }
}

/** Moves per-chat translation override, incoming target and outgoing target across an MLS group upgrade. */
internal fun moveTranslationChoices(
    context: Context,
    account: String,
    previousId: String,
    currentId: String,
    stillCurrent: () -> Boolean = { true },
) {
    val invalid =
        account.isBlank() ||
            previousId.isBlank() ||
            currentId.isBlank() ||
            previousId.equals(currentId, ignoreCase = true)
    if (invalid) return
    val preferences =
        context.applicationContext.getSharedPreferences(TRANSLATION_PREFERENCES_NAME, Context.MODE_PRIVATE)
    val prefix = "$TRANSLATION_CHAT_KEY_PREFIX${account.length}:$account:"
    synchronized(TRANSLATION_PREFERENCES_LOCK) {
        val matching =
            preferences.all.entries.filter { (key, _) ->
                key.startsWith(prefix) &&
                    translationChatGroupAndSuffix(key.removePrefix(prefix))
                        ?.first
                        ?.equals(previousId, ignoreCase = true) == true
            }
        if (matching.isEmpty()) return
        val previous = matching.associate { it.toPair() }.toMutableMap()
        val editor = preferences.edit()
        matching.forEach { (oldKey, value) ->
            val suffix = translationChatGroupAndSuffix(oldKey.removePrefix(prefix))?.second.orEmpty()
            val newKey = "$prefix$currentId$suffix"
            if (!preferences.contains(newKey) && value is String) {
                previous[newKey] = null
                editor.putString(newKey, value)
            }
            editor.remove(oldKey)
        }
        if (!stillCurrent()) return
        if (!editor.commit()) {
            preferences.restoreScopedPreferenceValues(previous)
            error("translation choice move not saved")
        }
    }
}

/** Returns group IDs with any per-chat translation preference stored for [account]. */
internal fun translationChoiceGroupIds(
    context: Context,
    account: String,
): Set<String> {
    if (account.isBlank()) return emptySet()
    val preferences =
        context.applicationContext.getSharedPreferences(TRANSLATION_PREFERENCES_NAME, Context.MODE_PRIVATE)
    val prefix = "$TRANSLATION_CHAT_KEY_PREFIX${account.length}:$account:"
    return synchronized(TRANSLATION_PREFERENCES_LOCK) {
        preferences.all.keys
            .filter { it.startsWith(prefix) }
            .mapNotNullTo(mutableSetOf()) { key -> translationChatGroupAndSuffix(key.removePrefix(prefix))?.first }
    }
}

private fun translationChatGroupAndSuffix(rest: String): Pair<String, String>? {
    val suffix =
        when {
            rest.endsWith(":target") -> ":target"
            rest.endsWith(":outgoing") -> ":outgoing"
            else -> ""
        }
    val group = rest.removeSuffix(suffix)
    return group.takeIf { it.isNotBlank() && ':' !in it }?.let { it to suffix }
}

/**
 * Moves [owner]'s settings for chat [previousId] to its verified MLS successor [currentId], with any pending legacy
 * choice for that chat, in one commit. Earlier saves finish first, so a queued save to the old chat is carried too.
 * Settings whose legacy keys live in a separate file import first, because the move reads legacy keys only from the
 * main file; a choice waiting there would otherwise be neither carried nor seen as the successor's own. A failed
 * import leaves the upgrade pending. The caller holds the local delete lock, which always comes before
 * [ScopedSettingsStore.saveOrder].
 */
internal suspend fun WhiteNoiseAppState.moveChatSettings(
    owner: ChatUpgradeOwner,
    previousId: String,
    currentId: String,
    current: () -> Boolean,
): Result<Unit> {
    val settingOwner = SettingOwner(owner.label, owner.accountId)
    return scopedSettings.saveOrder.withLock {
        if (!current()) return@withLock Result.success(Unit)
        val separate = SCOPED_SETTINGS_MIGRATIONS.values.distinct().filter { it.legacyFile != null }
        val imported = migrateScopedSettings(migrations = separate)
        if (imported.isFailure) return@withLock imported
        scopedSettings.moveChat(settingOwner, previousId, currentId, SCOPED_SETTINGS_MIGRATIONS, current)
    }
}
