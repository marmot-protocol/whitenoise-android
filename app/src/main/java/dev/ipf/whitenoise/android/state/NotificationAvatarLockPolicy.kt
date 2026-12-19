package dev.ipf.whitenoise.android.state

import android.app.KeyguardManager
import android.content.Context
import android.graphics.Bitmap
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.notifications.LocalNotificationPresenter
import dev.ipf.whitenoise.android.notifications.isNotificationDeviceLocked

/** Suspending late notification avatar loader yielding decoded pixels or null when unavailable or locked. */
internal typealias AvatarLoader = suspend () -> Bitmap?

/**
 * Whether background or notification avatar work may initiate remote HTTPS fetches.
 *
 * Fails closed whenever the device keyguard is locked or unavailable, or App Lock denies notification
 * actions (including cold push-wakes before UI mounts, backgrounded sessions after grace expiry, and
 * visible or evaluating App Lock screens).
 */
internal fun notificationRemoteAvatarFetchAllowed(
    deviceLocked: Boolean,
    appLockAllowsNotifications: Boolean,
): Boolean = !deviceLocked && appLockAllowsNotifications

/**
 * True when the device keyguard is locked, unavailable, or unreadable. Requires a positively established
 * unlocked [KeyguardManager] state so missing platform services fail closed.
 */
internal fun isNotificationDeviceLockedOrUnavailable(context: Context): Boolean =
    runCatching {
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        keyguard == null || isNotificationDeviceLocked(context)
    }.getOrDefault(true)

/**
 * Evaluates live App Lock and device-lock admission for background and notification remote avatar fetches.
 * Short-circuits on in-memory App Lock denial before touching [KeyguardManager] and fails closed on errors.
 */
internal fun WhiteNoiseAppState.notificationRemoteAvatarFetchAllowed(): Boolean =
    runCatching {
        if (!appLock.notificationActionsAllowed) {
            false
        } else {
            notificationRemoteAvatarFetchAllowed(
                deviceLocked = isNotificationDeviceLockedOrUnavailable(appContext),
                appLockAllowsNotifications = appLock.notificationActionsAllowed,
            )
        }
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

/**
 * Returns an already-decoded in-memory bitmap for [group]'s sanitized URL picture without starting any
 * remote fetch, so locked notifications for accounts without a bound chat list still render cached imagery.
 */
internal fun WhiteNoiseAppState.cachedGroupUrlNotificationBitmap(group: AppGroupRecordFfi): Bitmap? =
    ProfileSanitizer
        .protocolImageUrl(group.avatarUrl)
        ?.takeUnless { appLock.notificationContentHidden }
        ?.let(AvatarImageLoader::peekBitmap)

/** Constructs the process notification presenter with contact-avatar overrides and lock-gated remote avatar loads. */
internal fun WhiteNoiseAppState.newLocalNotificationPresenter(): LocalNotificationPresenter =
    LocalNotificationPresenter(
        appContext,
        contactAvatarOverride = { scope, contact -> contactDetails.contactAvatarOverrideForScope(scope, contact) },
        allowRemoteAvatarFetch = ::notificationRemoteAvatarFetchAllowed,
    )
