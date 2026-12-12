package dev.ipf.whitenoise.android.notifications

import android.annotation.SuppressLint

internal const val KEY_PENDING_FCM_TOKEN_DELETE = "pending_fcm_token_delete"
internal const val KEY_COVERED_UNREADABLE_WIPE_RECORDS = "fcm_covered_unreadable_wipe_records"

/** True when the last-account FCM token still needs Firebase invalidation before any new token read (#5129). */
internal fun PushTokenStore.pendingFcmTokenDelete(): Boolean =
    synchronized(PushTokenStore.LOCK) {
        preferences.getBoolean(KEY_PENDING_FCM_TOKEN_DELETE, false)
    }

/** Unreadable wipe-journal record fingerprints whose FCM token deletion has already been confirmed by Firebase. */
internal fun PushTokenStore.coveredUnreadableFcmWipeRecords(): Set<String> =
    synchronized(PushTokenStore.LOCK) {
        preferences.getStringSet(KEY_COVERED_UNREADABLE_WIPE_RECORDS, emptySet()).orEmpty().toSet()
    }

/** Durably marks the previous FCM token for deletion and clears any cached token in one synchronous commit. */
@SuppressLint("ApplySharedPref")
internal fun PushTokenStore.recordPendingFcmTokenDelete(): Boolean =
    synchronized(PushTokenStore.LOCK) {
        runCatching {
            preferences
                .edit()
                .remove(KEY_FCM_TOKEN)
                .putBoolean(KEY_PENDING_FCM_TOKEN_DELETE, true)
                .commit()
        }.getOrDefault(false)
    }

/**
 * Clears the pending FCM token deletion marker only after Firebase confirms token invalidation,
 * atomically marking any [coveredUnreadableRecords] covered for FCM while retaining them on disk
 * for private-data cleanup (#5129).
 */
@SuppressLint("ApplySharedPref")
internal fun PushTokenStore.clearPendingFcmTokenDelete(
    coveredUnreadableRecords: Set<String> = emptySet(),
): Boolean =
    synchronized(PushTokenStore.LOCK) {
        runCatching {
            val editor = preferences.edit().remove(KEY_PENDING_FCM_TOKEN_DELETE)
            if (coveredUnreadableRecords.isNotEmpty()) {
                val merged =
                    preferences.getStringSet(KEY_COVERED_UNREADABLE_WIPE_RECORDS, emptySet()).orEmpty() +
                        coveredUnreadableRecords
                editor.putStringSet(KEY_COVERED_UNREADABLE_WIPE_RECORDS, merged)
            }
            editor.commit()
        }.getOrDefault(false)
    }
