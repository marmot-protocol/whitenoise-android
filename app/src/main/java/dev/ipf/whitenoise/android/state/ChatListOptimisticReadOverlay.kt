package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListMessagePreviewFfi
import dev.ipf.marmotkit.ChatListRowActionsFfi
import dev.ipf.marmotkit.ChatListRowFfi
import kotlinx.coroutines.Job
import java.util.Locale

/**
 * Identity-scoped presentation intent while a visible conversation mark-read commit is in flight.
 *
 * Never mutates authoritative rows; it only projects read state on the chat list while the
 * matching native commit finishes, and retires on completion or failure.
 */
internal class OptimisticReadIntent(
    val accountRef: String,
    val runtimeGeneration: Int,
    val groupIdHex: String,
    val readMessageIdHex: String,
    clearsManualUnread: Boolean,
) {
    @Volatile
    var clearsManualUnread: Boolean = clearsManualUnread
        internal set

    @Volatile
    var commitJob: Job? = null
        internal set

    /**
     * Whether this read cursor matches [last] by exact message ID.
     *
     * Restricting clearance to exact tail ID avoids recreating MDK's epoch-aware ordering rules
     * from wall-clock timestamps, which can hide an unread message from a newer MLS epoch carrying
     * an earlier timestamp.
     */
    fun covers(last: ChatListMessagePreviewFfi): Boolean = readMessageIdHex.equals(last.messageIdHex, ignoreCase = true)
}

/**
 * Presentation-only overlay for in-flight visible mark-read commits.
 *
 * Scoped by account, runtime generation, and group so account switches, runtime replacements,
 * overlapping reads, newer incoming messages, partial reads, and explicit manual-unread actions
 * remain accurate without caching protocol state.
 */
internal class ChatListOptimisticReadOverlay {
    private val lock = Any()
    private val intentsByKey = LinkedHashMap<String, LinkedHashSet<OptimisticReadIntent>>()

    /** Registers one in-flight visible read intent until its native commit settles. */
    fun begin(
        accountRef: String,
        runtimeGeneration: Int,
        groupIdHex: String,
        readMessageIdHex: String,
        clearsManualUnread: Boolean,
    ): OptimisticReadIntent {
        val intent =
            OptimisticReadIntent(
                accountRef = accountRef,
                runtimeGeneration = runtimeGeneration,
                groupIdHex = groupIdHex,
                readMessageIdHex = readMessageIdHex,
                clearsManualUnread = clearsManualUnread,
            )
        val key = key(accountRef, groupIdHex)
        synchronized(lock) {
            intentsByKey.getOrPut(key) { LinkedHashSet() }.add(intent)
        }
        return intent
    }

    /** Retires [intent] by identity once its native commit settles or fails. */
    fun finish(intent: OptimisticReadIntent): Boolean {
        val key = key(intent.accountRef, intent.groupIdHex)
        synchronized(lock) {
            val intents = intentsByKey[key] ?: return false
            val removed = intents.remove(intent)
            if (intents.isEmpty()) intentsByKey.remove(key)
            return removed
        }
    }

    /** Lets an explicit manual-unread update override any older in-flight manual-reminder clear. */
    fun suppressManualUnreadClear(
        accountRef: String,
        groupIdHex: String,
    ): Boolean {
        val key = key(accountRef, groupIdHex)
        synchronized(lock) {
            val intents = intentsByKey[key] ?: return false
            var changed = false
            for (intent in intents) {
                if (intent.clearsManualUnread) {
                    intent.clearsManualUnread = false
                    changed = true
                }
            }
            return changed
        }
    }

    /**
     * Snapshots active detached read-commit jobs for [accountRef].
     *
     * Matching by account (rather than one group ID) ensures upgraded conversations whose
     * predecessor and successor share an account still serialize Mark unread behind a departing
     * visible read.
     */
    fun inFlightJobs(accountRef: String): List<Job> {
        val prefix = "$accountRef\u0000"
        return synchronized(lock) {
            intentsByKey.entries
                .filter { (key, _) -> key.startsWith(prefix) }
                .flatMap { (_, intents) -> intents.mapNotNull { it.commitJob } }
        }
    }

    /** Whether any in-flight optimistic read intent is still registered. */
    fun hasActiveIntents(): Boolean = synchronized(lock) { intentsByKey.isNotEmpty() }

    /**
     * Projects [row] with any active intents matching [accountRef] and [runtimeGeneration].
     *
     * Unread counts clear only when an active read cursor matches `row.lastMessage` by ID, so
     * partial reads, newer incoming messages, and cross-epoch messages are never hidden.
     */
    fun projectRow(
        accountRef: String,
        runtimeGeneration: Int,
        row: ChatListRowFfi,
    ): ChatListRowFfi {
        val key = key(accountRef, row.groupIdHex)
        val active =
            synchronized(lock) {
                intentsByKey[key]?.filter { it.runtimeGeneration == runtimeGeneration }.orEmpty()
            }
        if (active.isEmpty()) return row

        val last = row.lastMessage
        val coversLastMessage = last != null && active.any { it.covers(last) }
        val clearsManual = active.any { it.clearsManualUnread }
        val nextManualUnread = if (clearsManual) false else row.manuallyMarkedUnread
        return when {
            coversLastMessage -> projectReadThroughLastMessage(row, nextManualUnread)
            clearsManual && row.manuallyMarkedUnread ->
                row.copy(
                    manuallyMarkedUnread = false,
                    hasUnread = row.unreadCount > 0uL,
                )
            else -> row
        }
    }

    /** Returns [row] with unread counts, mentions, and first-unread cursor cleared through its tail message. */
    private fun projectReadThroughLastMessage(
        row: ChatListRowFfi,
        nextManualUnread: Boolean,
    ): ChatListRowFfi {
        val alreadyProjected =
            row.unreadCount == 0uL &&
                row.hasUnread == nextManualUnread &&
                row.firstUnreadMessageIdHex == null &&
                row.unreadMentionCount == 0uL &&
                !row.unreadMention &&
                row.manuallyMarkedUnread == nextManualUnread
        if (alreadyProjected) return row
        return row.copy(
            unreadCount = 0uL,
            hasUnread = nextManualUnread,
            firstUnreadMessageIdHex = null,
            unreadMentionCount = 0uL,
            unreadMention = false,
            manuallyMarkedUnread = nextManualUnread,
        )
    }

    /** Composite account and case-insensitive group key for overlay entries. */
    private fun key(
        accountRef: String,
        groupIdHex: String,
    ): String = "$accountRef\u0000${groupIdHex.lowercase(Locale.ROOT)}"
}

/**
 * Keeps Mark unread menu and swipe controls available while an optimistic read clears an eligible
 * unread row whose MDK action capability snapshot still reflects `canMarkRead = true`.
 */
internal fun projectOptimisticReadActions(
    beforeReadOverlay: ChatListRowFfi,
    afterReadOverlay: ChatListRowFfi,
    actions: ChatListRowActionsFfi?,
    removed: Boolean = false,
): ChatListRowActionsFfi? {
    val eligible = actions != null && actions.canMarkRead && !removed
    if (!eligible || beforeReadOverlay === afterReadOverlay) return actions
    val wasUnread = beforeReadOverlay.hasUnread || beforeReadOverlay.manuallyMarkedUnread
    val nowRead = !afterReadOverlay.hasUnread && !afterReadOverlay.manuallyMarkedUnread
    return if (wasUnread && nowRead) actions.copy(canMarkRead = false, canMarkUnread = true) else actions
}
