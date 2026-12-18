package dev.ipf.whitenoise.android.state

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.os.PowerManager
import androidx.core.content.ContextCompat
import dev.ipf.marmotkit.RelayHealthFfi
import dev.ipf.whitenoise.android.core.AvatarLoadRecovery
import dev.ipf.whitenoise.android.ui.chats.relaysConnectedFromHealth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val USABLE_INTERNET_SETTLE_MILLIS = 750L

/**
 * Callbacks [AppNetworkConnectivity] needs from the process-wide app state.
 * Permission and recovery callbacks run under the snapshot lock and must enqueue work without blocking.
 */
internal interface AppNetworkConnectivityHost {
    val appInForeground: Boolean

    /** Reads the engine's relay-health snapshot; throws when the engine is unavailable. */
    suspend fun readRelayHealth(): RelayHealthFfi

    fun schedulePendingPushWakeCatchUpDrain()

    fun requestNetworkPermissionRefresh()

    /** Runs first on a usable-internet restored edge, before the recovery generation advances. */
    fun onUsableInternetRestoring()

    /** Runs last on a usable-internet restored edge with the newly advanced recovery [generation]. */
    fun onUsableInternetRestored(generation: Long)
}

/**
 * Owns the callback-maintained device-network snapshots, connectivity signals
 * and usable-internet recovery edge that [WhiteNoiseAppState] used to hold inline.
 */
