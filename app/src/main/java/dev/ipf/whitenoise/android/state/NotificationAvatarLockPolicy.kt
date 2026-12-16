package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
import dev.ipf.whitenoise.android.notifications.LocalNotificationPresenter
import dev.ipf.whitenoise.android.notifications.isNotificationDeviceLocked

/**
 * Whether background or notification avatar work may initiate remote HTTPS fetches.
 *
 * Fails closed whenever the device keyguard is locked (PIN, pattern, password, or biometric) or App Lock
 * denies notification actions (including cold push-wakes before UI mounts, backgrounded sessions with App
 * Lock enabled after grace expiry, and visible or evaluating App Lock screens).
 */
internal fun notificationRemoteAvatarFetchAllowed(
    deviceLocked: Boolean,
    appLockAllowsNotifications: Boolean,
): Boolean = !deviceLocked && appLockAllowsNotifications

/**
 * Evaluates live device-lock and App Lock admission for background and notification remote avatar fetches.
 * Any unexpected platform or lock-state read failure fails closed.
 */
internal fun WhiteNoiseAppState.notificationRemoteAvatarFetchAllowed(): Boolean =
    runCatching {
        notificationRemoteAvatarFetchAllowed(
            deviceLocked = isNotificationDeviceLocked(appContext),
            appLockAllowsNotifications = appLock.notificationActionsAllowed,
        )
    }.getOrDefault(false)

/**
 * Restricts [source] when [remoteFetchAllowed] is false: remote HTTP(S) URLs are dropped and private
 * contact avatar handles have any embedded published HTTP(S) fallback stripped so only local imagery loads.
 */
internal fun restrictNotificationAvatarSource(
    source: String?,
    remoteFetchAllowed: Boolean,
): String? =
    when {
        source == null -> null
        remoteFetchAllowed -> source
        PrivateContactAvatarLoader.isPrivate(source) ->
            PrivateContactAvatarLoader.withoutPublishedFallback(source)
        else -> null
    }

/** Constructs the process notification presenter with contact-avatar overrides and lock-gated remote avatar loads. */
internal fun WhiteNoiseAppState.newLocalNotificationPresenter(): LocalNotificationPresenter =
    LocalNotificationPresenter(
        appContext,
        contactAvatarOverride = { scope, contact -> contactDetails.contactAvatarOverrideForScope(scope, contact) },
        allowRemoteAvatarFetch = ::notificationRemoteAvatarFetchAllowed,
    )
