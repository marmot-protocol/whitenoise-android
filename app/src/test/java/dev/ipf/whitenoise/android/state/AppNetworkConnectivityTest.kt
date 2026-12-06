package dev.ipf.whitenoise.android.state

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.RelayHealthFfi
import kotlinx.coroutines.runBlocking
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

/** The usable-internet recovery edge and relay sampling that [AppNetworkConnectivity] owns. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class AppNetworkConnectivityTest {
    private val host = RecordingHost()
    private val connectivity = AppNetworkConnectivity(ApplicationProvider.getApplicationContext(), host)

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
        assertEquals(listOf("restoring@0", "restored:1@1"), host.edges)
        assertTrue(connectivity.connectivitySignals.value.hasValidatedInternet)

        connectivity.noteActiveNetworkSnapshot(isOnline = false)
        assertFalse(connectivity.connectivitySignals.value.hasValidatedInternet)
        connectivity.noteActiveNetworkSnapshot(isOnline = true)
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

        val other = ShadowNetwork.newInstance(OTHER_NET_ID)
        callbacks.forEach { it.onAvailable(other) }

        assertEquals(emptySet<MediaAutoDownloadNetwork>(), connectivity.activeNetworkTypes())
    }

    /** Records recovery callbacks with the generation visible at each one and serves a fully disconnected pool. */
    private inner class RecordingHost : AppNetworkConnectivityHost {
        override var appInForeground = true
        val edges = mutableListOf<String>()
        var healthReads = 0
        var duringRead: () -> Unit = {}

        /** Serves a pool with no connected relay after running the test's in-flight action. */
        override suspend fun readRelayHealth(): RelayHealthFfi {
            healthReads++
            duringRead()
            return disconnectedPool()
        }

        var drainSchedules = 0

        /** Counts push-wake drain requests. */
        override fun schedulePendingPushWakeCatchUpDrain() {
            drainSchedules++
        }

        /** Permission refreshes are outside these cases. */
        override fun requestNetworkPermissionRefresh() = Unit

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
