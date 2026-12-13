package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.content.SharedPreferences
import dev.ipf.whitenoise.android.state.AccountResidueMatch
import dev.ipf.whitenoise.android.state.readPrefSafe

/** Durable retry accounting keeping app-lock deferrals separate from operation failures. */
internal class NotificationActionRetryStore(
    private val preferences: SharedPreferences,
    private val owner: String? = null,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
) {
    fun recordOperationFailureAttempt(workKey: String): Int? =
        synchronized(STATE_LOCK) {
            val count = readInt(FAILURE_COUNT_PREFIX + workKey, 0)
            if (count < 0 || count == Int.MAX_VALUE) return@synchronized null
            val persisted =
                preferences
                    .edit()
                    .putInt(FAILURE_COUNT_PREFIX + workKey, count + 1)
                    .putLong(TOUCHED_AT_PREFIX + workKey, nowMillis())
                    .putRecordOwner(workKey, owner)
                    .commit()
            pruneStaleEntries(activeWorkKey = workKey)
            count.takeIf { persisted }
        }

    fun operationFailureCount(workKey: String): Int =
        synchronized(STATE_LOCK) {
            readInt(FAILURE_COUNT_PREFIX + workKey, 0).coerceAtLeast(0)
        }

    fun shouldDeferForLock(
        workKey: String,
        maximumWaitMillis: Long,
    ): Boolean {
        require(maximumWaitMillis >= 0L)
        return synchronized(STATE_LOCK) {
            val now = nowMillis()
            val storedStartedAt = readLong(LOCK_STARTED_AT_PREFIX + workKey, MISSING_TIMESTAMP)
            val startedAt = if (storedStartedAt == MISSING_TIMESTAMP || now < storedStartedAt) now else storedStartedAt
            val persisted =
                preferences
                    .edit()
                    .putLong(LOCK_STARTED_AT_PREFIX + workKey, startedAt)
                    .putLong(TOUCHED_AT_PREFIX + workKey, now)
                    .putRecordOwner(workKey, owner)
                    .commit()
            pruneStaleEntries(activeWorkKey = workKey)
            persisted && now - startedAt < maximumWaitMillis
        }
    }

    fun clear(workKey: String) {
        synchronized(STATE_LOCK) { preferences.edit().removeEntry(workKey).apply() }
    }

    fun forget(workKeys: Collection<String>) {
        if (workKeys.isEmpty()) return
        synchronized(STATE_LOCK) {
            val editor = preferences.edit()
            workKeys.forEach { editor.removeEntry(it) }
            check(editor.commit()) { "retry cleanup not saved" }
        }
    }

    fun removeAccounts(match: AccountResidueMatch) {
        synchronized(STATE_LOCK) {
            forget(ownedRecordKeys(preferences.all, match))
            if (match.departed) pruneStaleEntries(activeWorkKey = null)
        }
    }

    private fun SharedPreferences.Editor.removeEntry(workKey: String): SharedPreferences.Editor {
        ENTRY_PREFIXES.forEach { remove(it + workKey) }
        return removeRecordOwner(workKey)
    }

    private fun pruneStaleEntries(activeWorkKey: String?) {
        val now = nowMillis()
        val workKeys =
            preferences.all.keys
                .asSequence()
                .mapNotNull { key -> ENTRY_PREFIXES.firstOrNull(key::startsWith)?.let(key::removePrefix) }
                .toSet()
        val editor = preferences.edit()
        var mutated = false
        workKeys.forEach { workKey ->
            if (workKey == activeWorkKey) return@forEach
            val touchedAt = readLong(TOUCHED_AT_PREFIX + workKey, MISSING_TIMESTAMP)
            when {
                touchedAt == MISSING_TIMESTAMP || touchedAt > now -> {
                    editor.putLong(TOUCHED_AT_PREFIX + workKey, now)
                    mutated = true
                }
                now - touchedAt > STALE_ENTRY_MAX_AGE_MILLIS -> {
                    editor.removeEntry(workKey)
                    mutated = true
                }
            }
        }
        if (mutated) editor.apply()
    }

    private fun readInt(
        key: String,
        default: Int,
    ): Int = readPrefSafe(default) { preferences.getInt(key, default) }

    private fun readLong(
        key: String,
        default: Long,
    ): Long = readPrefSafe(default) { preferences.getLong(key, default) }

    companion object {
        internal const val MAXIMUM_LOCK_WAIT_MILLIS: Long = 24L * 60L * 60L * 1_000L
        internal const val STALE_ENTRY_MAX_AGE_MILLIS: Long = 2L * MAXIMUM_LOCK_WAIT_MILLIS

        private const val PREFERENCES_NAME = "whitenoise.notification_action_retries"
        private const val FAILURE_COUNT_PREFIX = "failure_count_"
        private const val LOCK_STARTED_AT_PREFIX = "lock_started_at_"
        private const val TOUCHED_AT_PREFIX = "touched_at_"
        private val ENTRY_PREFIXES = listOf(FAILURE_COUNT_PREFIX, LOCK_STARTED_AT_PREFIX, TOUCHED_AT_PREFIX)
        private const val MISSING_TIMESTAMP = Long.MIN_VALUE
        private val STATE_LOCK = Any()

        fun create(
            context: Context,
            ownerToken: String? = null,
        ): NotificationActionRetryStore =
            NotificationActionRetryStore(
                context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
                ownerToken,
            )
    }
}
