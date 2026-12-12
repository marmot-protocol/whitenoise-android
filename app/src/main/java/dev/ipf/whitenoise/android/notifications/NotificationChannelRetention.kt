package dev.ipf.whitenoise.android.notifications

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat

private const val SHA256_HEX_LENGTH = 64

/** Records the departing [accountRef]'s conversation channels for [groupIds] before native revocation. */
internal fun recordDepartingConversationChannelOwners(
    context: Context,
    accountRef: String,
    groupIds: Collection<String>,
    includeUnscopedLegacy: Boolean = false,
): Boolean {
    val shortcutIds = groupChannelShortcutIds(accountRef, groupIds).mapTo(HashSet(), ::canonicalConversationShortcutId)
    return recordConversationChannelOwners(context, accountRef, shortcutIds, includeUnscopedLegacy)
}

/**
 * Reports whether Android currently holds any `:conv:` notification channel unaccounted for by
 * existing owner records, scoped shortcuts, or [accountRef]'s captured [knownGroupIds].
 */
internal fun hasUnaccountedConversationNotificationChannels(
    context: Context,
    accountRef: String,
    knownGroupIds: Collection<String>,
): Boolean =
    synchronized(UserEventNotificationGroup.mutationLock) {
        runCatching {
            val appContext = context.applicationContext
            val manager = appContext.getSystemService(NotificationManager::class.java)
            val convShortcutIds = manager?.notificationChannels?.mapNotNull(::conversationChannelShortcutId)
            when {
                convShortcutIds == null -> true
                convShortcutIds.isEmpty() -> false
                else -> {
                    val ownerEntries =
                        appContext
                            .getSharedPreferences(CONVERSATION_CHANNEL_OWNERS_PREFS, Context.MODE_PRIVATE)
                            .all
                    val accountedIds =
                        accountedConversationShortcutIds(appContext, ownerEntries, accountRef, knownGroupIds)
                    convShortcutIds.any { it !in accountedIds }
                }
            }
        }.getOrDefault(true)
    }

private fun accountedConversationShortcutIds(
    appContext: Context,
    ownerEntries: Map<String, *>,
    accountRef: String,
    knownGroupIds: Collection<String>,
): Set<String> =
    buildSet {
        ownerEntries.forEach { (key, value) ->
            if (key != LEGACY_SWEEP_PENDING_KEY) {
                (value as? Set<*>)
                    ?.filterIsInstance<String>()
                    ?.flatMapTo(this, ::channelShortcutIdsFromShortcutId)
            }
        }
        addAll(groupChannelShortcutIds(accountRef, knownGroupIds))
        runCatching { allConversationShortcuts(appContext) }
            .getOrDefault(emptyList())
            .filter { !it.extras?.getString(CONVERSATION_SHORTCUT_ACCOUNT_SCOPE_EXTRA).isNullOrBlank() }
            .flatMapTo(this) { channelShortcutIdsFromShortcutId(it.id) }
    }

/**
 * Retains conversation-channel owner records only for [retainedAccountRefs], retrying channel cleanup
 * for departed accounts and sweeping orphan profile/conversation channels and departed shortcuts.
 */
internal fun retainConversationChannelOwners(
    context: Context,
    retainedAccountRefs: Collection<String>,
    signingAccountRemains: Boolean = retainedAccountRefs.isNotEmpty(),
    canRetain: () -> Boolean = { true },
): Boolean {
    val retainedKeys = retainedAccountRefs.mapNotNull(::channelOwnerAccountHash).toSet()
    val retainedScopes = retainedAccountRefs.mapNotNullTo(HashSet(), ::conversationShortcutAccountScope)
    return synchronized(UserEventNotificationGroup.mutationLock) {
        canRetain().not() ||
            retainLocked(context.applicationContext, retainedKeys, retainedScopes, signingAccountRemains)
    }
}

