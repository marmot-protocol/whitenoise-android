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
            cacheReads = true,
            rollbackOnFailedCommit = true,
        )

    /** Platform aliases follow the latest head. Deferred draft writes follow their own journal destination. */
    fun entries(
        account: String,
        followPendingAliases: Boolean = true,
    ): Map<String, String> =
        synchronized(lock) {
            val entries = store.accountEntries(account)
            entries.mapValues { (id, destination) ->
                if (followPendingAliases) entries.latestTarget(id) else destination.removePrefix(PENDING)
            }
        }

    /** Platform resource hashes confirmed absent from [account]'s complete chat list on an earlier scan. */
    fun unmatchedHashes(account: String): Set<String> =
        synchronized(lock) {
            val prefix = sha256Hex(account) + ":" + UNMATCHED
            store
                .readAll()
                .keys
                .filter { it.startsWith(prefix) }
                .mapTo(hashSetOf()) { it.removePrefix(prefix) }
        }

    /**
     * Replaces [account]'s persisted unmatched platform hashes only when the set changed, so steady-state
     * cold starts perform zero Keystore writes.
     */
    fun replaceUnmatchedHashes(
        account: String,
        hashes: Set<String>,
        stillCurrent: () -> Boolean,
    ) {
        synchronized(lock) {
            val prefix = sha256Hex(account) + ":" + UNMATCHED
            val all = store.readAll()
            val existing =
                all.keys
                    .filter { it.startsWith(prefix) }
                    .mapTo(hashSetOf()) { it.removePrefix(prefix) }
            if (existing == hashes || !stillCurrent()) return
            val retained = all.filterKeys { !it.startsWith(prefix) }.toMutableMap()
            hashes.forEach { hash -> retained[prefix + hash] = UNMATCHED_VALUE }
            check(store.replaceAllDurably(retained))
            revision++
        }
    }

    /**
     * Unverified candidates and interrupted migrations both require a fresh native read on startup.
     * This always reads with the key: discovery is retried when that fails, which a copy in memory hides.
     */
    fun pendingEntries(account: String): Map<String, String> =
        synchronized(lock) {
            val entries = store.accountEntries(account, fresh = true)
            entries
                .filter { (id, value) -> value == id || value.startsWith(PENDING) }
                .mapValues { it.value.removePrefix(PENDING) }
        }

    /** Capture known source ids before a local snapshot can hide the old rows. */
    fun remember(
        account: String,
        ids: Collection<String>,
        stillCurrent: () -> Boolean,
    ) {
        if (ids.isEmpty()) return
        synchronized(lock) {
            val existing = store.accountEntries(account)
            val additions = ids.filterNot(existing::containsKey).associateWith { it }
            if (additions.isNotEmpty() && stillCurrent()) save(account, additions)
        }
    }

    /** Flatten platform aliases while retaining any verified predecessor that still has a draft to move first. */
    fun begin(
        account: String,
        old: String,
        head: String,
        keepPendingPredecessors: Boolean = false,
        pendingDraftPredecessor: String? = null,
        stillCurrent: () -> Boolean,
    ): String? =
        synchronized(lock) {
            val entries = store.accountEntries(account)
            val target = entries.latestTarget(head)
            if (target == old || !stillCurrent()) return@synchronized null
            val preservePendingSources = keepPendingPredecessors || entries[old] == PENDING + target
            val sources =
                entries.filterValues { value ->
                    value.removePrefix(PENDING) == old &&
                        !(preservePendingSources && value.startsWith(PENDING))
                }
            val moved = sources.mapValues { if (it.value.startsWith(PENDING)) PENDING + target else target }
            val value =
                when {
                    pendingDraftPredecessor != null -> PENDING + pendingDraftPredecessor
                    entries[old] == target -> target
                    else -> PENDING + target
                }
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
            val entries = store.accountEntries(account)
            if (entries[old] != PENDING + head || !stillCurrent()) return
            // These sources can now retry directly against the head without skipping newer choices.
            val completedPredecessors = entries.filterValues { it == PENDING + old }.mapValues { PENDING + head }
            save(account, completedPredecessors + (old to head))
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
        private const val UNMATCHED = "unmatched/"
        private const val UNMATCHED_VALUE = "1"
        private val lock = Any()
        private val keys = SecureStoreKeyProviderHolder("whitenoise.chat-upgrade-resources")

        /** Robolectric supplies an in-memory key in place of Android Keystore. */
        internal fun installKeyProvider(provider: SecureStoreKeyProvider?) = keys.install(provider)

        /** Resolve alias chains without following a corrupt cycle. */
        @Suppress("ReturnCount") // Missing links and self-links both identify a final target.
        private fun Map<String, String>.latestTarget(id: String): String {
            var target = get(id)?.removePrefix(PENDING) ?: return id
            if (target == id || target !in this) return target
            val visited = hashSetOf(id)
            while (true) {
                if (!visited.add(target)) return id
                val next = get(target)?.removePrefix(PENDING) ?: return target
                if (next == target) return target
                target = next
            }
        }

        /** Reads non-unmatched upgrade entries belonging to [account], with the key itself when [fresh]. */
        private fun KeystoreSecureStore.accountEntries(
            account: String,
            fresh: Boolean = false,
        ): Map<String, String> {
            val prefix = sha256Hex(account) + ":"
            val unmatchedPrefix = prefix + UNMATCHED
            return readAll(fresh)
                .filterKeys { it.startsWith(prefix) && !it.startsWith(unmatchedPrefix) }
                .mapKeys { it.key.removePrefix(prefix) }
        }
    }
}

