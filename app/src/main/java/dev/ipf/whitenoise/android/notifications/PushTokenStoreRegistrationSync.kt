package dev.ipf.whitenoise.android.notifications

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val KEY_NATIVE_PUSH_REGISTRATION_SYNC_ATTEMPTS = "native_push_registration_sync_attempts"
internal const val KEY_NATIVE_PUSH_REGISTRATION_SYNC_GENERATION = "native_push_registration_sync_generation"

/**
 * Atomically persists a rotated FCM [token], commits the durable registration-sync marker, advances the
 * monotonic sync generation, and resets the cross-process retry budget under [PushTokenStore.LOCK] (#5384).
 * Returns false without mutating storage when [ownerIsCurrent] reports a newer rotation superseded this
 * callback; throws [PushTokenStorageException] if the durable commit fails.
 */
@SuppressLint("ApplySharedPref")
internal fun PushTokenStore.recordRotatedTokenAndPendingSync(
    token: String,
    ownerIsCurrent: () -> Boolean = { true },
): Boolean =
    synchronized(PushTokenStore.LOCK) {
        if (!ownerIsCurrent()) return@synchronized false
        val nextGeneration =
            nextNativePushRegistrationSyncGeneration(
                preferences.getLong(KEY_NATIVE_PUSH_REGISTRATION_SYNC_GENERATION, 0L),
            )
        val committed =
            preferences
                .edit()
                .putString(KEY_FCM_TOKEN, token)
                .putBoolean(KEY_PENDING_NATIVE_PUSH_REGISTRATION_SYNC, true)
                .putLong(KEY_NATIVE_PUSH_REGISTRATION_SYNC_GENERATION, nextGeneration)
                .remove(KEY_NATIVE_PUSH_REGISTRATION_SYNC_ATTEMPTS)
                .commit()
        if (!committed) throw PushTokenStorageException()
        true
    }

/** Returns the monotonic durable generation for the latest native-push registration rotation/reset. */
internal fun PushTokenStore.nativePushRegistrationSyncGeneration(): Long =
    synchronized(PushTokenStore.LOCK) {
        preferences.getLong(KEY_NATIVE_PUSH_REGISTRATION_SYNC_GENERATION, 0L)
    }

/**
 * Advances the durable registration-sync generation and clears the durable attempt counter in one
 * synchronous commit under [PushTokenStore.LOCK] so a warm rotation replaces any older queued backoff work.
 */
@SuppressLint("ApplySharedPref")
internal fun PushTokenStore.advanceNativePushRegistrationSyncGenerationAndResetAttempts(): Long =
    synchronized(PushTokenStore.LOCK) {
        val nextGeneration =
            nextNativePushRegistrationSyncGeneration(
                preferences.getLong(KEY_NATIVE_PUSH_REGISTRATION_SYNC_GENERATION, 0L),
            )
        val committed =
            preferences
                .edit()
                .putLong(KEY_NATIVE_PUSH_REGISTRATION_SYNC_GENERATION, nextGeneration)
                .remove(KEY_NATIVE_PUSH_REGISTRATION_SYNC_ATTEMPTS)
                .commit()
        if (!committed) throw PushTokenStorageException()
        nextGeneration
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

/** Clears the durable registration-sync attempt counter and advances generation if attempts were spent. */
internal fun PushTokenStore.resetNativePushRegistrationSyncAttempts() {
    synchronized(PushTokenStore.LOCK) {
        if (preferences.getInt(KEY_NATIVE_PUSH_REGISTRATION_SYNC_ATTEMPTS, 0) > 0) {
            val nextGeneration =
                nextNativePushRegistrationSyncGeneration(
                    preferences.getLong(KEY_NATIVE_PUSH_REGISTRATION_SYNC_GENERATION, 0L),
                )
            preferences
                .edit()
                .putLong(KEY_NATIVE_PUSH_REGISTRATION_SYNC_GENERATION, nextGeneration)
                .remove(KEY_NATIVE_PUSH_REGISTRATION_SYNC_ATTEMPTS)
                .apply()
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

private fun nextNativePushRegistrationSyncGeneration(current: Long): Long =
    if (current in 1L until Long.MAX_VALUE) {
        current + 1L
    } else {
        1L
    }

/** Reads the durable native-push sync marker off-main when a push wake did not run the drain step. */
internal suspend fun durablePushSyncPending(context: Context): Boolean =
    withContext(Dispatchers.IO) {
        runCatching {
            PushTokenStore.create(context).nativePushRegistrationSyncPending()
        }.getOrDefault(false)
    }
