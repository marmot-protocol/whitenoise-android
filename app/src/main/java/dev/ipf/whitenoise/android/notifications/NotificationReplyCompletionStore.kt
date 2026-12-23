package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.content.SharedPreferences
import dev.ipf.whitenoise.android.state.AccountResidueMatch
import dev.ipf.whitenoise.android.state.readPrefSafe

internal data class NotificationReplyRecoveryBoundary(
    val timelineAt: ULong,
    val messageIdHex: String,
)

internal enum class NotificationReplyAbandonedOutcome {
    Success,
    Failure,

    /** The reply will not be sent and its text belongs in the chat's draft, so a rerun makes sure that it is there. */
    DraftPending,
}

/** Reply receipts; each one written with an [owner], the reply's account digest, can be removed by account. */
@Suppress("TooManyFunctions")
internal class NotificationReplyCompletionStore(
    private val preferences: SharedPreferences,
    private val owner: String? = null,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
) {
    fun isCompleted(key: String): Boolean = readTimestamp(completedStorageKey(key)) != null

    fun hasStarted(key: String): Boolean = readTimestamp(startedStorageKey(key)) != null

    fun abandonedOutcome(key: String): NotificationReplyAbandonedOutcome? =
        readString(ABANDONED_OUTCOME_KEY_PREFIX + key)
            ?.let { stored -> NotificationReplyAbandonedOutcome.entries.firstOrNull { it.name == stored } }

    fun startedRecoveryState(key: String): NotificationReplyRecoveryState? =
        synchronized(STATE_LOCK) {
            if (hasStarted(key)) recoveryState(key) else null
        }

    /** Returns the canonical committed message id saved for an active reply attempt, if any. */
    fun committedMessageId(key: String): String? =
        synchronized(STATE_LOCK) {
            if (!hasStarted(key)) return@synchronized null
            readString(COMMITTED_MESSAGE_ID_KEY_PREFIX + key)?.takeIf(MESSAGE_ID::matches)
        }

    /** Reads the active recovery state for [key], preferring token-keyed state over legacy boundaries. */
    fun recoveryLookup(key: String): NotificationReplyRecoveryLookup =
        synchronized(STATE_LOCK) {
            if (!hasStarted(key)) return@synchronized NotificationReplyRecoveryLookup.NotStarted
            readClientToken(key)?.let { clientToken ->
                return@synchronized NotificationReplyRecoveryLookup.TokenAttempt(
                    clientToken = clientToken,
                    committedMessageIdHex = readString(COMMITTED_MESSAGE_ID_KEY_PREFIX + key),
                )
            }
            val state = recoveryState(key) ?: return@synchronized NotificationReplyRecoveryLookup.Indeterminate
            NotificationReplyRecoveryLookup.Ready(
                NotificationReplyRecoverySnapshot(state, nextRecoveryBoundary(key, state)),
            )
        }

    fun recoverySnapshot(key: String): NotificationReplyRecoverySnapshot? =
        when (val lookup = recoveryLookup(key)) {
            is NotificationReplyRecoveryLookup.Ready -> lookup.snapshot
            else -> null
        }

    /** Persists a token-keyed active attempt marker before native admission so retries probe MDK by token. */
    fun markStartedWithToken(
        key: String,
        clientToken: String,
    ): Boolean {
        if (!isValidClientToken(clientToken)) return false
        val now = nowMillis()
        return synchronized(STATE_LOCK) {
            if (isCompleted(key) || abandonedOutcome(key) != null) {
                false
            } else {
                val persisted =
                    commitEdit {
                        putLong(startedStorageKey(key), now)
                            .putString(clientTokenStorageKey(key), clientToken)
                            .removePrefixed(key, ABANDONED_PREFIXES)
                            .remove(COMMITTED_MESSAGE_ID_KEY_PREFIX + key)
                            .putRecordOwner(key, owner)
                    }
                if (persisted) pruneUnneededRecoveryStates()
                persisted
            }
        }
    }

    /** Clears an unsent token-keyed active marker when admission was refused before MDK owned the token. */
    fun retireUnsentTokenAttempt(
        key: String,
        clientToken: String,
    ): Boolean =
        synchronized(STATE_LOCK) {
            val hasCommitted = readString(COMMITTED_MESSAGE_ID_KEY_PREFIX + key) != null
            if (!hasStarted(key) || readClientToken(key) != clientToken || hasCommitted) {
                return@synchronized false
            }
            commitEdit {
                remove(startedStorageKey(key))
                    .remove(clientTokenStorageKey(key))
            }.also { if (it) pruneUnneededRecoveryStates() }
        }

    /** Persists a legacy timeline-boundary active attempt; retained for pre-upgrade recovery coverage. */
    fun markStarted(
        key: String,
        scope: String,
        recoveryBoundary: NotificationReplyRecoveryBoundary,
    ): NotificationReplyRecoveryBoundary? {
        val invalid =
            scope.isBlank() ||
                recoveryBoundary.timelineAt > Long.MAX_VALUE.toULong() ||
                !MESSAGE_ID.matches(recoveryBoundary.messageIdHex)
        if (invalid) return null
        val canonicalBoundary = recoveryBoundary.copy(messageIdHex = recoveryBoundary.messageIdHex.lowercase())
        val now = nowMillis()
        return synchronized(STATE_LOCK) {
            val previousSequence = readLong(NEXT_RECOVERY_SEQUENCE_KEY, 0L)
            if (previousSequence == Long.MAX_VALUE) return@synchronized null
            val sequence = previousSequence + 1L
            val persistedBoundary = strictlyLaterBoundary(scope, canonicalBoundary) ?: return@synchronized null
            val persisted =
                commitEdit {
                    putLong(NEXT_RECOVERY_SEQUENCE_KEY, sequence)
                        .putLong(startedStorageKey(key), now)
                        .putLong(recoveryTimelineAtStorageKey(key), persistedBoundary.timelineAt.toLong())
                        .putString(recoveryMessageIdStorageKey(key), persistedBoundary.messageIdHex)
                        .putString(RECOVERY_SCOPE_KEY_PREFIX + key, scope)
                        .putLong(recoverySequenceStorageKey(key), sequence)
                        .remove(clientTokenStorageKey(key))
                        .removePrefixed(key, ABANDONED_PREFIXES)
                        .remove(COMMITTED_MESSAGE_ID_KEY_PREFIX + key)
                        .putRecordOwner(key, owner)
                }
            if (persisted) {
                pruneUnneededRecoveryStates()
                persistedBoundary
            } else {
                null
            }
        }
    }

    fun markCommittedMessage(
        key: String,
        messageIdHex: String,
    ): Boolean {
        if (!MESSAGE_ID.matches(messageIdHex)) return false
        val canonical = messageIdHex.lowercase()
        return synchronized(STATE_LOCK) {
            if (!hasStarted(key)) return@synchronized false
            commitEdit { putString(COMMITTED_MESSAGE_ID_KEY_PREFIX + key, canonical).putRecordOwner(key, owner) }
        }
    }

    /** Records durable completion for [key] and clears transient started, token, and committed-ID markers. */
    fun markCompleted(key: String) {
        val now = nowMillis()
        synchronized(STATE_LOCK) {
            commitEdit {
                putLong(completedStorageKey(key), now)
                    .removePrefixed(key, ABANDONED_PREFIXES)
                    .remove(startedStorageKey(key))
                    .remove(clientTokenStorageKey(key))
                    .remove(COMMITTED_MESSAGE_ID_KEY_PREFIX + key)
                    .putRecordOwner(key, owner)
            }
            pruneUnneededRecoveryStates()
        }
    }

    /** Records terminal abandonment for [key], clearing active markers while retaining required legacy fences. */
    fun markAbandoned(
        key: String,
        outcome: NotificationReplyAbandonedOutcome,
    ): Boolean {
        val now = nowMillis()
        return synchronized(STATE_LOCK) {
            val retainRecoveryFence = recoveryStateIsRequiredFence(key)
            val persisted =
                commitEdit {
                    putLong(ABANDONED_KEY_PREFIX + key, now)
                        .putString(ABANDONED_OUTCOME_KEY_PREFIX + key, outcome.name)
                        .remove(startedStorageKey(key))
                        .remove(clientTokenStorageKey(key))
                        .remove(COMMITTED_MESSAGE_ID_KEY_PREFIX + key)
                        .putRecordOwner(key, owner)
                    if (!retainRecoveryFence) removePrefixed(key, RECOVERY_PREFIXES)
                }
            if (persisted) pruneUnneededRecoveryStates()
            persisted
        }
    }

    fun forget(keys: Collection<String>) {
        if (keys.isEmpty()) return
        synchronized(STATE_LOCK) {
            val saved =
                commitEdit {
                    keys.forEach { key ->
                        removePrefixed(key, ALL_RECORD_PREFIXES).removeRecordOwner(key)
                    }
                }
            check(saved) { "reply cleanup not saved" }
            pruneUnneededRecoveryStates()
        }
    }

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
        val saved =
            commitEdit {
                finished.filterNot(::hasStarted).forEach { key ->
                    remove(completedStorageKey(key)).removePrefixed(key, ABANDONED_PREFIXES)
                }
            }
        check(saved) { "reply cleanup not saved" }
        pruneUnneededRecoveryStates()
    }

    private inline fun commitEdit(block: SharedPreferences.Editor.() -> Unit): Boolean {
        val editor = preferences.edit()
        editor.block()
        return editor.commit()
    }

    private fun SharedPreferences.Editor.removePrefixed(
        key: String,
        prefixes: List<String>,
    ): SharedPreferences.Editor = apply { prefixes.forEach { remove(it + key) } }

    private fun keysWithPrefix(prefix: String): Sequence<String> =
        preferences.all.keys
            .asSequence()
            .filter { it.startsWith(prefix) }
            .map { it.removePrefix(prefix) }

    private fun strictlyLaterBoundary(
        scope: String,
        proposed: NotificationReplyRecoveryBoundary,
    ): NotificationReplyRecoveryBoundary? {
        val latest =
            keysWithPrefix(RECOVERY_SEQUENCE_KEY_PREFIX)
                .mapNotNull(::recoveryState)
                .filter { it.scope == scope }
                .map { it.boundary }
                .maxWithOrNull(BOUNDARY_COMPARATOR)
                ?: return proposed
        if (BOUNDARY_COMPARATOR.compare(proposed, latest) > 0) return proposed
        if (latest.timelineAt >= Long.MAX_VALUE.toULong()) return null
        return NotificationReplyRecoveryBoundary(latest.timelineAt + 1uL, MAX_MESSAGE_ID)
    }

    private fun nextRecoveryBoundary(
        key: String,
        recoveryState: NotificationReplyRecoveryState,
    ): NotificationReplyRecoveryBoundary? =
        keysWithPrefix(RECOVERY_SEQUENCE_KEY_PREFIX)
            .filter { it != key }
            .mapNotNull(::recoveryState)
            .filter { it.scope == recoveryState.scope && it.sequence > recoveryState.sequence }
            .minByOrNull { it.sequence }
            ?.boundary

    private fun recoveryState(key: String): NotificationReplyRecoveryState? {
        val timelineAt =
            readLong(recoveryTimelineAtStorageKey(key), MISSING_LONG)
                .takeUnless { it == MISSING_LONG || it < 0L }
                ?.toULong()
                ?: return null
        val messageId = readString(recoveryMessageIdStorageKey(key))?.takeIf(MESSAGE_ID::matches) ?: return null
        val scope = readString(RECOVERY_SCOPE_KEY_PREFIX + key)?.takeIf(String::isNotBlank) ?: return null
        val sequence =
            readLong(recoverySequenceStorageKey(key), MISSING_LONG)
                .takeUnless { it == MISSING_LONG || it <= 0L }
                ?: return null
        return NotificationReplyRecoveryState(
            boundary = NotificationReplyRecoveryBoundary(timelineAt, messageId),
            scope = scope,
            sequence = sequence,
            committedMessageIdHex = readString(COMMITTED_MESSAGE_ID_KEY_PREFIX + key),
        )
    }

    private fun readTimestamp(key: String): Long? = readLong(key, MISSING_LONG).takeUnless { it == MISSING_LONG }

    private fun readLong(
        key: String,
        default: Long,
    ): Long = readPrefSafe(default) { preferences.getLong(key, default) }

    private fun readString(key: String): String? = readPrefSafe(null) { preferences.getString(key, null) }

    private fun pruneUnneededRecoveryStates() {
        val prunable =
            keysWithPrefix(RECOVERY_SEQUENCE_KEY_PREFIX)
                .filterNot(::hasStarted)
                .filterNot(::recoveryStateIsRequiredFence)
                .toList()
        if (prunable.isEmpty()) return
        commitEdit { prunable.forEach { removePrefixed(it, RECOVERY_PREFIXES) } }
    }

    /** Reads and validates the persisted MDK client token for [key], or null when absent or invalid. */
    private fun readClientToken(key: String): String? {
        val stored = readString(clientTokenStorageKey(key))
        return stored?.takeIf(::isValidClientToken)
    }

    /** Returns true when [token] is non-blank and within MDK's 128-byte client-token limit. */
    private fun isValidClientToken(token: String): Boolean {
        val bytes = token.toByteArray()
        return token.isNotBlank() && bytes.size <= MAX_CLIENT_TOKEN_BYTES
    }

    /** Keeps a legacy boundary fence only while an earlier pre-upgrade legacy attempt remains active. */
    private fun recoveryStateIsRequiredFence(key: String): Boolean {
        val terminalState = recoveryState(key) ?: return false
        return keysWithPrefix(STARTED_KEY_PREFIX)
            .filter { it != key }
            .any { activeKey ->
                if (readClientToken(activeKey) != null) return@any false
                val active = recoveryState(activeKey) ?: return@any true
                active.scope == terminalState.scope && active.sequence < terminalState.sequence
            }
    }

    companion object {
        private const val PREFERENCES_NAME = "whitenoise.notification_replies"
        private const val COMPLETED_KEY_PREFIX = "completed_"
        private const val ABANDONED_KEY_PREFIX = "abandoned_"
        private const val ABANDONED_OUTCOME_KEY_PREFIX = "abandoned_outcome_"
        private const val STARTED_KEY_PREFIX = "started_"
        private const val CLIENT_TOKEN_KEY_PREFIX = "client_token_"
        private const val RECOVERY_TIMELINE_AT_KEY_PREFIX = "recovery_timeline_at_"
        private const val RECOVERY_MESSAGE_ID_KEY_PREFIX = "recovery_message_id_"
        private const val RECOVERY_SCOPE_KEY_PREFIX = "recovery_scope_"
        private const val RECOVERY_SEQUENCE_KEY_PREFIX = "recovery_sequence_"
        private const val COMMITTED_MESSAGE_ID_KEY_PREFIX = "committed_message_id_"
        private const val NEXT_RECOVERY_SEQUENCE_KEY = "next_recovery_sequence"
        private const val MAX_CLIENT_TOKEN_BYTES = 128
        private val TERMINAL_KEY_PREFIXES = listOf(COMPLETED_KEY_PREFIX, ABANDONED_KEY_PREFIX)
        private val ABANDONED_PREFIXES = listOf(ABANDONED_KEY_PREFIX, ABANDONED_OUTCOME_KEY_PREFIX)
        private val RECOVERY_PREFIXES =
            listOf(
                STARTED_KEY_PREFIX,
                CLIENT_TOKEN_KEY_PREFIX,
                RECOVERY_TIMELINE_AT_KEY_PREFIX,
                RECOVERY_MESSAGE_ID_KEY_PREFIX,
                RECOVERY_SCOPE_KEY_PREFIX,
                RECOVERY_SEQUENCE_KEY_PREFIX,
                COMMITTED_MESSAGE_ID_KEY_PREFIX,
            )
        private val ALL_RECORD_PREFIXES = RECOVERY_PREFIXES + COMPLETED_KEY_PREFIX + ABANDONED_PREFIXES
        private const val MISSING_LONG = Long.MIN_VALUE
        private val MESSAGE_ID = Regex("[0-9a-fA-F]{64}")
        private val MAX_MESSAGE_ID = "f".repeat(64)
        private val BOUNDARY_COMPARATOR =
            compareBy<NotificationReplyRecoveryBoundary>({ it.timelineAt }, { it.messageIdHex })
        private val STATE_LOCK = Any()

        fun create(
            context: Context,
            ownerToken: String? = null,
        ): NotificationReplyCompletionStore =
            NotificationReplyCompletionStore(
                context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
                ownerToken,
            )

        internal fun completedStorageKey(key: String): String = COMPLETED_KEY_PREFIX + key

        internal fun startedStorageKey(key: String): String = STARTED_KEY_PREFIX + key

        /** Storage key holding the deterministic MDK client token for [key]. */
        internal fun clientTokenStorageKey(key: String): String = CLIENT_TOKEN_KEY_PREFIX + key

        internal fun recoveryTimelineAtStorageKey(key: String): String = RECOVERY_TIMELINE_AT_KEY_PREFIX + key

        internal fun recoveryMessageIdStorageKey(key: String): String = RECOVERY_MESSAGE_ID_KEY_PREFIX + key

        internal fun recoverySequenceStorageKey(key: String): String = RECOVERY_SEQUENCE_KEY_PREFIX + key
    }
}
