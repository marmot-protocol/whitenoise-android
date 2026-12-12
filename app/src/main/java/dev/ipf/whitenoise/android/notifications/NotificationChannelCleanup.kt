package dev.ipf.whitenoise.android.notifications

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import dev.ipf.whitenoise.android.R
import java.util.WeakHashMap

/*
 * Destructive cleanup of app-owned Android notification channels during Sign Out, Sign Out & Wipe,
 * and local conversation deletion. Routine preference resets still keep dormant OS channels.
 */
internal const val LEGACY_SWEEP_PENDING_KEY = "legacy_conversation_sweep_pending"
internal const val CONVERSATION_CHANNEL_OWNERS_PREFS = "whitenoise.conversation_channel_owners"
private const val CONVERSATION_CHANNEL_INFIX = ":conv:"
private const val VIBRATION_SUFFIX_MARKER = ":vibration:"

/** Tracks owner keys whose latest in-memory mutation has not yet been durably committed to disk. */
private object UncommittedChannelOwners {
    private val byContext = WeakHashMap<Context, MutableSet<String>>()

    fun keys(appContext: Context): MutableSet<String> = byContext.getOrPut(appContext) { mutableSetOf() }

    fun commitOwnerEdit(
        appContext: Context,
        prefs: SharedPreferences,
        ownerKey: String,
        markPending: Boolean = true,
        edit: SharedPreferences.Editor.() -> Unit,
    ): Boolean {
        val uncommitted = keys(appContext)
        if (markPending) uncommitted.add(ownerKey)
        val committed = prefs.edit().apply(edit).commit()
        if (committed) uncommitted.remove(ownerKey)
        return committed
    }
}

/** Returns `profile_messages_v1:<sha256(account)>.`, or null when [accountRef] is blank or untrimmed. */
internal fun profileNotificationChannelAccountPrefix(accountRef: String): String? =
    channelOwnerAccountHash(accountRef)?.let { "${ProfileNotificationChannels.PREFIX}$it." }

/** Resolves the owned conversation shortcut id for [channel], falling back to Android's `conversationId`. */
internal fun conversationChannelShortcutId(channel: NotificationChannel): String? {
    val channelId = channel.id
    val parentId =
        NotificationChannelSpec.entries
            .firstOrNull { channelId.startsWith("${it.id}$CONVERSATION_CHANNEL_INFIX$CONVERSATION_SHORTCUT_PREFIX") }
            ?.id
            ?: LEGACY_AGENT_ACTIVITY_CHANNEL_ID.takeIf {
                channelId.startsWith("$it$CONVERSATION_CHANNEL_INFIX$CONVERSATION_SHORTCUT_PREFIX")
            }
    val fromId =
        parentId?.let {
            channelId
                .removePrefix("$it$CONVERSATION_CHANNEL_INFIX")
                .substringBefore(VIBRATION_SUFFIX_MARKER)
                .takeIf(::isConversationShortcutId)
        }
    return fromId ?: channel.conversationId?.takeIf(::isConversationShortcutId)
}

/** Records a hashed `(account, conversationShortcutId)` link for later destructive channel cleanup. */
internal fun recordConversationChannelOwner(
    context: Context,
    accountRef: String?,
    conversationShortcutId: String,
) {
    recordConversationChannelOwners(context, accountRef, listOf(conversationShortcutId))
}

/** Persists [accountRef]'s owner links and any last-signer sweep intent in one transaction. */
internal fun recordConversationChannelOwners(
    context: Context,
    accountRef: String?,
    conversationShortcutIds: Collection<String>,
    includeUnscopedLegacy: Boolean = false,
): Boolean {
    val ownerKey = channelOwnerAccountHash(accountRef) ?: return false
    val shortcutIds = conversationShortcutIds.filter(::isConversationShortcutId)
    return synchronized(UserEventNotificationGroup.mutationLock) {
        runCatching {
            val appContext = context.applicationContext
            val prefs = appContext.getSharedPreferences(CONVERSATION_CHANNEL_OWNERS_PREFS, Context.MODE_PRIVATE)
            val uncommitted = UncommittedChannelOwners.keys(appContext)
            val owned = prefs.getStringSet(ownerKey, emptySet()).orEmpty()
            if (!includeUnscopedLegacy && ownerKey !in uncommitted && owned.containsAll(shortcutIds)) {
                true
            } else {
                UncommittedChannelOwners.commitOwnerEdit(appContext, prefs, ownerKey) {
                    putStringSet(ownerKey, owned + shortcutIds)
                    if (includeUnscopedLegacy) putStringSet(LEGACY_SWEEP_PENDING_KEY, emptySet())
                }
            }
        }.getOrDefault(false)
    }
}

