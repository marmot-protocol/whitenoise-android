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

    /** Candidate and retry state share one encrypted transaction with the cleanup alias. */
    private fun read(account: String): Map<String, String> {
        val prefix = sha256Hex(account) + ":"
        return store.readAll().filterKeys { it.startsWith(prefix) }.mapKeys { it.key.removePrefix(prefix) }
    }

    /** Include interrupted moves for removal and shortcut presentation, even while a recorder is busy. */
    fun entries(account: String): Map<String, String> =
        synchronized(lock) {
            read(account).mapValues { it.value.removePrefix(PENDING) }
        }

    /** Unverified candidates and interrupted migrations both require a fresh native read on startup. */
    fun pending(account: String): Set<String> =
        synchronized(lock) {
            read(account).filter { (id, value) -> value == id || value.startsWith(PENDING) }.keys
        }

    /** Capture known source ids before a local snapshot can hide the old rows. */
    fun remember(
        account: String,
        ids: Collection<String>,
        stillCurrent: () -> Boolean,
    ) {
        if (ids.isEmpty()) return
        synchronized(lock) {
            val existing = read(account)
            val additions = ids.filterNot(existing::containsKey).associateWith { it }
            if (additions.isNotEmpty() && stillCurrent()) save(account, additions)
        }
    }

    /** Flatten both directions, even when the second retirement finished before the first probe. */
    fun begin(
        account: String,
        old: String,
        head: String,
        stillCurrent: () -> Boolean,
    ): String? =
        synchronized(lock) {
            val entries = read(account)
            val target = entries[head]?.removePrefix(PENDING) ?: head
            if (target == old || !stillCurrent()) return@synchronized null
            val moved =
                entries
                    .filterValues { it.removePrefix(PENDING) == old }
                    .mapValues { if (it.value.startsWith(PENDING)) PENDING + target else target }
            val value = if (entries[old] == target) target else PENDING + target
            if (entries[old] != value || moved.isNotEmpty()) save(account, moved + (old to value))
            target
        }

    /** A late completion must never restore a deleted alias or undo a later replacement. */
    fun complete(
        account: String,
        old: String,
        head: String,
        stillCurrent: () -> Boolean,
    ) {
        synchronized(lock) {
            if (read(account)[old] == PENDING + head && stillCurrent()) save(account, mapOf(old to head))
        }
    }

    /** Write before touching platform resources so a process death cannot orphan a channel. */
    private fun save(
        account: String,
        values: Map<String, String>,
    ) {
        val prefix = sha256Hex(account) + ":"
        check(store.putAllDurably(values.mapKeys { prefix + it.key }))
        revision++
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
            if (retained == all) return@synchronized true
            store.replaceAllDurably(retained).also { if (it) revision++ }
        }

    companion object {
        /** All inventory instances share a file and serialize their writes under [lock]. */
        @Volatile
        var revision = 0L
            private set

        private const val PENDING = "pending/"
        private val lock = Any()
        private val keys = SecureStoreKeyProviderHolder("whitenoise.chat-upgrade-resources")

        /** Robolectric supplies an in-memory key in place of Android Keystore. */
        internal fun installKeyProvider(provider: SecureStoreKeyProvider?) = keys.install(provider)
    }
}

/** Match directory and channel hashes against local groups once, before the native sync starts. */
internal class ChatUpgradeInventory(
    private val context: Context,
    private val drafts: VoiceDraftStore,
) {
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
        stillCurrent: () -> Boolean,
    ) {
        val ids =
            known.filter { id ->
                drafts.chatName(VoiceNoteKey(owner, id)) in names ||
                    groupChannelShortcutIds(owner, listOf(id)).any { it in channels || it in routes }
            }
        ChatUpgradeResources(context).remember(owner, ids + pins[owner].orEmpty(), stillCurrent)
    }
}
