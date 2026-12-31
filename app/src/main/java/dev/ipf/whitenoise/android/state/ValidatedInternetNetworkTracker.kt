package dev.ipf.whitenoise.android.state

import android.net.NetworkCapabilities

internal fun isValidatedNonVpnInternet(
    hasInternetCapability: Boolean,
    hasValidatedCapability: Boolean,
    hasNotVpnCapability: Boolean,
): Boolean = hasInternetCapability && hasValidatedCapability && hasNotVpnCapability

internal fun NetworkCapabilities.providesValidatedNonVpnInternet(): Boolean =
    isValidatedNonVpnInternet(
        hasInternetCapability = hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
        hasValidatedCapability = hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
        hasNotVpnCapability = hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
    )

/** True when a non-VPN network claims internet capability, regardless of OS validation probes. */
internal fun NetworkCapabilities.providesPhysicalInternet(): Boolean =
    hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)

/** Capability facts extracted from the active default network for connectivity and bulk downloads. */
internal data class DefaultNetworkCapabilities(
    val isVpn: Boolean = false,
    val hasCaptivePortal: Boolean = false,
    val isValidated: Boolean = false,
    val hasUnmeteredInternet: Boolean = false,
)

/** Extracts connectivity and unmetered internet facts from Android's active default network capabilities. */
internal fun defaultNetworkCapabilitiesFor(caps: NetworkCapabilities): DefaultNetworkCapabilities =
    DefaultNetworkCapabilities(
        isVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
        hasCaptivePortal = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL),
        isValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
        hasUnmeteredInternet =
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING),
    )

/** Classifies the default network for media downloads. */
internal fun networkTypesFor(caps: NetworkCapabilities): Set<MediaAutoDownloadNetwork> =
    MediaAutoDownloadNetwork.matching(
        hasWifiTransport = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
        hasCellularTransport = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
        isRoaming = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING),
        isMetered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
    )

internal fun hasUsableValidatedInternet(
    hasActiveDefaultNetwork: Boolean,
    hasValidatedPhysicalNetwork: Boolean,
): Boolean = hasActiveDefaultNetwork && hasValidatedPhysicalNetwork

/** Aggregate usable-internet state and whether this update restored it. */
internal data class UsableValidatedInternetUpdate(
    val hasUsableInternet: Boolean,
    val restored: Boolean,
)

/**
 * Collapses default-route and validated-upstream callbacks into one recovery
 * edge. Either callback may arrive first or repeat during a handover; only a
 * real aggregate offline-to-online transition emits a wake.
 */
internal class UsableValidatedInternetRecoveryTracker {
    private var initialized = false
    private var hasUsableInternet = false

    /** Establish the initial state without treating process startup as recovery. */
    @Synchronized
    fun seed(
        hasActiveDefaultNetwork: Boolean,
        hasValidatedPhysicalNetwork: Boolean,
    ): UsableValidatedInternetUpdate {
        hasUsableInternet =
            hasUsableValidatedInternet(
                hasActiveDefaultNetwork = hasActiveDefaultNetwork,
                hasValidatedPhysicalNetwork = hasValidatedPhysicalNetwork,
            )
        initialized = true
        return UsableValidatedInternetUpdate(
            hasUsableInternet = hasUsableInternet,
            restored = false,
        )
    }

    /** Update either aggregate input and report one recovery edge at most. */
    @Synchronized
    fun update(
        hasActiveDefaultNetwork: Boolean,
        hasValidatedPhysicalNetwork: Boolean,
    ): UsableValidatedInternetUpdate {
        val wasUsable = hasUsableInternet
        hasUsableInternet =
            hasUsableValidatedInternet(
                hasActiveDefaultNetwork = hasActiveDefaultNetwork,
                hasValidatedPhysicalNetwork = hasValidatedPhysicalNetwork,
            )
        return UsableValidatedInternetUpdate(
            hasUsableInternet = hasUsableInternet,
            restored = initialized && !wasUsable && hasUsableInternet,
        )
    }
}

/**
 * Identity-aware mirror of Android's default-network callback. During a
 * Wi-Fi/mobile handoff Android may announce the replacement before delivering
 * the old network's onLost callback; that stale loss must not clear the new
 * default and briefly report Offline.
 */
internal data class ActiveDefaultNetworkUpdate(
    val hasActiveNetwork: Boolean,
    val identityChanged: Boolean,
)

internal class ActiveDefaultNetworkTracker {
    private var currentNetworkHandle: Long? = null

    @Synchronized
    fun seed(networkHandle: Long?): Boolean {
        currentNetworkHandle = networkHandle
        return currentNetworkHandle != null
    }

    @Synchronized
    fun available(networkHandle: Long): ActiveDefaultNetworkUpdate {
        val identityChanged = currentNetworkHandle != networkHandle
        currentNetworkHandle = networkHandle
        return ActiveDefaultNetworkUpdate(hasActiveNetwork = true, identityChanged = identityChanged)
    }

    @Synchronized
    fun identitySnapshot(): Long? = currentNetworkHandle

    @Synchronized
    fun isCurrent(networkHandle: Long): Boolean = currentNetworkHandle == networkHandle

