package dev.ipf.whitenoise.android.notifications

import android.annotation.SuppressLint

internal const val KEY_PENDING_FCM_TOKEN_DELETE = "pending_fcm_token_delete"

/** True when the last-account FCM token still needs Firebase invalidation before any new token read (#5129). */
internal fun PushTokenStore.pendingFcmTokenDelete(): Boolean =
    synchronized(PushTokenStore.LOCK) {
        preferences.getBoolean(KEY_PENDING_FCM_TOKEN_DELETE, false)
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

/** Clears the pending FCM token deletion marker only after Firebase confirms token invalidation. */
@SuppressLint("ApplySharedPref")
internal fun PushTokenStore.clearPendingFcmTokenDelete(): Boolean =
    synchronized(PushTokenStore.LOCK) {
        runCatching {
            preferences
                .edit()
                .remove(KEY_PENDING_FCM_TOKEN_DELETE)
                .commit()
        }.getOrDefault(false)
    }
