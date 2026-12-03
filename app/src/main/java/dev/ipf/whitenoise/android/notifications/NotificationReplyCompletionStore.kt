package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.content.SharedPreferences
import dev.ipf.whitenoise.android.state.AccountResidueMatch

internal data class NotificationReplyRecoveryBoundary(
    val timelineAt: ULong,
    val messageIdHex: String,
)

internal enum class NotificationReplyAbandonedOutcome {
    Success,
    Failure,
}

/** Reply receipts; each one written with an [owner], the reply's account digest, can be removed by account. */
internal class NotificationReplyCompletionStore(
    private val preferences: SharedPreferences,
    private val owner: String? = null,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
) {
    fun isCompleted(key: String): Boolean = completedAt(key) != null

    fun hasStarted(key: String): Boolean = startedAt(key) != null

    fun abandonedOutcome(key: String): NotificationReplyAbandonedOutcome? =
        readString(abandonedOutcomeStorageKey(key))
            ?.let { stored -> NotificationReplyAbandonedOutcome.entries.firstOrNull { it.name == stored } }

    fun startedRecoveryState(key: String): NotificationReplyRecoveryState? =
        synchronized(STATE_LOCK) {
            if (hasStarted(key)) recoveryState(key) else null
        }

    fun recoveryLookup(key: String): NotificationReplyRecoveryLookup =
        synchronized(STATE_LOCK) {
            if (!hasStarted(key)) return@synchronized NotificationReplyRecoveryLookup.NotStarted
            val state = recoveryState(key) ?: return@synchronized NotificationReplyRecoveryLookup.Indeterminate
            NotificationReplyRecoveryLookup.Ready(
                NotificationReplyRecoverySnapshot(
                    recoveryState = state,
                    nextAttemptBoundary = nextRecoveryBoundary(key, state),
                ),
            )
        }

    fun recoverySnapshot(key: String): NotificationReplyRecoverySnapshot? = (recoveryLookup(key) as? NotificationReplyRecoveryLookup.Ready)?.snapshot

    /** Computes the send window without creating a durable receipt for work that has not reached native. */
    fun plannedBoundary(
        scope: String,
        proposed: NotificationReplyRecoveryBoundary,
    ): NotificationReplyRecoveryBoundary? = synchronized(STATE_LOCK) { strictlyLaterBoundary(scope, proposed) }

    fun markStarted(
        key: String,
        scope: String,
        recoveryBoundary: NotificationReplyRecoveryBoundary,
    ): NotificationReplyRecoveryBoundary? {
        if (
            scope.isBlank() ||
            recoveryBoundary.timelineAt > Long.MAX_VALUE.toULong() ||
            !MESSAGE_ID.matches(recoveryBoundary.messageIdHex)
        ) {
            return null
        }
        // Persist and compare boundaries in lowercase so the fence orders consistently
        // against the engine's canonical (lowercase) timeline ids.
        val canonicalBoundary = recoveryBoundary.copy(messageIdHex = recoveryBoundary.messageIdHex.lowercase())
        val now = nowMillis()
        return synchronized(STATE_LOCK) {
            val previousSequence = readLong(NEXT_RECOVERY_SEQUENCE_KEY, 0L)
            if (previousSequence == Long.MAX_VALUE) return@synchronized null
            val sequence = previousSequence + 1L
            val persistedBoundary = strictlyLaterBoundary(scope, canonicalBoundary) ?: return@synchronized null
            val persisted =
                preferences
                    .edit()
                    .putLong(NEXT_RECOVERY_SEQUENCE_KEY, sequence)
                    .putLong(startedStorageKey(key), now)
                    .putLong(recoveryTimelineAtStorageKey(key), persistedBoundary.timelineAt.toLong())
                    .putString(recoveryMessageIdStorageKey(key), persistedBoundary.messageIdHex)
                    .putString(recoveryScopeStorageKey(key), scope)
                    .putLong(recoverySequenceStorageKey(key), sequence)
                    .remove(abandonedStorageKey(key))
                    .remove(abandonedOutcomeStorageKey(key))
                    .remove(committedMessageIdStorageKey(key))
                    .owned(key)
                    .commit()
            if (persisted) {
                pruneUnneededRecoveryStates()
                persistedBoundary
            } else {
                null
            }
        }
    }

    /** Clears this unstarted attempt while retaining recovery boundaries needed by earlier replies. */
    fun retireUnsentAttempt(
        key: String,
        boundary: NotificationReplyRecoveryBoundary,
    ): Boolean =
        synchronized(STATE_LOCK) {
            val state = recoveryState(key) ?: return@synchronized false
            if (!hasStarted(key) || state.boundary != boundary || state.committedMessageIdHex != null) {
                return@synchronized false
            }
            val saved = preferences.edit().remove(startedStorageKey(key)).commit()
            if (saved) pruneUnneededRecoveryStates()
            saved
        }

    fun markCommittedMessage(
        key: String,
        messageIdHex: String,
    ): Boolean {
        if (!MESSAGE_ID.matches(messageIdHex)) return false
        val canonicalMessageId = messageIdHex.lowercase()
        return synchronized(STATE_LOCK) {
            if (!hasStarted(key)) return@synchronized false
            preferences
                .edit()
                .putString(committedMessageIdStorageKey(key), canonicalMessageId)
                .owned(key)
                .commit()
        }
    }

    fun markCompleted(key: String) {
        val now = nowMillis()
        synchronized(STATE_LOCK) {
            preferences
                .edit()
                .putLong(completedStorageKey(key), now)
                .remove(abandonedStorageKey(key))
                .remove(abandonedOutcomeStorageKey(key))
                .remove(startedStorageKey(key))
                .owned(key)
                .commit()
            // Keep the recovery boundary until no older active request needs it
            // as an upper fence.
            pruneUnneededRecoveryStates()
        }
    }

    fun markAbandoned(
        key: String,
        outcome: NotificationReplyAbandonedOutcome,
    ): Boolean {
        val now = nowMillis()
        return synchronized(STATE_LOCK) {
            val retainRecoveryFence = recoveryStateIsRequiredFence(key)
            var editor =
                preferences
                    .edit()
                    .putLong(abandonedStorageKey(key), now)
                    .putString(abandonedOutcomeStorageKey(key), outcome.name)
                    .remove(startedStorageKey(key))
                    .remove(committedMessageIdStorageKey(key))
                    .owned(key)
            if (!retainRecoveryFence) editor = removeRecoveryState(editor, key)
            val persisted = editor.commit()
            if (persisted) pruneUnneededRecoveryStates()
            persisted
        }
    }

    /**
     * Forgets every record of cancelled replies, including their recovery message ids, then drops recovery fences
     * that no remaining active reply needs.
     */
    fun forget(keys: Collection<String>) {
        if (keys.isEmpty()) return
        synchronized(STATE_LOCK) {
            val editor = preferences.edit()
            keys.forEach { key ->
                removeRecoveryState(editor, key)
                    .remove(completedStorageKey(key))
                    .remove(abandonedStorageKey(key))
                    .remove(abandonedOutcomeStorageKey(key))
                    .removeRecordOwner(key)
            }
            check(editor.commit()) { "reply cleanup not saved" }
            pruneUnneededRecoveryStates()
        }
    }

    /**
     * Forgets the replies owned by accounts [match] accepts, whether or not WorkManager still holds their work. On
     * Sign Out & Wipe, finished replies written before owners were recorded go too once past the stale horizon;
     * an unfinished one keeps its receipt, which may belong to another account's live reply.
     */
    fun removeAccounts(match: AccountResidueMatch) {
        synchronized(STATE_LOCK) {
            val stored = preferences.all
            forget(ownedRecordKeys(stored, match))
            if (match.departed) forgetStaleUnowned(stored)
        }
    }

    private fun forgetStaleUnowned(stored: Map<String, *>) {
        val staleBefore = nowMillis() - NotificationActionRetryStore.STALE_ENTRY_MAX_AGE_MILLIS
        val finished =
            stored.mapNotNull { (storageKey, at) ->
                val key = TERMINAL_KEY_PREFIXES.map(storageKey::removePrefix).minBy { it.length }
                key.takeIf { it != storageKey && at is Long && at < staleBefore && !stored.isOwned(it) }
            }
        val editor = preferences.edit()
        finished.filterNot(::hasStarted).forEach { key ->
            editor
                .remove(completedStorageKey(key))
                .remove(abandonedStorageKey(key))
                .remove(abandonedOutcomeStorageKey(key))
        }
        check(editor.commit()) { "reply cleanup not saved" }
        pruneUnneededRecoveryStates()
    }

    private fun SharedPreferences.Editor.owned(key: String) = putRecordOwner(key, owner)

    private fun strictlyLaterBoundary(
        scope: String,
        proposed: NotificationReplyRecoveryBoundary,
    ): NotificationReplyRecoveryBoundary? {
        val latest =
            preferences.all.keys
                .asSequence()
                .filter { it.startsWith(RECOVERY_SEQUENCE_KEY_PREFIX) }
                .map { it.removePrefix(RECOVERY_SEQUENCE_KEY_PREFIX) }
                .mapNotNull(::recoveryState)
                .filter { it.scope == scope }
                .map { it.boundary }
                .maxWithOrNull(compareBy({ it.timelineAt }, { it.messageIdHex }))
                ?: return proposed
        if (compareRecoveryBoundaries(proposed, latest) > 0) return proposed
        if (latest.timelineAt >= Long.MAX_VALUE.toULong()) return null
        return NotificationReplyRecoveryBoundary(
            timelineAt = latest.timelineAt + 1uL,
            messageIdHex = MAX_MESSAGE_ID,
        )
    }

    private fun nextRecoveryBoundary(
        key: String,
        recoveryState: NotificationReplyRecoveryState,
    ): NotificationReplyRecoveryBoundary? =
        preferences.all.keys
            .asSequence()
            .filter { it.startsWith(RECOVERY_SEQUENCE_KEY_PREFIX) }
            .map { it.removePrefix(RECOVERY_SEQUENCE_KEY_PREFIX) }
            .filter { it != key }
            .mapNotNull(::recoveryState)
            .filter { it.scope == recoveryState.scope && it.sequence > recoveryState.sequence }
            .minByOrNull { it.sequence }
            ?.boundary

    private fun recoveryState(key: String): NotificationReplyRecoveryState? {
        val timelineAt =
            readLong(recoveryTimelineAtStorageKey(key), MISSING_TIMESTAMP)
                .takeUnless { it == MISSING_TIMESTAMP || it < 0L }
                ?.toULong()
                ?: return null
        val messageId =
            readString(recoveryMessageIdStorageKey(key))
                ?.takeIf(MESSAGE_ID::matches)
                ?: return null
        val scope = readString(recoveryScopeStorageKey(key))?.takeIf { it.isNotBlank() } ?: return null
        val sequence =
            readLong(recoverySequenceStorageKey(key), MISSING_SEQUENCE)
                .takeUnless { it == MISSING_SEQUENCE || it <= 0L }
                ?: return null
        return NotificationReplyRecoveryState(
            boundary = NotificationReplyRecoveryBoundary(timelineAt = timelineAt, messageIdHex = messageId),
            scope = scope,
            sequence = sequence,
            committedMessageIdHex = readString(committedMessageIdStorageKey(key)),
        )
    }

    private fun completedAt(key: String): Long? =
        readLong(completedStorageKey(key), MISSING_TIMESTAMP)
            .takeUnless { it == MISSING_TIMESTAMP }

    private fun startedAt(key: String): Long? =
        readLong(startedStorageKey(key), MISSING_TIMESTAMP)
            .takeUnless { it == MISSING_TIMESTAMP }

    // getLong/getString throw if a value was persisted under a different type — treat any
    // such legacy mismatch as absent rather than let it crash the recovery path.
    private fun readLong(
        key: String,
        default: Long,
    ): Long =
        try {
            preferences.getLong(key, default)
        } catch (_: ClassCastException) {
            default
        }

    private fun readString(key: String): String? =
        try {
            preferences.getString(key, null)
        } catch (_: ClassCastException) {
            null
        }

    private fun pruneUnneededRecoveryStates() {
        val terminalKeys =
            preferences.all.keys
                .asSequence()
                .filter { it.startsWith(RECOVERY_SEQUENCE_KEY_PREFIX) }
                .map { it.removePrefix(RECOVERY_SEQUENCE_KEY_PREFIX) }
                .filterNot(::hasStarted)
                .toList()
        val prunableKeys = terminalKeys.filterNot(::recoveryStateIsRequiredFence)
        if (prunableKeys.isEmpty()) return
        val editor = preferences.edit()
        prunableKeys.forEach { key -> removeRecoveryState(editor, key) }
        editor.commit()
    }

    private fun recoveryStateIsRequiredFence(key: String): Boolean {
        val terminalState = recoveryState(key) ?: return false
        return preferences.all.keys
            .asSequence()
            .filter { it.startsWith(STARTED_KEY_PREFIX) }
            .map { it.removePrefix(STARTED_KEY_PREFIX) }
            .filter { it != key }
            .any { activeKey ->
                val active = recoveryState(activeKey) ?: return@any true
                active.scope == terminalState.scope && active.sequence < terminalState.sequence
            }
    }

    private fun removeRecoveryState(key: String): SharedPreferences.Editor = removeRecoveryState(preferences.edit(), key)

    private fun removeRecoveryState(
        editor: SharedPreferences.Editor,
        key: String,
    ): SharedPreferences.Editor =
        editor
            .remove(startedStorageKey(key))
            .remove(recoveryTimelineAtStorageKey(key))
            .remove(recoveryMessageIdStorageKey(key))
            .remove(recoveryScopeStorageKey(key))
            .remove(recoverySequenceStorageKey(key))
            .remove(committedMessageIdStorageKey(key))

    private fun compareRecoveryBoundaries(
        left: NotificationReplyRecoveryBoundary,
        right: NotificationReplyRecoveryBoundary,
    ): Int {
        val timelineComparison = left.timelineAt.compareTo(right.timelineAt)
        return if (timelineComparison != 0) timelineComparison else left.messageIdHex.compareTo(right.messageIdHex)
    }

    companion object {
        private const val PREFERENCES_NAME = "whitenoise.notification_replies"
        private const val COMPLETED_KEY_PREFIX = "completed_"
        private const val ABANDONED_KEY_PREFIX = "abandoned_"
        private const val ABANDONED_OUTCOME_KEY_PREFIX = "abandoned_outcome_"
        private const val STARTED_KEY_PREFIX = "started_"
        private const val RECOVERY_TIMELINE_AT_KEY_PREFIX = "recovery_timeline_at_"
        private const val RECOVERY_MESSAGE_ID_KEY_PREFIX = "recovery_message_id_"
        private const val RECOVERY_SCOPE_KEY_PREFIX = "recovery_scope_"
        private const val RECOVERY_SEQUENCE_KEY_PREFIX = "recovery_sequence_"
        private const val COMMITTED_MESSAGE_ID_KEY_PREFIX = "committed_message_id_"
        private const val NEXT_RECOVERY_SEQUENCE_KEY = "next_recovery_sequence"
        private val TERMINAL_KEY_PREFIXES = listOf(COMPLETED_KEY_PREFIX, ABANDONED_KEY_PREFIX)
        private const val MISSING_TIMESTAMP = Long.MIN_VALUE
        private const val MISSING_SEQUENCE = Long.MIN_VALUE
        private val MESSAGE_ID = Regex("[0-9a-fA-F]{64}")
        private val MAX_MESSAGE_ID = "f".repeat(64)
        private val STATE_LOCK = Any()

        /** Opens the store; receipts it writes carry [ownerToken], the digest of the reply's account, when known. */
        fun create(
            context: Context,
            ownerToken: String? = null,
        ): NotificationReplyCompletionStore =
            NotificationReplyCompletionStore(
                context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
                ownerToken,
            )

        internal fun completedStorageKey(key: String): String = COMPLETED_KEY_PREFIX + key

        private fun abandonedStorageKey(key: String): String = ABANDONED_KEY_PREFIX + key

        private fun abandonedOutcomeStorageKey(key: String): String = ABANDONED_OUTCOME_KEY_PREFIX + key

        internal fun startedStorageKey(key: String): String = STARTED_KEY_PREFIX + key

        internal fun recoveryTimelineAtStorageKey(key: String): String = RECOVERY_TIMELINE_AT_KEY_PREFIX + key

        internal fun recoveryMessageIdStorageKey(key: String): String = RECOVERY_MESSAGE_ID_KEY_PREFIX + key

        private fun recoveryScopeStorageKey(key: String): String = RECOVERY_SCOPE_KEY_PREFIX + key

        internal fun recoverySequenceStorageKey(key: String): String = RECOVERY_SEQUENCE_KEY_PREFIX + key

        private fun committedMessageIdStorageKey(key: String): String = COMMITTED_MESSAGE_ID_KEY_PREFIX + key
    }
}
