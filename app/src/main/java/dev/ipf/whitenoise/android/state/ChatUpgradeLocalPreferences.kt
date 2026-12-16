package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import dev.ipf.whitenoise.android.translation.TRANSLATION_CHAT_KEY_PREFIX
import dev.ipf.whitenoise.android.translation.TRANSLATION_PREFERENCES_LOCK
import dev.ipf.whitenoise.android.translation.TRANSLATION_PREFERENCES_NAME
import dev.ipf.whitenoise.android.ui.conversation.WAVE_DISMISSAL_PREFERENCES_LOCK
import dev.ipf.whitenoise.android.ui.conversation.WAVE_DISMISSAL_PREFERENCES_NAME
import kotlinx.coroutines.sync.withLock

/**
 * Moves the remaining device-local per-chat preferences across an MLS group upgrade (#5402) without clobbering newer
 * choices already saved on [target]. Keystore-backed stores throw if unavailable so [ChatUpgradeResources] retries.
 */
internal suspend fun WhiteNoiseAppState.moveRemainingChatPreferences(
    account: String,
    previousId: String,
    target: String,
) {
    var firstFailure: Throwable? = null
    val steps: List<suspend () -> Unit> =
        listOf(
            { moveChatBubbleColors(account, previousId, target) },
            { longMessageCollapseState.moveGroup(account, previousId, target) },
            { agentMessageTargetPreferences.moveGroup(account, previousId, target) },
            { moveWaveHiDismissals(appContext, account, previousId, target) },
            { moveTranslationChoices(appContext, account, previousId, target) },
            { moveHiddenMessagesForGroup(account, previousId, target) },
            { notificationProfiles.moveAllowedChat(account, previousId, target) },
        )
    for (step in steps) {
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
    return BubbleColorPreferences.chatGroupIds(preferences, owner) +
        LongMessageCollapsePreferences.chatGroupIds(preferences, owner) +
        WideGroupMessagesPreferences.chatGroupIds(preferences, owner) +
        agentMessageTargetPreferences.chatGroupIds(owner) +
        waveHiDismissalGroupIds(appContext, owner) +
        translationChoiceGroupIds(appContext, owner) +
        hiddenIds
}

private fun WhiteNoiseAppState.moveChatBubbleColors(
    account: String,
    previousId: String,
    target: String,
) {
    BubbleSide.entries.forEach { side -> moveChatBubbleColorSide(account, previousId, target, side) }
}

private fun WhiteNoiseAppState.moveChatBubbleColorSide(
    account: String,
    previousId: String,
    target: String,
    side: BubbleSide,
) {
    val oldKey = BubbleColorPreferences.chatKey(account, previousId, side)
    val newKey = BubbleColorPreferences.chatKey(account, target, side)
    val movable = oldKey != null && newKey != null && oldKey != newKey
    if (!movable) return
    synchronized(chatBubbleColorMutationLock) {
        if (!preferences.contains(oldKey)) return
        val oldColor = BubbleColorPreferences.readChatColor(preferences, account, previousId, side)
        val hasNew = preferences.contains(newKey)
        val editor = preferences.edit().remove(oldKey)
        if (!hasNew && oldColor != null) editor.putLong(newKey, oldColor)
        check(editor.commit()) { "bubble color move not saved" }
        chatBubbleColors.remove(oldKey)
        if (!hasNew && oldColor != null) {
            chatBubbleColors.getOrPut(newKey) { mutableStateOf(oldColor) }.value = oldColor
        }
    }
}

/** Moves wave-hi dismissal markers across an MLS group upgrade without overwriting newer choices on [currentId]. */
internal fun moveWaveHiDismissals(
    context: Context,
    account: String,
    previousId: String,
    currentId: String,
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
        val editor = preferences.edit()
        matching.forEach { (oldKey, value) ->
            val messageId = oldKey.removePrefix(prefix).substringAfter(':')
            val newKey = "$prefix$currentId:$messageId"
            if ((value as? Boolean) == true && !preferences.contains(newKey)) editor.putBoolean(newKey, true)
            editor.remove(oldKey)
        }
        check(editor.commit()) { "wave dismissal move not saved" }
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
        val editor = preferences.edit()
        matching.forEach { (oldKey, value) ->
            val suffix = translationChatGroupAndSuffix(oldKey.removePrefix(prefix))?.second.orEmpty()
            val newKey = "$prefix$currentId$suffix"
            if (!preferences.contains(newKey) && value is String) editor.putString(newKey, value)
            editor.remove(oldKey)
        }
        check(editor.commit()) { "translation choice move not saved" }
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
        val separate = SCOPED_SETTINGS_MIGRATIONS.values.distinct().filter { it.legacyFile != null }
        val imported = migrateScopedSettings(migrations = separate)
        if (imported.isFailure) return@withLock imported
        scopedSettings.moveChat(settingOwner, previousId, currentId, SCOPED_SETTINGS_MIGRATIONS, current)
    }
}
