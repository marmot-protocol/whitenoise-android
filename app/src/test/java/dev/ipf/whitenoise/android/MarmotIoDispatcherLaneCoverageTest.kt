package dev.ipf.whitenoise.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** MDK/FFI dispatch stays on bounded lanes and profile hydration stays gated, so stalls cannot exhaust `Dispatchers.IO`. */
class MarmotIoDispatcherLaneCoverageTest {
    private val appState = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppState.kt")
    private val lanes = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/MarmotDispatchers.kt")

    @Test
    fun appStateWiresMarmotAndNotificationDispatchersToBoundedLanes() {
        val wiring = Regex("""\b(marmotIoDispatcher|notificationDispatcher)\s*(?::\s*CoroutineDispatcher)?\s*=\s*([\w.]+)""")
        val bound = wiring.findAll(appState).map { it.groupValues[1] to it.groupValues[2] }.toList()
        // The production constructor and the test-seam constructor default each declare both parameters.
        assertTrue("expected AppState to bind both dispatchers, found $bound", bound.size >= 4)
        bound
            .filter { (name, value) -> value != name }
            .forEach { (name, value) ->
                val lane = if (name == "marmotIoDispatcher") "MarmotDispatchers.marmotIo" else "MarmotDispatchers.notification"
                assertEquals("$name must use its bounded lane, not raw Dispatchers.IO", lane, value)
            }
    }

    @Test
    fun lanesAreLimitedParallelismViewsOfTheSharedIoPool() {
        assertEquals(2, Regex("""Dispatchers\.IO\.limitedParallelism\(""").findAll(lanes).count())
        assertTrue(lanes.contains("MARMOT_IO_PARALLELISM"))
        assertTrue(lanes.contains("NOTIFICATION_PARALLELISM"))
    }

    @Test
    fun profileMaterializationUsesABoundedGateAndBindRequestsOnlyWindowRows() {
        val presentations = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppProfilePresentations.kt")
        val ensure = presentations.functionBody("ensureProfileMaterialized")
        assertTrue(ensure.contains("profileMaterializationGate"))
        assertTrue(presentations.contains("Semaphore(PROFILE_MATERIALIZATION_FANOUT)"))
        val requests = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/ChatsControllerGroupProfileRequests.kt")
        assertTrue(requests.functionBody("requestWindowGroupProfiles").contains("chatRowsByGroup.containsKey"))
        val controller = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/ChatsController.kt")
        assertFalse("bind must not fan out over every group record", controller.contains("groupRecordsById.values.forEach(::requestGroupProfiles)"))
        assertTrue(controller.functionBody("requestChatRowProfiles").contains("requestGroupProfiles"))
    }
}
