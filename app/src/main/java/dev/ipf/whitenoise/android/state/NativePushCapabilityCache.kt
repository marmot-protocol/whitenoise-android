package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.notifications.NativePushCapability
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/** Holds the latest off-main resolved [NativePushCapability] as Compose state so UI reads avoid Main-thread IPC. */
internal class NativePushCapabilityCache {
    var capability by mutableStateOf<NativePushCapability?>(null)
        internal set
    internal val refreshGuard = StalenessGuard()
    internal val inFlight = AtomicBoolean(false)
}

/**
 * Returns the cached native-push capability for Compose UI reads without running Play Services Binder IPC on Main,
 * or null while the initial off-main check is still in flight on a push-configured build so UI avoids flashing a
 * false "Google Play Services unavailable" state before the first check completes.
 */
internal fun NotificationDeliveryController.observedNativePushCapabilityOrNull(): NativePushCapability? {
    val cached = nativePushCapabilityCache.capability
    if (cached != null) return cached
    if (nativePushCapabilityCache.inFlight.compareAndSet(false, true)) {
        refreshNativePushCapabilityInBackground()
    }
    return if (pushServerConfigProvider() == null) {
        NativePushCapability.MissingPushServerConfiguration
    } else {
        null
    }
}

/**
 * Returns the cached native-push capability for non-nullable callers such as [notificationDeliveryMode], keeping
 * a push-enabled account projected as push while the initial off-main capability check is in flight.
 */
internal fun NotificationDeliveryController.observedNativePushCapability(): NativePushCapability =
    observedNativePushCapabilityOrNull()
        ?: if (localNotificationSettings?.nativePushEnabled == true) {
            NativePushCapability.Available
        } else {
            NativePushCapability.GooglePlayServicesUnavailable
        }

/** Refreshes battery policy off-main and warms a cold push capability cache on app resume. */
internal fun NotificationDeliveryController.refreshBatteryAndWarmPushCapability() {
    batteryPolicyRefresh.refreshInBackground()
    if (nativePushCapabilityCache.capability == null && nativePushCapabilityCache.inFlight.compareAndSet(false, true)) {
        refreshNativePushCapabilityInBackground()
    }
}

/** Resolves and publishes [NativePushCapabilityCache.capability] off-main on [Dispatchers.IO]. */
internal fun NotificationDeliveryController.refreshNativePushCapabilityInBackground() {
    val cache = nativePushCapabilityCache
    val request = cache.refreshGuard.advance()
    cache.inFlight.set(true)
    notificationScope.launch {
        try {
            val resolved =
                withContext(Dispatchers.IO) {
                    nativePushCapabilityResolver(pushServerConfigProvider())
                }
            if (cache.refreshGuard.isCurrent(request)) {
                cache.capability = resolved
            }
        } finally {
            if (cache.refreshGuard.isCurrent(request)) {
                cache.inFlight.set(false)
            }
        }
    }
}
