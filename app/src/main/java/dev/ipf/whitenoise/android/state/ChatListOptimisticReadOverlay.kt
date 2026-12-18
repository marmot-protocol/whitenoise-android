package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListMessagePreviewFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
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
    val readTimelineAt: ULong?,
    clearsManualUnread: Boolean,
) {
    @Volatile
    var clearsManualUnread: Boolean = clearsManualUnread
        internal set

    /** Whether this read cursor reaches [lastMessage] so unread counts are guaranteed zero. */
    fun covers(lastMessage: ChatListMessagePreviewFfi): Boolean =
        readMessageIdHex.equals(lastMessage.messageIdHex, ignoreCase = true) ||
            (
                readTimelineAt != null &&
                    compareTimelineAtMessageIdHex(
                        readTimelineAt,
                        readMessageIdHex.lowercase(Locale.ROOT),
                        lastMessage.timelineAt,
                        lastMessage.messageIdHex.lowercase(Locale.ROOT),
                    ) >= 0
            )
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
        readTimelineAt: ULong?,
        clearsManualUnread: Boolean,
    ): OptimisticReadIntent {
        val intent =
            OptimisticReadIntent(
                accountRef = accountRef,
                runtimeGeneration = runtimeGeneration,
                groupIdHex = groupIdHex,
                readMessageIdHex = readMessageIdHex,
                readTimelineAt = readTimelineAt,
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

    /** Lets an explicit manual-unread action override any older in-flight manual-reminder clear. */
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

    /** Whether any in-flight optimistic read intent is still registered. */
    fun hasActiveIntents(): Boolean = synchronized(lock) { intentsByKey.isNotEmpty() }

    /**
     * Projects [row] with any active intents matching [accountRef] and [runtimeGeneration].
     *
     * Unread counts clear only when an active read cursor covers `row.lastMessage`, so partial
     * reads and newer incoming messages are never hidden.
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

    private fun key(
        accountRef: String,
        groupIdHex: String,
    ): String = "$accountRef\u0000${groupIdHex.lowercase(Locale.ROOT)}"
}

/** Begins a presentation-only read overlay for an in-flight visible mark-read commit. */
@Suppress("LongParameterList") // Carries the account, runtime, group, cursor and manual-clear scope.
internal fun AttachedChatList.beginVisibleReadIntent(
    accountRef: String,
    runtimeGeneration: Int,
    groupIdHex: String,
    readMessageIdHex: String,
    readTimelineAt: ULong?,
    clearsManualUnread: Boolean,
): OptimisticReadIntent {
    val intent =
        optimisticReads.begin(
            accountRef = accountRef,
            runtimeGeneration = runtimeGeneration,
            groupIdHex = groupIdHex,
            readMessageIdHex = readMessageIdHex,
            readTimelineAt = readTimelineAt,
            clearsManualUnread = clearsManualUnread,
        )
    forAccount(accountRef)?.takeIf { it.containsGroup(groupIdHex) }?.recompute()
    return intent
}

/** Retires [intent] once its native mark-read commit settles or fails. */
internal fun AttachedChatList.finishVisibleReadIntent(intent: OptimisticReadIntent) {
    if (optimisticReads.finish(intent)) {
        forAccount(intent.accountRef)?.takeIf { it.containsGroup(intent.groupIdHex) }?.recompute()
    }
}

/** Lets an explicit manual-unread update win over any in-flight optimistic manual-reminder clear. */
internal fun AttachedChatList.suppressOptimisticManualUnreadClear(
    accountRef: String?,
    groupIdHex: String,
) {
    val owner = accountRef ?: return
    if (optimisticReads.suppressManualUnreadClear(owner, groupIdHex)) {
        forAccount(owner)?.takeIf { it.containsGroup(groupIdHex) }?.recompute()
    }
}

/** Suppresses in-flight manual-clear overlays when MDK reports an explicit manual-unread update. */
internal fun AttachedChatList.noteIncomingManualUnread(
    accountRef: String?,
    row: ChatListRowFfi,
    trigger: ChatListUpdateTriggerFfi?,
) {
    if (trigger == ChatListUpdateTriggerFfi.MANUAL_UNREAD_CHANGED && row.manuallyMarkedUnread) {
        suppressOptimisticManualUnreadClear(accountRef, row.groupIdHex)
    }
}

/** Applies any active optimistic read overlay matching [accountRef] and [runtimeGeneration]. */
internal fun AttachedChatList.projectOptimisticReadRow(
    accountRef: String,
    runtimeGeneration: Int,
    row: ChatListRowFfi,
): ChatListRowFfi = optimisticReads.projectRow(accountRef, runtimeGeneration, row)
