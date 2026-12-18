package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotEventFfi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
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
}
