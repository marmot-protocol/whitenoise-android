package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ValidatedInternetNetworkTrackerTest {
    /** Snapshot identities survive duplicate announcements and are detached from later physical handovers. */
    @Test
    fun permissionSnapshotRetainsDefaultAndPhysicalIdentities() {
        val default = ActiveDefaultNetworkTracker()
        default.seed(1L)
        assertFalse(default.available(1L).identityChanged)
        assertEquals(1L, default.identitySnapshot())
        assertTrue(default.available(2L).identityChanged)
        assertEquals(2L, default.identitySnapshot())
        assertEquals(null, default.lost(1L, null))
        assertEquals(2L, default.identitySnapshot())
        val physical = ValidatedInternetNetworkTracker()
        physical.seedAtomically { mapOf(3L to true, 4L to false) }
        val initial = physical.identitySnapshot()
        physical.update(4L, true)
        physical.update(3L, available = false)
        assertEquals(setOf(3L), initial)
        assertEquals(setOf(4L), physical.identitySnapshot())
    }

    /** Foreground route changes fence samples independently of OS validation. */
    @Test
    fun foregroundRouteChangesFenceProbesWithoutGrantingOsValidation() {
        val owner = ConnectivitySignalOwner()
        owner.update(hasValidatedInternet = false, hasActiveNetwork = true, relaysConnected = true)
        val generation = owner.captureNetworkGeneration()
        assertTrue(owner.signals.value.hasAppNetwork)
        assertFalse(owner.signals.value.hasValidatedInternet)
        assertTrue(owner.signals.value.relaysConnected)
        owner.update(hasActiveNetwork = false)
        assertFalse(owner.isNetworkGenerationCurrent(generation))
        assertFalse(owner.signals.value.hasAppNetwork)
        assertFalse(owner.signals.value.relaysConnected)
    }

    @Test
    fun validationAloneDoesNotSupplyAForegroundRoute() {
        val owner = ConnectivitySignalOwner()
        owner.update(hasValidatedInternet = true)
        assertTrue(owner.signals.value.hasValidatedInternet)
        assertFalse(owner.signals.value.hasAppNetwork)
        assertFalse(owner.signals.value.relaysConnected)
    }

    @Test
    fun usableRecoveryWakesOnlyAfterBothRouteAndValidatedUpstreamRecover() {
        val tracker = UsableValidatedInternetRecoveryTracker()
        tracker.seed(
            hasActiveDefaultNetwork = false,
            hasValidatedPhysicalNetwork = false,
        )

        val routeOnly =
            tracker.update(
                hasActiveDefaultNetwork = true,
                hasValidatedPhysicalNetwork = false,
            )
        assertFalse(routeOnly.hasUsableInternet)
        assertFalse(routeOnly.restored)

        val validated =
            tracker.update(
                hasActiveDefaultNetwork = true,
                hasValidatedPhysicalNetwork = true,
            )
        assertTrue(validated.hasUsableInternet)
        assertTrue(validated.restored)

        val duplicateCallback =
            tracker.update(
                hasActiveDefaultNetwork = true,
                hasValidatedPhysicalNetwork = true,
            )
        assertTrue(duplicateCallback.hasUsableInternet)
        assertFalse(duplicateCallback.restored)
    }

    @Test
    fun connectivitySignalGenerationChangesOnlyAtValidatedInternetEdges() {
        val owner = ConnectivitySignalOwner()

        owner.update(hasValidatedInternet = false)
        assertEquals(0L, owner.captureNetworkGeneration())
        owner.update(hasValidatedInternet = true)
        assertEquals(1L, owner.captureNetworkGeneration())
        owner.update(relaysConnected = false)
        assertEquals(1L, owner.captureNetworkGeneration())
        owner.update(hasValidatedInternet = false, relaysConnected = true)
        assertEquals(2L, owner.captureNetworkGeneration())
        assertFalse(owner.signals.value.relaysConnected)
    }

    /** Invalidates an in-flight probe when Android reports a replacement default network. */
    @Test
    fun defaultNetworkIdentityChangeAdvancesTheStaleCompletionFence() {
        val owner = ConnectivitySignalOwner()

        owner.update(hasValidatedInternet = true)
        owner.noteNetworkIdentityChange()

        assertEquals(2L, owner.captureNetworkGeneration())
        assertTrue(owner.signals.value.hasValidatedInternet)
    }

    @Test
    fun lateLossForOldDefaultCannotClearItsReplacement() {
        val tracker = ActiveDefaultNetworkTracker()
        tracker.seed(networkHandle = 1L)
        assertTrue(tracker.available(networkHandle = 2L).identityChanged)

        assertEquals(null, tracker.lost(networkHandle = 1L, replacementNetworkHandle = 2L))
        assertTrue(tracker.isCurrent(networkHandle = 2L))
    }

    @Test
    fun currentDefaultLossUsesAnAlreadyAvailableReplacement() {
        val tracker = ActiveDefaultNetworkTracker()
        tracker.seed(networkHandle = 1L)

        val replacement = requireNotNull(tracker.lost(networkHandle = 1L, replacementNetworkHandle = 2L))
        assertTrue(replacement.hasActiveNetwork)
        assertTrue(replacement.identityChanged)
        assertTrue(tracker.isCurrent(networkHandle = 2L))
        assertFalse(requireNotNull(tracker.lost(networkHandle = 2L, replacementNetworkHandle = null)).hasActiveNetwork)
    }

    @Test
    fun staleVpnCapabilitiesDoNotCountAsUsableInternet() {
        assertFalse(
            isValidatedNonVpnInternet(
                hasInternetCapability = true,
                hasValidatedCapability = true,
                hasNotVpnCapability = false,
            ),
        )
    }

    @Test
    fun physicalNetworkCountsOnlyAfterAndroidValidatesInternetAccess() {
        assertFalse(
            isValidatedNonVpnInternet(
                hasInternetCapability = true,
                hasValidatedCapability = false,
                hasNotVpnCapability = true,
            ),
        )
        assertTrue(
            isValidatedNonVpnInternet(
                hasInternetCapability = true,
                hasValidatedCapability = true,
                hasNotVpnCapability = true,
            ),
        )
    }

    @Test
    fun staleValidatedPhysicalNetworkCannotStandInForAnActiveDefaultNetwork() {
        assertFalse(
            hasUsableValidatedInternet(
                hasActiveDefaultNetwork = false,
                hasValidatedPhysicalNetwork = true,
            ),
        )
        assertFalse(
            hasUsableValidatedInternet(
                hasActiveDefaultNetwork = true,
                hasValidatedPhysicalNetwork = false,
            ),
        )
        assertTrue(
            hasUsableValidatedInternet(
                hasActiveDefaultNetwork = true,
                hasValidatedPhysicalNetwork = true,
            ),
        )
    }

    @Test
    fun initialSnapshotIsAvailableWithoutWaitingForACallback() {
        val tracker = ValidatedInternetNetworkTracker()

        assertTrue(
            tracker.seedAtomically {
                mapOf(
                    1L to true,
                    2L to false,
                )
            },
        )
        assertTrue(tracker.hasValidatedInternet())
    }

    @Test
    fun callbackAfterInitialSnapshotWinsTheAtomicHandoff() {
        val tracker = ValidatedInternetNetworkTracker()
        tracker.seedAtomically { mapOf(1L to true) }

        assertTrue(tracker.update(networkHandle = 1L, available = false))
        assertFalse(tracker.hasValidatedInternet())
    }

    @Test
    fun losingLastValidatedUpstreamClearsUsableInternet() {
        val tracker = ValidatedInternetNetworkTracker()
        tracker.update(
            networkHandle = 1L,
            available = true,
        )
        tracker.update(
            networkHandle = 2L,
            available = true,
        )

        assertTrue(tracker.update(networkHandle = 1L, available = false))
        assertTrue(tracker.hasValidatedInternet())
        assertTrue(tracker.update(networkHandle = 2L, available = false))
        assertFalse(tracker.hasValidatedInternet())
    }
}