private fun retainLocked(
    appContext: Context,
    retainedKeys: Set<String>,
    retainedScopes: Set<String>,
    signingAccountRemains: Boolean,
): Boolean {
    val prefs = appContext.getSharedPreferences(CONVERSATION_CHANNEL_OWNERS_PREFS, Context.MODE_PRIVATE)
    val sweepPending = prefs.contains(LEGACY_SWEEP_PENDING_KEY)
    val staleKeys = prefs.all.keys.filter { key -> key !in retainedKeys && key != LEGACY_SWEEP_PENDING_KEY }
    val ownersPruned = staleKeys.isEmpty() || pruneStaleAccountChannelsAndOwners(appContext, prefs, staleKeys)
    val retainedIds = retainedKeys.flatMapTo(HashSet(), prefs::storedChannelShortcutIds)
    val sweepUnowned = !signingAccountRemains && (retainedKeys.isEmpty() || sweepPending)
    val departedShortcuts =
        runCatching { departedAccountShortcuts(appContext, retainedScopes, sweepUnowned) }.getOrNull()
    val departedIds = departedShortcuts.orEmpty().flatMapTo(HashSet()) { channelShortcutIdsFromShortcutId(it.id) }
    val orphansDeleted =
        deleteMatchingNotificationChannels(appContext) { channel ->
            isOrphanProfileChannel(channel, retainedKeys) ||
                isOrphanConversationChannel(channel, departedIds, retainedIds, sweepUnowned)
        }
    val shortcutsRemoved =
        orphansDeleted &&
            departedShortcuts != null &&
            runCatching { removeDepartedShortcuts(appContext, departedShortcuts) }.isSuccess
    val complete = ownersPruned && shortcutsRemoved
    return if (complete && sweepPending && sweepUnowned) {
        runCatching { prefs.edit().remove(LEGACY_SWEEP_PENDING_KEY).commit() }.getOrDefault(false)
    } else {
        complete
    }
}

private fun isOrphanConversationChannel(
    channel: NotificationChannel,
    departedIds: Set<String>,
    retainedIds: Set<String>,
    sweepUnowned: Boolean,
): Boolean {
    val convShortcut = conversationChannelShortcutId(channel) ?: return false
    return convShortcut in departedIds || (sweepUnowned && convShortcut !in retainedIds)
}

private fun isOrphanProfileChannel(
    channel: NotificationChannel,
    retainedKeys: Set<String>,
): Boolean {
    val rest = channel.id.removePrefix(ProfileNotificationChannels.PREFIX)
    val accountHash = rest.substringBefore('.', missingDelimiterValue = "")
    return rest != channel.id && accountHash.length == SHA256_HEX_LENGTH && accountHash !in retainedKeys
}

private fun departedAccountShortcuts(
    appContext: Context,
    retainedScopes: Set<String>,
    includeUnscopedLegacy: Boolean,
): List<ShortcutInfoCompat> =
    allConversationShortcuts(appContext).filter { shortcut ->
        val scope = shortcut.extras?.getString(CONVERSATION_SHORTCUT_ACCOUNT_SCOPE_EXTRA)
        if (scope.isNullOrBlank()) includeUnscopedLegacy else scope !in retainedScopes
    }

private fun removeDepartedShortcuts(
    appContext: Context,
    shortcuts: List<ShortcutInfoCompat>,
) {
    if (shortcuts.isEmpty()) return
    val ids = shortcuts.map { it.id }
    val pinned = shortcuts.filter { it.isPinned }
    if (pinned.isNotEmpty()) {
        val redacted = pinned.map { genericNotificationShortcut(appContext, it) }
        check(ConversationShortcutWrites.update(appContext, redacted)) { "Could not redact retired shortcuts" }
        ShortcutManagerCompat.disableShortcuts(appContext, pinned.map { it.id }, "")
    }
    ShortcutManagerCompat.removeDynamicShortcuts(appContext, ids)
    ShortcutManagerCompat.removeLongLivedShortcuts(appContext, ids)
}