/** Deletes every `:conv:` notification channel owned by ([accountRef], [groupIdHex]) across all parents. */
internal fun deleteConversationNotificationChannels(
    context: Context,
    accountRef: String,
    groupIdHex: String,
): Boolean {
    val targetShortcutIds = groupChannelShortcutIds(accountRef, listOf(groupIdHex))
    if (targetShortcutIds.isEmpty()) return true
    return synchronized(UserEventNotificationGroup.mutationLock) {
        NotificationChannelWriteGuard.recordConversationCleanup(targetShortcutIds)
        val appContext = context.applicationContext
        val allMatchedDeleted =
            deleteMatchingNotificationChannels(appContext) { conversationChannelShortcutId(it) in targetShortcutIds }
        val ownerKey = channelOwnerAccountHash(accountRef)
        if (allMatchedDeleted && ownerKey != null) {
            runCatching {
                val prefs = appContext.getSharedPreferences(CONVERSATION_CHANNEL_OWNERS_PREFS, Context.MODE_PRIVATE)
                val remaining =
                    prefs
                        .getStringSet(ownerKey, emptySet())
                        .orEmpty()
                        .filterNotTo(mutableSetOf()) { stored ->
                            channelShortcutIdsFromShortcutId(stored).any { it in targetShortcutIds }
                        }
                UncommittedChannelOwners.commitOwnerEdit(appContext, prefs, ownerKey) {
                    if (remaining.isEmpty()) remove(ownerKey) else putStringSet(ownerKey, remaining)
                }
            }
        }
        allMatchedDeleted
    }
}

/** Deletes all `profile_messages_v1:` and `:conv:` notification channels owned by the leaving [accountRef]. */
@Suppress("LongParameterList")
internal fun deleteAccountNotificationChannels(
    context: Context,
    accountRef: String,
    shortcuts: List<ShortcutInfoCompat>,
    accountShortcutIds: Collection<String>,
    includeUnscopedLegacy: Boolean,
    knownGroupIds: Collection<String> = emptySet(),
): Boolean =
    synchronized(UserEventNotificationGroup.mutationLock) {
        val appContext = context.applicationContext
        val prefs =
            runCatching {
                appContext.getSharedPreferences(CONVERSATION_CHANNEL_OWNERS_PREFS, Context.MODE_PRIVATE)
            }.getOrNull()
        val ownerKey = channelOwnerAccountHash(accountRef)
        val leavingShortcutIds = ownerKey?.let { prefs?.storedChannelShortcutIds(it) }.orEmpty().toMutableSet()
        accountShortcutIds.flatMapTo(leavingShortcutIds, ::channelShortcutIdsFromShortcutId)
        val vibrationGroupIds =
            runCatching { ConversationVibrationPreferences(appContext).groupIdsForAccount(accountRef) }
                .getOrDefault(emptySet())
        leavingShortcutIds += groupChannelShortcutIds(accountRef, knownGroupIds + vibrationGroupIds)
        NotificationChannelWriteGuard.recordAccountCleanup(accountRef, includeUnscopedLegacy, leavingShortcutIds)
        val accountScope = conversationShortcutAccountScope(accountRef)
        val otherShortcutIds =
            shortcuts
                .filter { shortcut ->
                    val scope = shortcut.extras?.getString(CONVERSATION_SHORTCUT_ACCOUNT_SCOPE_EXTRA)
                    !scope.isNullOrBlank() && scope != accountScope && isConversationShortcutId(shortcut.id)
                }.flatMapTo(mutableSetOf()) { channelShortcutIdsFromShortcutId(it.id) }
        val leavingProfilePrefix = profileNotificationChannelAccountPrefix(accountRef)
        val allMatchedDeleted =
            deleteMatchingNotificationChannels(appContext) { channel ->
                val convShortcut = conversationChannelShortcutId(channel)
                (leavingProfilePrefix != null && channel.id.startsWith(leavingProfilePrefix)) ||
                    (convShortcut != null && convShortcut in leavingShortcutIds) ||
                    (includeUnscopedLegacy && convShortcut != null && convShortcut !in otherShortcutIds)
            }
        if (prefs != null && ownerKey != null) {
            updateOwnerStoreAfterAccountCleanup(
                appContext = appContext,
                prefs = prefs,
                ownerKey = ownerKey,
                includeUnscopedLegacy = includeUnscopedLegacy,
                leavingShortcutIds = if (allMatchedDeleted) null else leavingShortcutIds,
            )
        }
        allMatchedDeleted
    }

