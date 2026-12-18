package dev.ipf.whitenoise.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MDK/FFI dispatch stays on bounded lanes and profile hydration stays gated, so stalls cannot exhaust
 * `Dispatchers.IO`.
 */
class MarmotIoDispatcherLaneCoverageTest {
    private val appState = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppState.kt")
    private val lanes = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/MarmotDispatchers.kt")

    /** Verifies `WhiteNoiseAppState` binds all three MDK/notification dispatchers to bounded lanes. */
    @Test
    fun appStateWiresMarmotAndNotificationDispatchersToBoundedLanes() {
        val wiring =
            Regex(
                """\b(marmotIoDispatcher|marmotTransferDispatcher|notificationDispatcher)\s*""" +
                    """(?::\s*CoroutineDispatcher)?\s*=\s*([\w.]+)""",
            )
        val bound = wiring.findAll(appState).map { it.groupValues[1] to it.groupValues[2] }.toList()
        // The production constructor and the test-seam constructor default each declare all three parameters.
        assertTrue("expected AppState to bind all three dispatchers, found $bound", bound.size >= 6)
        bound
            .filter { (name, value) -> value != name }
            .forEach { (name, value) ->
                val lane =
                    when (name) {
                        "marmotIoDispatcher" -> "MarmotDispatchers.marmotIo"
                        "marmotTransferDispatcher" -> "MarmotDispatchers.marmotTransfer"
                        else -> "MarmotDispatchers.notification"
                    }
                assertEquals("$name must use its bounded lane, not raw Dispatchers.IO", lane, value)
            }
    }

    /** Verifies every `MarmotDispatchers` lane is a bounded `limitedParallelism` view of `Dispatchers.IO`. */
    @Test
    fun lanesAreLimitedParallelismViewsOfTheSharedIoPool() {
        // Only the lane declarations count; the KDoc also names the call.
        val lane = Regex("""by lazy \{ Dispatchers\.IO\.limitedParallelism\((\w+)\) }""")
        val limits = lane.findAll(lanes).map { it.groupValues[1] }.toList()
        assertEquals(
            listOf("MARMOT_IO_PARALLELISM", "MARMOT_TRANSFER_PARALLELISM", "NOTIFICATION_PARALLELISM"),
            limits,
        )
    }

    @Test
    fun profileMaterializationUsesABoundedGateAndBindRequestsOnlyWindowRows() {
        val presentations = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppProfilePresentations.kt")
        val ensure = presentations.functionBody("ensureProfileMaterialized")
        assertTrue(ensure.contains("profileMaterializationGate"))
        assertTrue(presentations.contains("Semaphore(PROFILE_MATERIALIZATION_FANOUT)"))
        val requests =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/ChatsControllerGroupProfileRequests.kt")
        assertTrue(requests.functionBody("requestWindowGroupProfiles").contains("chatRowsByGroup.containsKey"))
        val controller = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/ChatsController.kt")
        assertFalse(
            "bind must not fan out over every group record",
            controller.contains("groupRecordsById.values.forEach(::requestGroupProfiles)"),
        )
        assertTrue(controller.functionBody("requestChatRowProfiles").contains("requestGroupProfiles"))
    }
}