    /** Returns null when [networkHandle] is a stale loss for an older default. */
    @Synchronized
    fun lost(
        networkHandle: Long,
        replacementNetworkHandle: Long?,
    ): ActiveDefaultNetworkUpdate? {
        if (currentNetworkHandle != networkHandle) return null
        val replacement = replacementNetworkHandle?.takeUnless { it == networkHandle }
        val identityChanged = currentNetworkHandle != replacement
        currentNetworkHandle = replacement
        return ActiveDefaultNetworkUpdate(
            hasActiveNetwork = currentNetworkHandle != null,
            identityChanged = identityChanged,
        )
    }
}

internal const val FOREGROUND_RELAY_WAKE_MIN_INTERVAL_MILLIS = 2_500L

/** Identifies one uninterrupted span of unmetered connectivity. */
internal class UnmeteredAttachmentRoute

/** Tracks default-network VPN, captive-portal, and lost-validation state on the current default handle. */
internal class DefaultNetworkCapabilityTracker {
    @Volatile
    var capabilities = DefaultNetworkCapabilities()
        private set

    @Volatile
    var unmeteredAttachmentRoute: UnmeteredAttachmentRoute? = null
        private set
    var validationLost = false
        private set
    private var wasValidatedOnCurrentHandle = false

    /** Seeds initial capability and validation state for the currently active default network. */
    fun seed(caps: DefaultNetworkCapabilities) {
        publish(caps)
        wasValidatedOnCurrentHandle = !caps.isVpn && caps.isValidated
        validationLost = false
    }

    /** Returns true when capability or validation-loss facts changed. */
    fun update(
        isOnline: Boolean,
        identityChanged: Boolean,
        incoming: DefaultNetworkCapabilities?,
    ): Boolean {
        val previousCaps = capabilities
        val previousLost = validationLost
        val nextCaps =
            when {
                !isOnline -> DefaultNetworkCapabilities()
                incoming != null -> incoming
                identityChanged -> DefaultNetworkCapabilities()
                else -> previousCaps
            }
        if (!isOnline || identityChanged) {
            wasValidatedOnCurrentHandle = false
            validationLost = false
        }
        if (isOnline && incoming != null && !nextCaps.isVpn) {
            if (nextCaps.isValidated) {
                wasValidatedOnCurrentHandle = true
                validationLost = false
            } else if (wasValidatedOnCurrentHandle) {
                validationLost = true
            }
        }
        publish(nextCaps)
        return nextCaps != previousCaps || validationLost != previousLost
    }

    /** A later eligible route never restores the permission that an earlier loss revoked. */
    private fun publish(caps: DefaultNetworkCapabilities) {
        unmeteredAttachmentRoute =
            if (caps.hasUnmeteredInternet) unmeteredAttachmentRoute ?: UnmeteredAttachmentRoute() else null
        capabilities = caps
    }

    /** Mirrors physical upstream validation loss when the active default network is a VPN tunnel. */
    fun onPhysicalValidationChanged(
        isOnline: Boolean,
        hasPhysicalInternet: Boolean,
        hasValidatedPhysical: Boolean,
    ) {
        if (!capabilities.isVpn || !isOnline) return
        when {
            !hasPhysicalInternet -> {
                wasValidatedOnCurrentHandle = false
                validationLost = false
            }
            hasValidatedPhysical -> {
                wasValidatedOnCurrentHandle = true
                validationLost = false
            }
            wasValidatedOnCurrentHandle -> {
                validationLost = true
            }
        }
    }
}

/** Rate-limits foreground relay wakes so bursts of OS callbacks never hammer relay backoff. */
internal class ForegroundRelayWakeLimiter(
    private val monotonicClock: () -> Long,
    private val minIntervalMillis: Long = FOREGROUND_RELAY_WAKE_MIN_INTERVAL_MILLIS,
) {
    private var lastWakeAtMs: Long? = null

    /** Claims a wake slot if the minimum foreground wake cooldown has elapsed. */
    fun tryClaim(): Boolean {
        val now = monotonicClock()
        val last = lastWakeAtMs
        return if (last != null && now - last < minIntervalMillis) {
            false
        } else {
            lastWakeAtMs = now
            true
        }
    }
}

/**
 * Tracks every validated physical internet network Android currently exposes.
 * A set is required because a Wi-Fi/cellular handover briefly exposes both;
 * losing either network must not report offline while the other remains valid.
 */
internal class ValidatedInternetNetworkTracker {
    private val validatedHandles = mutableSetOf<Long>()

    /**
     * Publish the initial network snapshot without letting callback updates race
     * ahead of, and then get overwritten by, that snapshot. The caller must
     * register the callback inside [snapshot] before reading current networks.
     * Callback [update] calls share this monitor, so any delivery during
     * the seed is applied immediately after the snapshot handoff.
     */
    @Synchronized
    fun seedAtomically(snapshot: () -> Map<Long, Boolean>): Boolean {
        val networkAvailability = snapshot()
        validatedHandles.clear()
        networkAvailability.forEach { (networkHandle, available) ->
            if (available) validatedHandles += networkHandle
        }
        return validatedHandles.isNotEmpty()
    }

    /** Returns whether the set of validated upstream identities changed. */
    @Synchronized
    fun update(
        networkHandle: Long,
        available: Boolean,
    ): Boolean = if (available) validatedHandles.add(networkHandle) else validatedHandles.remove(networkHandle)

    @Synchronized
    fun identitySnapshot(): Set<Long> = validatedHandles.toSet()

    @Synchronized
    fun hasValidatedInternet(): Boolean = validatedHandles.isNotEmpty()
}
