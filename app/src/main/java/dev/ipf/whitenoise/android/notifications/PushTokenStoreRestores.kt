package dev.ipf.whitenoise.android.notifications

import android.annotation.SuppressLint

internal const val KEY_PENDING_RESTORES = "pending_native_push_restores"
private const val RESTORE_QUEUE_COMMIT_ATTEMPTS = 3

/** Returns accounts whose failed delivery-change rollback must still turn native push off. */
internal fun PushTokenStore.pendingRestores(): Set<String> {
    val stored = preferences.getStringSet(KEY_PENDING_RESTORES, emptySet())
    return stored?.toSet() ?: emptySet()
}

/** Returns every account that must turn native push off before it may register again. */
internal fun PushTokenStore.pendingNativePushOff(): Set<String> = pendingDisables() + pendingRestores()

/**
 * Durably queues a rollback to native push off that could not reach the account's worker, together with its
 * registration cleanup, in one commit so a restart never keeps one obligation without the other. A failed
 * commit is retried, since it may already have updated the in-memory view.
 */
@SuppressLint("ApplySharedPref")
internal fun PushTokenStore.recordPendingRestore(account: String): Boolean {
    if (account.isBlank()) return false
    return synchronized(PushTokenStore.LOCK) {
        val restores = pendingRestores() + account
        val clears = pendingClears() + account
        (1..RESTORE_QUEUE_COMMIT_ATTEMPTS).any {
            runCatching {
                preferences
                    .edit()
                    .putStringSet(KEY_PENDING_RESTORES, restores)
                    .putStringSet(KEY_PENDING_CLEARS, clears)
                    .commit()
            }.getOrDefault(false)
        }
    }
}

/** Drops [account]'s rollback obligation once its native push is off, or keeps it if the write fails. */
@SuppressLint("ApplySharedPref")
internal fun PushTokenStore.clearPendingRestore(account: String): Boolean {
    if (account.isBlank()) return false
    return synchronized(PushTokenStore.LOCK) {
        // Recommit even an in-memory absence, since an earlier failed write may have removed it only in memory.
        val current = pendingRestores()
        val cleared =
            runCatching {
                preferences.edit().putStringSet(KEY_PENDING_RESTORES, current - account).commit()
            }.getOrDefault(false)
        if (!cleared) {
            // A failed commit may already drop the account from memory. Put the obligation back so a later
            // Push choice cannot read that absence as done.
            runCatching { preferences.edit().putStringSet(KEY_PENDING_RESTORES, current).commit() }
        }
        cleared
    }
}
