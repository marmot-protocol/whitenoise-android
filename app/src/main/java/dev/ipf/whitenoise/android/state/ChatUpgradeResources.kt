package dev.ipf.whitenoise.android.state

import android.app.NotificationManager
import android.content.Context
import dev.ipf.whitenoise.android.audio.VoiceDraftStore
import dev.ipf.whitenoise.android.audio.VoiceNoteKey
import dev.ipf.whitenoise.android.notifications.ConversationNotificationRouting
import dev.ipf.whitenoise.android.notifications.conversationChannelShortcutId
import dev.ipf.whitenoise.android.notifications.groupChannelShortcutIds
import dev.ipf.whitenoise.android.notifications.pinnedGroupIds
import dev.ipf.whitenoise.android.notifications.sha256Hex

/**
 * Reconciliation inventory for resources whose paths or platform ids are one-way hashes.
 * A candidate authorizes only an MDK read. Launcher taps still need their original verifier
 * and a native lookup. Retain their old ids so deleting the head also revokes earlier pins.
 */
internal class ChatUpgradeResources(
    private val context: Context,
) {
    private val store =
        KeystoreSecureStore(
            context.applicationContext,
            "chat_upgrade_resources.keystore",
            keys.current,
            rollbackOnFailedCommit = true,
        )

    /** Read only this account's encrypted inventory, including any incomplete move. */
    fun entries(account: String): Map<String, String> =
        synchronized(lock) {
            val prefix = sha256Hex(account) + ":"
            store.readAll().filterKeys { it.startsWith(prefix) }.mapKeys { it.key.removePrefix(prefix) }
        }

    /** Capture known source ids before a local snapshot can hide the old rows. */
    fun remember(
        account: String,
        ids: Collection<String>,
    ) {
        if (ids.isEmpty()) return
        synchronized(lock) {
            val existing = entries(account)
            val additions = ids.filterNot(existing::containsKey).associateWith { it }
            if (additions.isNotEmpty()) save(account, additions)
        }
    }

    /** Flatten previous moves for cleanup. Never use this index to grant access to the destination. */
    fun record(
        account: String,
        old: String,
        head: String,
    ) {
        synchronized(lock) {
            val entries = entries(account)
            if (entries[old] == head) return
            val moved = entries.filterValues { it == old }.mapValues { head } + (old to head)
            save(account, moved)
        }
    }

    /** Write before touching platform resources so a process death cannot orphan a channel. */
    private fun save(
        account: String,
        values: Map<String, String>,
    ) {
        val prefix = sha256Hex(account) + ":"
        check(store.putAllDurably(values.mapKeys { prefix + it.key }))
    }

    /** Include every old launcher id still targeting this conversation. */
    fun predecessors(
        account: String,
        head: String,
    ): Set<String> = entries(account).filterValues { it == head }.keys - head

    /** Remove inventory only after all corresponding platform resources are gone. */
    fun forget(
        account: String,
        ids: Set<String>,
    ): Boolean {
        val prefix = sha256Hex(account) + ":"
        return remove { it.startsWith(prefix) && it.removePrefix(prefix) in ids }
    }

    /** Account cleanup shares the alert preference owner and its hash-scoped deletion predicate. */
    fun remove(predicate: (String) -> Boolean): Boolean =
        synchronized(lock) {
            val all = store.readAll()
            val retained = all.filterKeys { !predicate(it) }
            retained == all || store.replaceAllDurably(retained)
        }

    companion object {
        private val lock = Any()
        private val keys = SecureStoreKeyProviderHolder("whitenoise.chat-upgrade-resources")

        /** Robolectric supplies an in-memory key in place of Android Keystore. */
        internal fun installKeyProvider(provider: SecureStoreKeyProvider?) = keys.install(provider)
    }
}

/** Match directory and channel hashes against local groups once, before the native sync starts. */
internal class ChatUpgradeInventory(
    private val context: Context,
) {
    private val drafts = VoiceDraftStore(context.noBackupFilesDir.resolve("voice-drafts"))
    private val names = drafts.draftDirectories()
    private val channels =
        context
            .getSystemService(NotificationManager::class.java)
            ?.notificationChannels
            .orEmpty()
            .mapNotNullTo(hashSetOf(), ::conversationChannelShortcutId)
    private val pins = runCatching { context.pinnedGroupIds() }.getOrDefault(emptyMap())
    private val routes =
        ConversationNotificationRouting(context)
            .state.value.keys
            .mapTo(hashSetOf()) { it.shortcutId }

    /** Avoid reading every account's chat list on installations with no platform state. */
    fun needsIds(): Boolean = channels.isNotEmpty() || names.isNotEmpty() || routes.isNotEmpty()

    /** Recover old ids without treating the presence of a matching hash as a trusted redirect. */
    fun remember(
        owner: String,
        known: Collection<String>,
    ) {
        val ids =
            known.filter { id ->
                drafts.chatName(VoiceNoteKey(owner, id)) in names ||
                    groupChannelShortcutIds(owner, listOf(id)).any { it in channels || it in routes }
            }
        ChatUpgradeResources(context).remember(owner, ids + pins[owner].orEmpty())
    }
}