/** Candidate-only callers do not need to distinguish interrupted moves from unverified source ids. */
internal fun ChatUpgradeResources.pending(account: String): Set<String> = pendingEntries(account).keys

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

    private val activeHashes: Set<String> =
        buildSet {
            channels.forEach { add("$CHANNEL_HASH_PREFIX$it") }
            routes.forEach { add("$CHANNEL_HASH_PREFIX$it") }
            names.forEach { add("$DRAFT_HASH_PREFIX$it") }
        }

    /** Avoid reading every account's chat list on installations with no platform state. */
    fun needsIds(): Boolean = activeHashes.isNotEmpty()

    /**
     * True when at least one active platform hash is neither matched by any signed-in account's known
     * resources ([globallyMatched]) nor recorded as unmatched by an earlier completed scan of [owner].
     * Fails closed to `true` if [resources] cannot be read.
     */
    fun needsIds(
        owner: String,
        globallyMatched: Set<String>,
        resources: ChatUpgradeResources,
    ): Boolean {
        val remaining = if (activeHashes.isEmpty()) emptySet() else activeHashes - globallyMatched
        val unmatched =
            if (remaining.isEmpty()) emptySet() else runCatching { resources.unmatchedHashes(owner) }.getOrNull()
        return remaining.isNotEmpty() && (unmatched == null || remaining.any { it !in unmatched })
    }

    /** Platform hashes already explained by [owner]'s remembered group ids. */
    fun matchedHashes(
        owner: String,
        knownIds: Collection<String>,
    ): Set<String> {
        if (activeHashes.isEmpty() || knownIds.isEmpty()) return emptySet()
        return buildSet {
            for (id in knownIds) {
                val draftDir = drafts.chatName(VoiceNoteKey(owner, id))
                if (draftDir in names) add("$DRAFT_HASH_PREFIX$draftDir")
                for (shortcut in groupChannelShortcutIds(owner, listOf(id))) {
                    if (shortcut in channels || shortcut in routes) add("$CHANNEL_HASH_PREFIX$shortcut")
                }
            }
        }
    }

    /** Remember pinned launcher group ids directly without opening the native chat list. */
    fun rememberPins(
        owner: String,
        resources: ChatUpgradeResources,
        stillCurrent: () -> Boolean,
    ) {
        val ownerPins = pins[owner].orEmpty()
        if (ownerPins.isNotEmpty()) resources.remember(owner, ownerPins, stillCurrent)
    }

    /** Recover old ids without treating the presence of a matching hash as a trusted redirect. */
    fun remember(
        owner: String,
        known: Collection<String>,
        stillCurrent: () -> Boolean,
    ) {
        rememberMatched(owner, known, ChatUpgradeResources(context), stillCurrent)
    }

    /** Records matched group ids into [resources] and returns the matched subset. */
    fun rememberMatched(
        owner: String,
        known: Collection<String>,
        resources: ChatUpgradeResources,
        stillCurrent: () -> Boolean,
    ): List<String> {
        val ids =
            known.filter { id ->
                drafts.chatName(VoiceNoteKey(owner, id)) in names ||
                    groupChannelShortcutIds(owner, listOf(id)).any { it in channels || it in routes }
            }
        resources.remember(owner, ids + pins[owner].orEmpty(), stillCurrent)
        return ids
    }

    /** Persists active hashes still unmatched after a complete scan of [owner]. */
    fun settleUnmatched(
        owner: String,
        globallyMatched: Set<String>,
        resources: ChatUpgradeResources,
        stillCurrent: () -> Boolean,
    ) {
        resources.replaceUnmatchedHashes(owner, activeHashes - globallyMatched, stillCurrent)
    }

    private companion object {
        const val CHANNEL_HASH_PREFIX = "c:"
        const val DRAFT_HASH_PREFIX = "d:"
    }
}
