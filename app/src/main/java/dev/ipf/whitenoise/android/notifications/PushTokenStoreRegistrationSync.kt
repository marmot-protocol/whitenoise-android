package dev.ipf.whitenoise.android.notifications

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log

internal const val KEY_NATIVE_PUSH_REGISTRATION_SYNC_ATTEMPTS = "native_push_registration_sync_attempts"

/**
 * Atomically persists a rotated FCM [token], commits the durable registration-sync marker, and resets
 * the cross-process retry budget under [PushTokenStore.LOCK] (#5384). Returns false without mutating
 * storage when [ownerIsCurrent] reports a newer rotation superseded this callback; throws
 * [PushTokenStorageException] if the durable commit fails.
 */
@SuppressLint("ApplySharedPref")
internal fun PushTokenStore.recordRotatedTokenAndPendingSync(
    token: String,
    ownerIsCurrent: () -> Boolean = { true },
): Boolean =
    synchronized(PushTokenStore.LOCK) {
        if (!ownerIsCurrent()) return@synchronized false
        val committed =
            preferences
                .edit()
                .putString(KEY_FCM_TOKEN, token)
                .putBoolean(KEY_PENDING_NATIVE_PUSH_REGISTRATION_SYNC, true)
                .remove(KEY_NATIVE_PUSH_REGISTRATION_SYNC_ATTEMPTS)
                .commit()
        if (!committed) throw PushTokenStorageException()
        true
    }

/** Returns the durable native-push registration sync worker attempt count across process restarts. */
internal fun PushTokenStore.nativePushRegistrationSyncAttempts(): Int =
    synchronized(PushTokenStore.LOCK) {
        preferences.getInt(KEY_NATIVE_PUSH_REGISTRATION_SYNC_ATTEMPTS, 0)
    }

/**
 * Durably reserves one registration-sync worker attempt under [PushTokenStore.LOCK], clamped at
 * [NATIVE_PUSH_REGISTRATION_SYNC_MAX_ATTEMPTS]. Throws [PushTokenStorageException] if the commit fails.
 */
@SuppressLint("ApplySharedPref")
internal fun PushTokenStore.recordNativePushRegistrationSyncAttempt(): Int =
    synchronized(PushTokenStore.LOCK) {
        val next =
            (preferences.getInt(KEY_NATIVE_PUSH_REGISTRATION_SYNC_ATTEMPTS, 0) + 1)
                .coerceAtMost(NATIVE_PUSH_REGISTRATION_SYNC_MAX_ATTEMPTS)
        val committed =
            preferences
                .edit()
                .putInt(KEY_NATIVE_PUSH_REGISTRATION_SYNC_ATTEMPTS, next)
                .commit()
        if (!committed) throw PushTokenStorageException()
        next
    }

/** Clears the durable registration-sync attempt counter, e.g. on foreground return or fresh rotation. */
internal fun PushTokenStore.resetNativePushRegistrationSyncAttempts() {
    synchronized(PushTokenStore.LOCK) {
        if (preferences.getInt(KEY_NATIVE_PUSH_REGISTRATION_SYNC_ATTEMPTS, 0) > 0) {
            preferences.edit().remove(KEY_NATIVE_PUSH_REGISTRATION_SYNC_ATTEMPTS).apply()
        }
    }
}

/** Records the durable pending sync flag for a service nudge, returning false if storage is unavailable. */
internal fun recordPendingNativePushSyncForService(appContext: Context): Boolean =
    try {
        PushTokenStore.create(appContext).recordPendingNativePushRegistrationSync()
        true
    } catch (_: PushTokenStorageException) {
        Log.w("PushTokenStorage", "native_sync_nudge_unavailable")
        false
    }