/** Updates or retains the departed account's owner record based on whether channel cleanup succeeded. */
private fun updateOwnerStoreAfterAccountCleanup(
    appContext: Context,
    prefs: SharedPreferences,
    ownerKey: String,
    includeUnscopedLegacy: Boolean,
    leavingShortcutIds: Set<String>?,
) {
    runCatching {
        val pending = leavingShortcutIds != null
        UncommittedChannelOwners.commitOwnerEdit(appContext, prefs, ownerKey, markPending = pending) {
            if (leavingShortcutIds == null) {
                remove(ownerKey)
            } else {
                putStringSet(ownerKey, leavingShortcutIds.mapTo(mutableSetOf(), ::canonicalConversationShortcutId))
            }
            if (includeUnscopedLegacy) putStringSet(LEGACY_SWEEP_PENDING_KEY, emptySet())
        }
    }
}

/** Retries channel deletion for each departed account key in [staleKeys] and removes cleared keys. */
internal fun pruneStaleAccountChannelsAndOwners(
    appContext: Context,
    prefs: SharedPreferences,
    staleKeys: List<String>,
): Boolean {
    val clearedKeys = mutableListOf<String>()
    var allCleared = true
    staleKeys.forEach { staleKey ->
        val staleProfilePrefix = "${ProfileNotificationChannels.PREFIX}$staleKey."
        val staleShortcutIds = prefs.storedChannelShortcutIds(staleKey)
        val deleted =
            deleteMatchingNotificationChannels(appContext) { channel ->
                val convShortcut = conversationChannelShortcutId(channel)
                channel.id.startsWith(staleProfilePrefix) || (convShortcut != null && convShortcut in staleShortcutIds)
            }
        if (deleted) clearedKeys += staleKey else allCleared = false
    }
    val committed =
        if (clearedKeys.isEmpty()) {
            true
        } else {
            val saved = prefs.edit().apply { clearedKeys.forEach(::remove) }.commit()
            if (saved) UncommittedChannelOwners.keys(appContext).removeAll(clearedKeys)
            saved
        }
    return allCleared && committed
}

/** Relabels and deletes every Android notification channel matching [shouldDelete]. */
internal fun deleteMatchingNotificationChannels(
    appContext: Context,
    shouldDelete: (NotificationChannel) -> Boolean,
): Boolean {
    val manager = appContext.getSystemService(NotificationManager::class.java)
    val channels = manager?.let { runCatching { it.notificationChannels.toList() }.getOrNull() }
    return if (manager == null || channels == null) {
        false
    } else {
        val genericName = appContext.getString(R.string.notifications)
        val genericDescription = appContext.getString(R.string.notification_hidden_content)
        channels.filter(shouldDelete).fold(true) { allSucceeded, channel ->
            val deleted =
                runCatching {
                    val redacted =
                        NotificationChannel(channel.id, genericName, channel.importance).apply {
                            description = genericDescription
                        }
                    manager.createNotificationChannel(redacted)
                    manager.deleteNotificationChannel(channel.id)
                }.isSuccess
            allSucceeded && deleted
        }
    }
}

/** Expands all stored conversation shortcut id variants recorded under [ownerKey]. */
internal fun SharedPreferences.storedChannelShortcutIds(ownerKey: String): Set<String> =
    getStringSet(ownerKey, emptySet()).orEmpty().flatMapTo(mutableSetOf(), ::channelShortcutIdsFromShortcutId)

/** Queries all dynamic, cached, and pinned conversation shortcuts for [appContext]. */
internal fun allConversationShortcuts(appContext: Context): List<ShortcutInfoCompat> {
    val flags =
        ShortcutManagerCompat.FLAG_MATCH_DYNAMIC or
            ShortcutManagerCompat.FLAG_MATCH_CACHED or
            ShortcutManagerCompat.FLAG_MATCH_PINNED
    return ShortcutManagerCompat.getShortcuts(appContext, flags).filter { isConversationShortcutId(it.id) }
}
