package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.RelayHealthFfi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** The usable-internet recovery edge and relay sampling that [AppNetworkConnectivity] owns. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class AppNetworkConnectivityTest {
    private val host = RecordingHost()
    private val recoveryClock = TestCoroutineScheduler()
    private var nowMs = 10_000L
    private var backupReports = 0
    private val connectivity =
        AppNetworkConnectivity(
            context = ApplicationProvider.getApplicationContext(),
            host = host,
            recoveryScope = CoroutineScope(StandardTestDispatcher(recoveryClock)),
            reportHistoryBackupConditions = { backupReports++ },
            monotonicClock = { nowMs },
        )

    /**
     * Each offline-to-usable transition wakes recovery once: resume work runs before the generation advances,
     * and the restored callback carries the generation already published to pending sends.
     */
    @Test
    fun usableInternetRestoreFiresOncePerOutageWithThePublishedGeneration() {
        connectivity.usableValidatedInternetRecovery.seed(
            hasActiveDefaultNetwork = false,
            hasValidatedPhysicalNetwork = false,
        )
        connectivity.validatedInternetNetworks.update(networkHandle = WIFI, available = true)
        connectivity.noteUsableValidatedInternetSnapshot()
        assertEquals("validation without a default route is not usable internet", emptyList<String>(), host.edges)
        connectivity.noteActiveNetworkSnapshot(isOnline = true, networkTypes = setOf(MediaAutoDownloadNetwork.WiFi))
        connectivity.noteActiveNetworkSnapshot(isOnline = true, networkTypes = setOf(MediaAutoDownloadNetwork.WiFi))
        recoveryClock.advanceUntilIdle()
        assertEquals(listOf("restoring@0", "restored:1@1"), host.edges)
        assertTrue(connectivity.connectivitySignals.value.hasValidatedInternet)
        connectivity.noteActiveNetworkSnapshot(isOnline = false)
        assertFalse(connectivity.connectivitySignals.value.hasValidatedInternet)
        connectivity.noteActiveNetworkSnapshot(isOnline = true)
        recoveryClock.advanceUntilIdle()
        assertEquals(listOf("restoring@0", "restored:1@1", "restoring@1", "restored:2@2"), host.edges)
    }

    /** A relay sample read across a network identity change describes the old network and must not move the banner. */
    @Test
    fun relaySampleThatStraddledANetworkChangeIsDropped() =
        runBlocking {
            connectivity.noteActiveNetworkSnapshot(isOnline = true)
            assertTrue(connectivity.connectivitySignals.value.relaysConnected)
            host.duringRead = { connectivity.connectivitySignalOwner.noteNetworkIdentityChange() }
            connectivity.refreshRelayConnectivity()
            assertTrue(connectivity.connectivitySignals.value.relaysConnected)
            host.duringRead = {}
            connectivity.refreshRelayConnectivity()
            assertFalse(connectivity.connectivitySignals.value.relaysConnected)
        }

    /** A backgrounded app or a missing route takes no relay sample, so no stale pool count reaches the banner. */
    @Test
    fun relaySamplingNeedsForegroundAndAnActiveRoute() =
        runBlocking {
            connectivity.refreshRelayConnectivity()
            assertEquals("no active route", 0, host.healthReads)
            connectivity.noteActiveNetworkSnapshot(isOnline = true)
            host.appInForeground = false
            connectivity.refreshRelayConnectivity()
            assertEquals("backgrounded", 0, host.healthReads)
            assertTrue(connectivity.connectivitySignals.value.relaysConnected)
        }

    /** Registering while already online drains an armed push catch-up without inventing a recovery edge. */
    @Test
    fun onlineRegistrationDrainsArmedCatchUpWithoutARecoveryEdge() {
        connectivity.registerActiveNetworkListener()
        assertEquals(1, host.drainSchedules)
        assertEquals(emptyList<String>(), host.edges)
    }

    /** Capability ticks with unchanged network inputs do not wake any consumer. */
    @Test
    fun unrelatedCapabilityTicksOnBothCallbacksDoNotWakeConsumers() {
        val manager =
            ApplicationProvider.getApplicationContext<Context>().getSystemService(ConnectivityManager::class.java)
        connectivity.registerActiveNetworkListener()
        val callbacks = shadowOf(manager).networkCallbacks.toList()
        val wifi = ShadowNetwork.newInstance(WIFI_NET_ID)
        val capabilities = ShadowNetworkCapabilities.newInstance()
        shadowOf(capabilities).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        callbacks.forEach { it.onAvailable(wifi) }
        callbacks.forEach { it.onCapabilitiesChanged(wifi, capabilities) }
        val refreshes = host.permissionRefreshes
        val drains = host.drainSchedules
        val reports = backupReports

        shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_CONGESTED)
        callbacks.forEach { it.onCapabilitiesChanged(wifi, capabilities) }

        assertEquals("attachment permission refreshes", refreshes, host.permissionRefreshes)
        assertEquals("push catch-up checks", drains, host.drainSchedules)
        assertEquals("backup reports that read battery state", reports, backupReports)

        shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        callbacks.forEach { it.onCapabilitiesChanged(wifi, capabilities) }
        assertEquals("a metering transition applies permission policy", refreshes + 1, host.permissionRefreshes)
        assertEquals(reports + 1, backupReports)
        assertEquals(drains, host.drainSchedules)
    }

    /** A flap cancels the old wake and emits only once after the final usable route settles. */
    @Test
    fun reconnectWaitsForUsableInternetToSettle() {
        connectivity.usableValidatedInternetRecovery.seed(false, false)
        connectivity.validatedInternetNetworks.update(networkHandle = WIFI, available = true)
        connectivity.noteActiveNetworkSnapshot(isOnline = true)
        recoveryClock.advanceTimeBy(500)
        connectivity.noteActiveNetworkSnapshot(isOnline = false)
        connectivity.noteActiveNetworkSnapshot(isOnline = true)

        recoveryClock.advanceTimeBy(300)
        assertTrue(connectivity.hasValidatedInternet())
        assertEquals(emptyList<String>(), host.edges)
        recoveryClock.advanceUntilIdle()
        assertEquals(listOf("restoring@0", "restored:1@1"), host.edges)

        connectivity.noteActiveNetworkSnapshot(isOnline = false)
        connectivity.noteActiveNetworkSnapshot(isOnline = true)
        connectivity.noteActiveNetworkSnapshot(isOnline = false)
        recoveryClock.advanceUntilIdle()
        assertFalse(connectivity.hasValidatedInternet())
        assertEquals("no wake without a usable route", 1L, connectivity.validatedConnectivityRecoveryGeneration.value)
    }

    /** Both callback orders keep the route-based push check if validation falls away before settlement. */
    @Test
    fun routeRestorationSchedulesPushDrainWhenValidationIsBrief() {
        connectivity.usableValidatedInternetRecovery.seed(false, false)

        connectivity.noteActiveNetworkSnapshot(isOnline = true)
        connectivity.validatedInternetNetworks.update(networkHandle = WIFI, available = true)
        connectivity.noteUsableValidatedInternetSnapshot()
        connectivity.validatedInternetNetworks.update(networkHandle = WIFI, available = false)
        connectivity.noteUsableValidatedInternetSnapshot()
        recoveryClock.advanceUntilIdle()
        assertEquals("default callback first", 1, host.drainSchedules)
        assertEquals(emptyList<String>(), host.edges)

        connectivity.noteActiveNetworkSnapshot(isOnline = false)
        connectivity.validatedInternetNetworks.update(networkHandle = WIFI, available = true)
        connectivity.noteUsableValidatedInternetSnapshot()
        connectivity.noteActiveNetworkSnapshot(isOnline = true)
        connectivity.validatedInternetNetworks.update(networkHandle = WIFI, available = false)
        connectivity.noteUsableValidatedInternetSnapshot()
        recoveryClock.advanceUntilIdle()
        assertEquals("physical callback first", 2, host.drainSchedules)
        assertEquals(emptyList<String>(), host.edges)
        assertTrue(connectivity.hasActiveNetwork())
    }

    /** A new default network starts with no transport types, so auto-download waits for its capabilities. */
    @Test
    fun newDefaultNetworkClearsTheOldNetworksTransportTypes() {
        val manager =
            ApplicationProvider.getApplicationContext<Context>().getSystemService(ConnectivityManager::class.java)
        connectivity.registerActiveNetworkListener()
        // The default-network and validated-internet callbacks both see every change, as on a device.
        val callbacks = shadowOf(manager).networkCallbacks.toList()
        val wifi = ShadowNetwork.newInstance(WIFI_NET_ID)
        val wifiCapabilities =
            ShadowNetworkCapabilities.newInstance().also { capabilities ->
                shadowOf(capabilities).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)
            }
        callbacks.forEach { it.onAvailable(wifi) }
        callbacks.forEach { it.onCapabilitiesChanged(wifi, wifiCapabilities) }
        assertTrue(connectivity.activeNetworkTypes().isNotEmpty())
        val previousDrains = host.drainSchedules
        val other = ShadowNetwork.newInstance(OTHER_NET_ID)
        callbacks.forEach { it.onAvailable(other) }
        assertEquals(emptySet<MediaAutoDownloadNetwork>(), connectivity.activeNetworkTypes())
        callbacks.forEach { it.onCapabilitiesChanged(other, wifiCapabilities) }
        callbacks.forEach { it.onLost(wifi) }
        assertTrue(connectivity.activeNetworkTypes().isNotEmpty())
        assertEquals("same-policy handover drains once", previousDrains + 1, host.drainSchedules)
    }

    /** Low-battery and battery-okay broadcasts pause and resume live native automatic permissions. */
    @Test
    fun batteryLowAndOkayBroadcastsRefreshNativeAutomaticPermissions() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(ConnectivityManager::class.java)
        connectivity.registerActiveNetworkListener()
        val callbacks = shadowOf(manager).networkCallbacks.toList()
        val wifi = ShadowNetwork.newInstance(WIFI_NET_ID)
        val wifiCapabilities =
            ShadowNetworkCapabilities.newInstance().also { capabilities ->
                shadowOf(capabilities).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)
            }
        callbacks.forEach { it.onAvailable(wifi) }
        callbacks.forEach { it.onCapabilitiesChanged(wifi, wifiCapabilities) }
        assertFalse(connectivity.isSystemSaverRestrictingAutomaticDownloads())
        val baselineRefreshes = host.permissionRefreshes

        context.sendBroadcast(Intent(Intent.ACTION_BATTERY_LOW))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(connectivity.isSystemSaverRestrictingAutomaticDownloads())
        assertEquals(baselineRefreshes + 1, host.permissionRefreshes)

        // Capability updates while still low-battery must keep automatic downloads restricted.
        callbacks.forEach { it.onCapabilitiesChanged(wifi, wifiCapabilities) }
        assertTrue(connectivity.isSystemSaverRestrictingAutomaticDownloads())

        context.sendBroadcast(Intent(Intent.ACTION_BATTERY_OKAY))
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(connectivity.isSystemSaverRestrictingAutomaticDownloads())
        assertEquals(baselineRefreshes + 2, host.permissionRefreshes)
    }

    /** A connectivity callback racing ACTION_BATTERY_LOW cannot publish a stale unrestricted snapshot. */
    @Test
    fun connectivityRefreshCannotOverwriteConcurrentBatteryLowRestriction() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val manager = baseContext.getSystemService(ConnectivityManager::class.java)
        val enteredConnectivityRead = CountDownLatch(1)
        val releaseConnectivityRead = CountDownLatch(1)
        val blockNextConnectivityRead = AtomicBoolean(false)
        val gatedContext =
            object : ContextWrapper(baseContext) {
                override fun getSystemService(name: String): Any? {
                    if (name == Context.POWER_SERVICE && blockNextConnectivityRead.compareAndSet(true, false)) {
                        enteredConnectivityRead.countDown()
                        assertTrue(releaseConnectivityRead.await(5, TimeUnit.SECONDS))
                    }
                    return super.getSystemService(name)
                }
            }
        val racedHost = RecordingHost()
        val racedConnectivity =
            AppNetworkConnectivity(
                context = gatedContext,
                host = racedHost,
                recoveryScope = CoroutineScope(StandardTestDispatcher(recoveryClock)),
                reportHistoryBackupConditions = { backupReports++ },
            )
        racedConnectivity.registerActiveNetworkListener()
        val callbacks = shadowOf(manager).networkCallbacks.toList()
        val wifi = ShadowNetwork.newInstance(WIFI_NET_ID)
        val wifiCapabilities =
            ShadowNetworkCapabilities.newInstance().also { capabilities ->
                shadowOf(capabilities).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)
            }
        callbacks.forEach { it.onAvailable(wifi) }
        callbacks.forEach { it.onCapabilitiesChanged(wifi, wifiCapabilities) }
        assertFalse(racedConnectivity.isSystemSaverRestrictingAutomaticDownloads())

        blockNextConnectivityRead.set(true)
        val connectivityThread =
            Thread {
                callbacks.forEach { it.onCapabilitiesChanged(wifi, wifiCapabilities) }
            }.apply { start() }
        assertTrue(enteredConnectivityRead.await(5, TimeUnit.SECONDS))

        val batteryLowFinished = CountDownLatch(1)
        val batteryThread =
            Thread {
                racedConnectivity.noteBatteryLow(true)
                batteryLowFinished.countDown()
            }.apply { start() }

        assertFalse(batteryLowFinished.await(100, TimeUnit.MILLISECONDS))
        releaseConnectivityRead.countDown()
        connectivityThread.join(5_000L)
        batteryThread.join(5_000L)
        assertFalse(connectivityThread.isAlive)
        assertFalse(batteryThread.isAlive)
        assertTrue(racedConnectivity.isSystemSaverRestrictingAutomaticDownloads())
    }

    /** VPN without a physical upstream, captive portal, and lost prior validation report confirmed no-internet. */
    @Test
    fun confirmedOsOfflineSignalsAndGrapheneRelayVeto() =
        runBlocking {
            connectivity.notePhysicalNetwork(handle = WIFI, physicalAvailable = false, validatedAvailable = false)
            connectivity.noteActiveNetworkSnapshot(
                isOnline = true,
                identityChanged = true,
                defaultCapabilities = DefaultNetworkCapabilities(isVpn = true, isValidated = true),
            )
            assertTrue(
                "VPN without physical upstream is offline",
                connectivity.connectivitySignals.value.hasConfirmedNoInternet,
            )

            // Physical upstream returns beneath VPN: usable route restored.
            connectivity.notePhysicalNetwork(handle = WIFI, physicalAvailable = true, validatedAvailable = false)
            assertFalse(
                "VPN with physical upstream is usable even if OS probes are blocked",
                connectivity.connectivitySignals.value.hasConfirmedNoInternet,
            )

            // Non-VPN captive portal reports offline until relays connect.
            connectivity.noteActiveNetworkSnapshot(
                isOnline = true,
                identityChanged = true,
                defaultCapabilities = DefaultNetworkCapabilities(isVpn = false, hasCaptivePortal = true),
            )
            assertTrue(connectivity.connectivitySignals.value.hasConfirmedNoInternet)

            // Validation gained then lost on the same non-VPN handle reports offline.
            connectivity.noteActiveNetworkSnapshot(
                isOnline = true,
                identityChanged = true,
                defaultCapabilities = DefaultNetworkCapabilities(isVpn = false, isValidated = true),
            )
            assertFalse(connectivity.connectivitySignals.value.hasConfirmedNoInternet)
            connectivity.noteActiveNetworkSnapshot(
                isOnline = true,
                defaultCapabilities = DefaultNetworkCapabilities(isVpn = false, isValidated = false),
            )
            assertTrue(connectivity.connectivitySignals.value.hasConfirmedNoInternet)
        }

    /** Foreground relay wakes run on route restore and handoff edges, rate-limited so bursts never hammer relays. */
    @Test
    fun foregroundRelayWakeFiresOnRestoreAndHandoffWithRateLimit() {
        connectivity.noteActiveNetworkSnapshot(isOnline = true, identityChanged = true)
        assertEquals(1, host.foregroundRelayWakes)

        // Immediate handle switch within the rate-limit window does not double-wake.
        connectivity.noteActiveNetworkSnapshot(isOnline = true, identityChanged = true)
        assertEquals(1, host.foregroundRelayWakes)

        // After the rate-limit window, a Wi-Fi <-> cellular handoff wakes disconnected relays immediately.
        nowMs += FOREGROUND_RELAY_WAKE_MIN_INTERVAL_MILLIS
        connectivity.noteActiveNetworkSnapshot(isOnline = true, identityChanged = true)
        assertEquals(2, host.foregroundRelayWakes)
    }

    /** VPN enabled over validated Wi-Fi tracks upstream loss, and full physical outage clears stale loss on return. */
    @Test
    fun vpnUpstreamValidationSyncsOnActivationAndClearsAcrossPhysicalOutage() {
        // Validated Wi-Fi is already present before the VPN tunnel becomes the default network.
        connectivity.notePhysicalNetwork(handle = WIFI, physicalAvailable = true, validatedAvailable = true)
        connectivity.noteActiveNetworkSnapshot(
            isOnline = true,
            identityChanged = true,
            defaultCapabilities = DefaultNetworkCapabilities(isVpn = true, isValidated = true),
        )
        assertFalse(connectivity.connectivitySignals.value.hasConfirmedNoInternet)

        // Wi-Fi stays associated but loses OS validation: VPN inherits upstream validation loss immediately.
        connectivity.notePhysicalNetwork(handle = WIFI, physicalAvailable = true, validatedAvailable = false)
        assertTrue(connectivity.connectivitySignals.value.hasConfirmedNoInternet)

        // Full physical outage removes the upstream, then an unvalidated physical link returns (pre-probe).
        connectivity.notePhysicalNetwork(handle = WIFI, physicalAvailable = false, validatedAvailable = false)
        assertTrue(connectivity.connectivitySignals.value.hasConfirmedNoInternet)
        connectivity.notePhysicalNetwork(handle = WIFI, physicalAvailable = true, validatedAvailable = false)
        assertFalse(
            "physical reconnect beneath VPN must not inherit stale validationLost before OS probes run",
            connectivity.connectivitySignals.value.hasConfirmedNoInternet,
        )
    }

    /** A relay sample started before a default-network handoff is rejected atomically under lock. */
    @Test
    fun staleRelaySampleAfterRouteHandoffIsRejectedAtomically() =
        runBlocking {
            connectivity.noteActiveNetworkSnapshot(isOnline = true, identityChanged = true)
            host.duringRead = {
                connectivity.noteActiveNetworkSnapshot(
                    isOnline = true,
                    identityChanged = true,
                    defaultCapabilities = DefaultNetworkCapabilities(isVpn = false, hasCaptivePortal = true),
                )
            }
            connectivity.refreshRelayConnectivity()
            val signals = connectivity.connectivitySignals.value
            assertFalse(signals.relayHealthObserved)
            assertTrue(signals.hasConfirmedNoInternet)
        }

    /** Invalidation clears relay evidence, fences in-flight reads, and preserves networkGeneration. */
    @Test
    fun invalidateRelayHealthClearsConnectedEvidenceAndRejectsInFlightSample() =
        runBlocking {
            connectivity.noteActiveNetworkSnapshot(isOnline = true, identityChanged = true)
            val generationBefore = connectivity.captureNetworkGeneration()
            var nowMs = 1_000L
            val cooldown = ForegroundCatchUpCooldown(elapsedRealtimeMs = { nowMs })
            val beforeKey = AccountCatchUpKey("personal", runtimeGeneration = 4, networkGeneration = generationBefore)
            cooldown.recordSuccess(beforeKey)

            host.duringRead = { connectivity.invalidateRelayHealth() }
            connectivity.refreshRelayConnectivity()

            val afterInvalidation = connectivity.connectivitySignals.value
            assertFalse(afterInvalidation.relayHealthObserved)
            assertFalse(afterInvalidation.relaysConfirmedConnected)
            assertFalse(afterInvalidation.relaysConnected)
            assertEquals(generationBefore, connectivity.captureNetworkGeneration())

            nowMs += 2_000L
            val afterKey =
                AccountCatchUpKey(
                    accountRef = "personal",
                    runtimeGeneration = 4,
                    networkGeneration = connectivity.captureNetworkGeneration(),
                )
            assertTrue(cooldown.shouldSkip(afterKey, pendingPushWakeGeneration = 0L))
        }

    /** Records recovery callbacks with the generation visible at each one and serves a fully disconnected pool. */
    private inner class RecordingHost : AppNetworkConnectivityHost {
        override var appInForeground = true
        val edges = mutableListOf<String>()
        var healthReads = 0
        var foregroundRelayWakes = 0
        var duringRead: () -> Unit = {}

        override fun wakeDisconnectedRelaysForForegroundConnectivity() {
            foregroundRelayWakes++
        }

        /** Serves a pool with no connected relay after running the test's in-flight action. */
        override suspend fun readRelayHealth(): RelayHealthFfi {
            healthReads++
            duringRead()
            return disconnectedPool()
        }

        var drainSchedules = 0
        var permissionRefreshes = 0

        /** Counts push-wake drain requests. */
        override fun schedulePendingPushWakeCatchUpDrain() {
            drainSchedules++
        }

        /** Counts permission refreshes requested by the Android listener. */
        override fun requestNetworkPermissionRefresh() {
            permissionRefreshes++
        }

        /** Records the resume step with the generation it observed. */
        override fun onUsableInternetRestoring() {
            edges += "restoring@${connectivity.validatedConnectivityRecoveryGeneration.value}"
        }

        /** Records the delivered generation beside the one already published. */
        override fun onUsableInternetRestored(generation: Long) {
            edges += "restored:$generation@${connectivity.validatedConnectivityRecoveryGeneration.value}"
        }
    }

    private companion object {
        const val WIFI = 101L
        const val WIFI_NET_ID = 7
        const val OTHER_NET_ID = 8

        /** A relay pool of three relays with none connected. */
        fun disconnectedPool() =
            RelayHealthFfi(
                sdkBacked = true,
                totalRelays = 3u,
                initialized = 3u,
                pending = 0u,
                connecting = 0u,
                connected = 0u,
                disconnected = 3u,
                terminated = 0u,
                banned = 0u,
                sleeping = 0u,
                connectionAttempts = 3u,
                connectionSuccesses = 0u,
                notificationForwarderRunning = false,
                notificationForwarderRestarts = 0uL,
                notificationForwarderLagIncidents = 0uL,
                notificationForwarderLaggedNotifications = 0uL,
                notificationForwarderPanics = 0uL,
                notificationForwarderUnexpectedExits = 0uL,
            )
    }
}
