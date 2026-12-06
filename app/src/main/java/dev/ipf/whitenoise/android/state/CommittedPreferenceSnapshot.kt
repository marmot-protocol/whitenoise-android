package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences

/**
 * The string values a [lock]-guarded writer last committed to one SharedPreferences, for readers that must not wait
 * on a write. Android applies an edit to the preferences' memory before `commit()` reaches disk, and a failed commit
 * is rolled back only afterwards, so writers hold [lock] across both and readers use this copy instead: a writer
 * replaces it only after its commit succeeds, so a failed commit leaves the previous copy visible.
 *
 * One slot serves every adapter over the same preferences instance. Android caches one instance per file, so in
 * production the slot always matches; a reader over another instance reloads it under [lock], which no commit holds
 * by then because every writer calls [loadLocked] before it commits.
 */
internal class CommittedPreferenceSnapshot(
    private val lock: Any,
    private val keeps: (String) -> Boolean,
) {
    @Volatile private var slot: Pair<SharedPreferences, Map<String, String>>? = null

    /** The committed values of [preferences], without [lock] unless another preferences instance holds the slot. */
    fun read(preferences: SharedPreferences): Map<String, String> =
        slot?.takeIf { it.first === preferences }?.second ?: synchronized(lock) { loadLocked(preferences) }

    /** Writers call this under [lock] before a commit mutates memory, so readers of [preferences] skip the lock. */
    fun loadLocked(preferences: SharedPreferences): Map<String, String> {
        val current = slot?.takeIf { it.first === preferences }
        return current?.second ?: publishLocked(preferences)
    }

    /**
     * Copies the kept values from [preferences]' memory; callers hold [lock] after a successful commit or a rollback,
     * or after a write outside the lock, such as an `apply()`, already changed that memory.
     */
    fun publishLocked(preferences: SharedPreferences): Map<String, String> =
        preferences.all.entries
            .filter { (key, value) -> value is String && keeps(key) }
            .associate { (key, value) -> key to value as String }
            .also { slot = preferences to it }
}