@Suppress("TooManyFunctions") // One cohesive connectivity owner; each function is a small snapshot or callback step.
internal class AppNetworkConnectivity(
    private val context: Context,
    private val host: AppNetworkConnectivityHost,
    private val recoveryScope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default + appStateScopeExceptionHandler()),
    private val reportHistoryBackupConditions: () -> Unit = HistoryBackupConditions::report,
) {
    /**
     * True when the device currently has an active network connection. Used to
     * pick a "couldn't verify (no network)" message over a generic resolution
     * failure when an online validation (e.g. lud16, issue #795) fails. Reads
     * the callback-maintained snapshot — no binder IPC on the caller's thread.
     */
    internal fun hasActiveNetwork(): Boolean = hasActiveNetworkSnapshot

    /**
     * True when Android currently exposes a validated non-VPN internet
     * upstream. This is stricter than [hasActiveNetwork]: an app-default VPN
     * can remain present (and retain stale validation) after airplane mode
     * removes its Wi-Fi/cellular upstream. Network-gated setup uses this signal
     * so it fails fast without rejecting a healthy VPN whose upstream remains
     * validated. The active-default bit is also required because OEM network
     * stacks can briefly retain a validated physical handle after its route is
     * gone; such a handle cannot make setup reachable on its own.
     */
    internal fun hasValidatedInternet(): Boolean =
        hasUsableValidatedInternet(
            hasActiveDefaultNetwork = hasActiveNetworkSnapshot,
            hasValidatedPhysicalNetwork = validatedInternetNetworks.hasValidatedInternet(),
        )

    /**
     * Every [MediaAutoDownloadNetwork] the active connection currently matches.
     * A single connection can match several at once (e.g. cellular that is both
     * roaming and metered). An empty set (no/unknown connection) makes the
     * decision conservatively fall to "do not auto-download".
     *
     * Reads the snapshot maintained by [registerActiveNetworkListener]: the
     * gate runs during bubble composition, and querying ConnectivityManager
     * inline (getSystemService/activeNetwork/getNetworkCapabilities) is three
     * synchronous binder IPCs per call (#984).
     */
    internal fun activeNetworkTypes(): Set<MediaAutoDownloadNetwork> = activeNetworkTypesSnapshot

    /** Callback-maintained Battery Saver and metered Data Saver state; no binder IPC on the caller's thread. */
    internal fun isSystemSaverRestrictingAutomaticDownloads(): Boolean = systemSaverRestrictedSnapshot

    private val previewNetworkTypesMutable = MutableStateFlow<Set<MediaAutoDownloadNetwork>>(emptySet())
    internal val publicJpegPreviewNetworkTypes = previewNetworkTypesMutable.asStateFlow()

    // Callback-maintained mirror of the default network's state, volatile so
    // composition-time reads see the connectivity thread's latest write.
    @Volatile
    internal var activeNetworkTypesSnapshot: Set<MediaAutoDownloadNetwork> = emptySet()
        set(value) {
            field = value
            previewNetworkTypesMutable.value = value
        }

    @Volatile
    internal var hasActiveNetworkSnapshot = false

    private val systemSaverRestrictedFlowMutable = MutableStateFlow(false)
    internal val systemSaverRestrictedFlow: StateFlow<Boolean> = systemSaverRestrictedFlowMutable.asStateFlow()

    @Volatile
    internal var systemSaverRestrictedSnapshot = false
        set(value) {
            field = value
            systemSaverRestrictedFlowMutable.value = value
        }

    @Volatile
    private var batteryLowSnapshot = false

    private val systemSaverLock = Any()

    internal val activeDefaultNetwork = ActiveDefaultNetworkTracker()
    internal val validatedInternetNetworks = ValidatedInternetNetworkTracker()
    internal val usableValidatedInternetRecovery = UsableValidatedInternetRecoveryTracker()
    internal val validatedConnectivityRecoveryGenerationMutable = MutableStateFlow(0L)
    private var pendingRecovery: Job? = null

    /** Monotonic usable-internet recovery edge consumed by pending foreground sends. */
    internal val validatedConnectivityRecoveryGeneration: StateFlow<Long> =
        validatedConnectivityRecoveryGenerationMutable.asStateFlow()

    /**
     * Reactive active-default-route availability, Android internet validation,
     * and aggregate relay fallback inputs for the chat-list connectivity banner.
     * Foreground readiness and relay sampling use the active route even when
     * OS validation probes fail. Active-account attempt and
     * application-readiness phases live in [ChatsController]; neither a local
     * subscription nor this device-wide relay count can mark that account
     * ready. The pool count is retained only to trigger an active-account
     * re-check when no relay is currently available.
     */
    internal val connectivitySignalOwner = ConnectivitySignalOwner()
    internal val connectivitySignals = connectivitySignalOwner.signals

    private fun updateConnectivitySignals(
        hasValidatedInternet: Boolean? = null,
        relaysConnected: Boolean? = null,
        hasActiveNetwork: Boolean? = null,
    ) = connectivitySignalOwner.update(hasValidatedInternet, relaysConnected, hasActiveNetwork)

    /**
     * Refresh [connectivitySignals] from the engine's relay-health snapshot.
     * No-op while backgrounded or without an active default route; OS internet
     * validation is not required. A failed read keeps the previous value rather
     * than flashing a guess, and a snapshot that straddled a
     * network transition is discarded via [connectivityNetworkGeneration].
     * The banner only changes state on evidence from the current network.
     */
    internal suspend fun refreshRelayConnectivity() {
        // No active default route needs no sample: the write clamp already pinned
        // the signal false, and pool counts read without a route are stale.
        if (!host.appInForeground || !connectivitySignals.value.hasAppNetwork) return
        val generation = connectivitySignalOwner.captureNetworkGeneration()
        val health = runCatchingCancellable { host.readRelayHealth() }.getOrNull()
        // A snapshot that straddled a network transition describes the wrong
        // network; drop it — the next poll is ≤2s out.
        if (health == null || !connectivitySignalOwner.isNetworkGenerationCurrent(generation)) return
        updateConnectivitySignals(
            relaysConnected =
                relaysConnectedFromHealth(
                    connectedRelays = health.connected.toInt(),
                    totalRelays = health.totalRelays.toInt(),
                ),
        )
    }

    /**
     * Register the process-lifetime default-network callback that keeps
     * [activeNetworkTypesSnapshot]/[hasActiveNetworkSnapshot] current. Runs off
     * the main thread (see `init`): registration and the one-shot seed query
     * are themselves binder IPCs. The callback is never unregistered because
     * [WhiteNoiseAppState] has no teardown — it lives as long as the process.
     */
    internal fun registerActiveNetworkListener() {
        val cm =
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
                ?: return
        // Seed before registering so the first composition doesn't read an
        // empty snapshot while the callback's initial dispatch is in flight;
        // that dispatch then overwrites the seed with the same current state.
        runCatchingCancellable {
            val network = cm.activeNetwork
            hasActiveNetworkSnapshot = activeDefaultNetwork.seed(network?.networkHandle)
            updateConnectivitySignals(
                hasValidatedInternet = hasValidatedInternet(),
                hasActiveNetwork = hasActiveNetworkSnapshot,
            )
            activeNetworkTypesSnapshot =
                network?.let { cm.getNetworkCapabilities(it) }?.let(::networkTypesFor) ?: emptySet()
            seedSystemSaverSnapshot()
            if (network != null) host.schedulePendingPushWakeCatchUpDrain()
        }.onFailure {
            // Restricted profiles can throw from the connectivity queries; the
            // empty snapshots are the same conservative offline default the
            // callback path falls back to.
            appStateDebug(it) { "network snapshot seed failed: ${it.readableMessage()}" }
        }
        runCatchingCancellable {
            cm.registerDefaultNetworkCallback(
                object : android.net.ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: android.net.Network) {
                        // A new identity waits conservatively for capabilities. A duplicate announcement
                        // preserves capabilities already known for this same default network.
                        val update = activeDefaultNetwork.available(network.networkHandle)
                        noteActiveNetworkSnapshot(
                            isOnline = true,
                            networkTypes = if (update.identityChanged) emptySet() else activeNetworkTypesSnapshot,
                            identityChanged = update.identityChanged,
                        )
                    }

                    override fun onCapabilitiesChanged(
                        network: android.net.Network,
                        networkCapabilities: android.net.NetworkCapabilities,
                    ) {
                        if (!activeDefaultNetwork.isCurrent(network.networkHandle)) return
                        refreshSystemSaverFromLiveState()
                        noteActiveNetworkSnapshot(
                            isOnline = true,
                            networkTypes = networkTypesFor(networkCapabilities),
                        )
                    }

                    override fun onLost(network: android.net.Network) {
                        val replacement = runCatching { cm.activeNetwork }.getOrNull()?.takeUnless { it == network }
                        val update =
                            activeDefaultNetwork.lost(
                                networkHandle = network.networkHandle,
                                replacementNetworkHandle = replacement?.networkHandle,
                            ) ?: return
                        refreshSystemSaverFromLiveState()
                        noteActiveNetworkSnapshot(
                            isOnline = update.hasActiveNetwork,
                            identityChanged = update.identityChanged,
                        )
                    }
                },
            )
        }.onFailure {
            // Too many callbacks / SecurityException: keep the seeded snapshot
            // rather than crash; it just won't track later connectivity changes.
            appStateDebug(it) { "default network callback registration failed: ${it.readableMessage()}" }
        }
        registerValidatedInternetListener(cm)
        registerSystemSaverListener()
    }

    /** Seeds the startup Battery Saver, low-battery, and metered Data Saver snapshots off Main. */
    private fun seedSystemSaverSnapshot() {
        synchronized(systemSaverLock) {
            batteryLowSnapshot = context.readBatteryLow()
            systemSaverRestrictedSnapshot =
                context.readSystemSaverRestrictingAutomaticDownloads(batteryLow = batteryLowSnapshot)
        }
    }

    /** Re-evaluates Battery Saver and metered Data Saver while preserving the live low-battery snapshot. */
    private fun refreshSystemSaverFromLiveState() {
        synchronized(systemSaverLock) {
            publishSystemSaverRestrictedLocked(
                context.readSystemSaverRestrictingAutomaticDownloads(batteryLow = batteryLowSnapshot),
            )
        }
    }

    /** Re-reads low-battery and saver state on one lane after receiver registration closes the startup window. */
    private fun reseedSystemSaverAfterRegistration() {
        synchronized(systemSaverLock) {
            batteryLowSnapshot = context.readBatteryLow()
            publishSystemSaverRestrictedLocked(
                context.readSystemSaverRestrictingAutomaticDownloads(batteryLow = batteryLowSnapshot),
            )
        }
    }

    /** Tracks OS Battery Saver, low-battery, and Data Saver toggles so native automatic permissions stay current. */
    private fun registerSystemSaverListener() {
        val filter =
            IntentFilter().apply {
                addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
                addAction(ConnectivityManager.ACTION_RESTRICT_BACKGROUND_CHANGED)
                addAction(Intent.ACTION_BATTERY_LOW)
                addAction(Intent.ACTION_BATTERY_OKAY)
            }
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context,
                    intent: Intent?,
                ) {
                    when (intent?.action) {
                        Intent.ACTION_BATTERY_LOW -> noteBatteryLow(true)
                        Intent.ACTION_BATTERY_OKAY -> noteBatteryLow(false)
                        else -> refreshSystemSaverFromLiveState()
                    }
                }
            }
        runCatchingCancellable {
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            // Re-read after registration to close the window between the startup seed and receiver attachment.
            reseedSystemSaverAfterRegistration()
        }.onFailure {
            appStateDebug(it) { "system saver receiver registration failed: ${it.readableMessage()}" }
        }
    }

    /** Updates the low-battery snapshot and refreshes native automatic permissions when restriction changes. */
    internal fun noteBatteryLow(low: Boolean) {
        synchronized(systemSaverLock) {
            batteryLowSnapshot = low
            publishSystemSaverRestrictedLocked(
                context.readSystemSaverRestrictingAutomaticDownloads(batteryLow = low),
            )
        }
    }

    /** Updates the Battery Saver / low-battery / metered Data Saver snapshot and refreshes native permissions. */
    internal fun noteSystemSaverRestricted(restricted: Boolean) {
        synchronized(systemSaverLock) {
            publishSystemSaverRestrictedLocked(restricted)
        }
    }

    private fun publishSystemSaverRestrictedLocked(restricted: Boolean) {
        if (systemSaverRestrictedSnapshot == restricted) return
        systemSaverRestrictedSnapshot = restricted
        host.requestNetworkPermissionRefresh()
    }

    /**
     * Track validated physical upstreams independently from the app-default
     * network. A VPN is allowed to remain the default network, but it cannot by
     * itself prove that packets can leave the device: a stranded tunnel may
     * keep stale INTERNET/VALIDATED capabilities after losing its upstream.
     *
     * VALIDATED is mutable, so it is inspected in capability callbacks instead
     * of being placed in the request. NOT_VPN selects the Wi-Fi/cellular/etc.
     * upstream beneath a healthy tunnel and excludes the stale tunnel itself.
     */
    @Suppress("DEPRECATION") // Only platform API that can seed every non-default upstream before callbacks arrive.
    private fun registerValidatedInternetListener(cm: android.net.ConnectivityManager) {
        val request =
            android.net.NetworkRequest
                .Builder()
                .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
        val callback =
            object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(
                    network: android.net.Network,
                    networkCapabilities: android.net.NetworkCapabilities,
                ) {
                    notePhysicalNetwork(network.networkHandle, networkCapabilities.providesValidatedNonVpnInternet())
                }

                override fun onLost(network: android.net.Network) {
                    notePhysicalNetwork(network.networkHandle, available = false)
                }
            }
        runCatchingCancellable {
            synchronized(this) {
                validatedInternetNetworks.seedAtomically {
                    // Callbacks apply after both the initial membership and recovery baseline are ready.
                    cm.registerNetworkCallback(request, callback)
                    cm.allNetworks.associate { network ->
                        network.networkHandle to
                            (cm.getNetworkCapabilities(network)?.providesValidatedNonVpnInternet() == true)
                    }
                }
                usableValidatedInternetRecovery.seed(
                    hasActiveDefaultNetwork = hasActiveNetworkSnapshot,
                    hasValidatedPhysicalNetwork = validatedInternetNetworks.hasValidatedInternet(),
                )
                noteUsableValidatedInternetSnapshot()
            }
        }.onFailure {
            // Conservative failure mode: setup stays gated rather than treating
            // an unverified or VPN-only network as usable internet.
            appStateDebug(it) { "validated internet callback registration failed: ${it.readableMessage()}" }
        }
    }

    /** Apply only changed route identity or transport policy. Unrelated capability ticks end here. */
    internal fun noteActiveNetworkSnapshot(
        isOnline: Boolean,
        networkTypes: Set<MediaAutoDownloadNetwork>? = null,
        identityChanged: Boolean = false,
    ) {
        val shouldDrain =
            synchronized(this) {
                val wasOnline = hasActiveNetworkSnapshot
                val previousTypes = activeNetworkTypesSnapshot
                val types = if (isOnline) networkTypes.orEmpty() else emptySet()
                if (!identityChanged && wasOnline == isOnline && previousTypes == types) return
                if (identityChanged) connectivitySignalOwner.noteNetworkIdentityChange()
                hasActiveNetworkSnapshot = isOnline
                activeNetworkTypesSnapshot = types
                if (backupNetworkInputsChanged(previousTypes, types)) reportHistoryBackupConditions()
                noteUsableValidatedInternetSnapshot()
                // A reachable route can drain pending pushes even if it never remains OS-validated.
                isOnline && (!wasOnline || identityChanged)
            }
        if (shouldDrain) host.schedulePendingPushWakeCatchUpDrain()
    }

    /** Retain physical identities for permission snapshots even when another upstream stays validated. */
    @Synchronized
    private fun notePhysicalNetwork(
        handle: Long,
        available: Boolean,
    ) {
        if (validatedInternetNetworks.update(handle, available)) noteUsableValidatedInternetSnapshot()
    }

    /** Publish reachability immediately and delay only the expensive offline-to-online wake. */
    @Synchronized
    internal fun noteUsableValidatedInternetSnapshot() {
        val recovery =
            usableValidatedInternetRecovery.update(
                hasActiveDefaultNetwork = hasActiveNetworkSnapshot,
                hasValidatedPhysicalNetwork = validatedInternetNetworks.hasValidatedInternet(),
            )
        updateConnectivitySignals(
            hasValidatedInternet = recovery.hasUsableInternet,
            hasActiveNetwork = hasActiveNetworkSnapshot,
        )
        host.requestNetworkPermissionRefresh()
        if (!recovery.hasUsableInternet) {
            pendingRecovery?.cancel()
            pendingRecovery = null
        }
        if (recovery.restored) {
            pendingRecovery =
                recoveryScope.launch {
                    delay(USABLE_INTERNET_SETTLE_MILLIS)
                    publishSettledRecovery()
                }
        }
    }

    /** Commit only the timer that survived the latest outage, ordered with snapshot updates. */
    private suspend fun publishSettledRecovery() {
        val coroutine = currentCoroutineContext()
        synchronized(this) {
            coroutine.ensureActive()
            pendingRecovery = null
            if (!hasValidatedInternet()) return
            host.onUsableInternetRestoring()
            AvatarLoadRecovery.onNetworkRestored()
            validatedConnectivityRecoveryGenerationMutable.update { generation -> generation + 1 }
            host.onUsableInternetRestored(validatedConnectivityRecoveryGenerationMutable.value)
        }
    }
}

/** Charging needs to be read again only if the default route's Wi-Fi or metering fact changed. */
private fun backupNetworkInputsChanged(
    previous: Set<MediaAutoDownloadNetwork>,
    current: Set<MediaAutoDownloadNetwork>,
): Boolean =
    (MediaAutoDownloadNetwork.WiFi in previous) != (MediaAutoDownloadNetwork.WiFi in current) ||
        (MediaAutoDownloadNetwork.Metered in previous) != (MediaAutoDownloadNetwork.Metered in current)
