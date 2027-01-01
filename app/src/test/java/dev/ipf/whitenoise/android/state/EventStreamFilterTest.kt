package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.GroupEventKindFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.whitenoise.android.ui.devices.DeviceManagement
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.Executors

/** Events a collector does not want are discarded on the reader's thread and never resume the caller. */
class EventStreamFilterTest {
    private fun event(account: String) = MarmotEventFfi.ChatHistoryImportsChanged("id", account)

    /** The thread's own name, without the coroutine suffix that debug mode appends. */
    private fun threadName() = Thread.currentThread().name.substringBefore(" @")

    /** Reads and predicate calls run on the reader thread; only the matching event reaches the caller. */
    @Test
    fun nonMatchingEventsAreDiscardedOffTheCallerThread() {
        val executor = Executors.newSingleThreadExecutor { Thread(it, "reader") }
        try {
            val dispatcher = executor.asCoroutineDispatcher()
            val queue = ArrayDeque(listOf(event("other"), event("other"), event("mine"), event("later")))
            val threads = mutableListOf<String>()
            val result =
                runBlocking {
                    val caller = threadName()
                    val found =
                        nextMatchingEvent(
                            dispatcher,
                            matches = {
                                threads += threadName()
                                (it as MarmotEventFfi.ChatHistoryImportsChanged).accountLabel == "mine"
                            },
                        ) { queue.removeFirstOrNull() }
                    assertNotEquals("reader", caller)
                    found
                }
            assertEquals("mine", (result as MarmotEventFfi.ChatHistoryImportsChanged).accountLabel)
            assertEquals(listOf("reader", "reader", "reader"), threads)
            assertEquals(1, queue.size)
        } finally {
            executor.shutdownNow()
        }
    }

    /** A stream that ends while only unwanted events arrive returns null. */
    @Test
    fun endedStreamReturnsNull() {
        val queue = ArrayDeque(listOf(event("other")))
        val result = runBlocking { nextMatchingEvent(matches = { false }) { queue.removeFirstOrNull() } }
        assertNull(result)
    }

    /** Device-link request host matches only DeviceLinkChanged for watched accounts. */
    @Test
    fun deviceLinkRequestFilterRejectsUnrelatedEventsAndAccounts() {
        val watched = setOf("alice", "bob")
        assertEquals("alice", deviceLinkRequestEventAccount(MarmotEventFfi.DeviceLinkChanged("id", "alice"), watched))
        assertEquals("bob", deviceLinkRequestEventAccount(MarmotEventFfi.DeviceLinkChanged("id", "bob"), watched))
        assertNull(deviceLinkRequestEventAccount(MarmotEventFfi.DeviceLinkChanged("id", "charlie"), watched))
        assertNull(deviceLinkRequestEventAccount(MarmotEventFfi.LinkedDevicesChanged("id", "alice"), watched))
        assertNull(deviceLinkRequestEventAccount(MarmotEventFfi.ChatHistoryImportsChanged("id", "alice"), watched))
        assertNull(
            deviceLinkRequestEventAccount(
                MarmotEventFfi.GroupEvent("id", "alice", "group", GroupEventKindFfi.EpochChanged(1uL, 2uL)),
                watched,
            ),
        )
    }

    /** Device management filters match exactly the variants handled by LinkedDeviceManagement and SignInReview. */
    @Test
    fun deviceManagementFilterMatchesHandledVariantsAndRejectsNoise() {
        val devices = LinkedDeviceManagementController("alice", unusedProxy(LinkedDeviceManagementNative::class.java))
        val signIns = SignInReviewController("alice", unusedProxy(SignInReviewNative::class.java))
        val management = DeviceManagement(devices, signIns)
        val epochChange = GroupEventKindFfi.EpochChanged(1uL, 2uL)

        assertTrue(management.matchesEvent(MarmotEventFfi.LinkedDevicesChanged("id", "alice")))
        assertTrue(management.matchesEvent(MarmotEventFfi.KeyPackageRefreshOverdueChanged("id", "alice")))
        assertTrue(management.matchesEvent(MarmotEventFfi.GroupEvent("id", "alice", "group", epochChange)))
        assertTrue(management.matchesEvent(MarmotEventFfi.UnrecognizedSignInsChanged("id", "alice")))
        assertTrue(management.matchesEvent(MarmotEventFfi.CompromiseWarningChanged("id", "alice")))

        assertFalse(management.matchesEvent(MarmotEventFfi.LinkedDevicesChanged("id", "bob")))
        assertFalse(management.matchesEvent(MarmotEventFfi.KeyPackageRefreshOverdueChanged("id", "bob")))
        assertFalse(management.matchesEvent(MarmotEventFfi.GroupEvent("id", "bob", "group", epochChange)))
        assertFalse(management.matchesEvent(MarmotEventFfi.UnrecognizedSignInsChanged("id", "bob")))
        assertFalse(management.matchesEvent(MarmotEventFfi.CompromiseWarningChanged("id", "bob")))
        assertFalse(management.matchesEvent(MarmotEventFfi.DeviceLinkChanged("id", "alice")))
        assertFalse(management.matchesEvent(MarmotEventFfi.ChatHistoryImportsChanged("id", "alice")))
        assertFalse(management.matchesEvent(MarmotEventFfi.RelayHealthChanged("id", "alice")))
        assertFalse(
            management.matchesEvent(
                MarmotEventFfi.GroupEvent("id", "alice", "group", GroupEventKindFfi.GroupCreated),
            ),
        )
    }

    /** Creates an unused interface double for pure predicate tests that never invoke native methods. */
    @Suppress("UNCHECKED_CAST")
    private fun <T> unusedProxy(type: Class<T>): T =
        Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
            error("unexpected native call: ${method.name}")
        } as T
}
