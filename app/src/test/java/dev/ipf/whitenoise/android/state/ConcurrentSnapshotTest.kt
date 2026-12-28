package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/** A test relay copies its clients while they disconnect, so the copy must survive a client that just left. */
class ConcurrentSnapshotTest {
    /** The only client leaves right after the copy has read the size. */
    @Test
    fun theLastElementMayLeaveDuringTheCopy() {
        assertEquals(emptyList<String>(), snapshotOf(LeavesOnceCounted("client")))
    }

    /** Elements that stay are all copied, and later removals do not reach the copy. */
    @Test
    fun theCopyKeepsWhatWasThere() {
        val clients = ConcurrentHashMap.newKeySet<String>().apply { addAll(listOf("one", "two")) }

        val copy = snapshotOf(clients)
        clients.clear()

        assertEquals(setOf("one", "two"), copy.toSet())
    }

    /** Holds one element that another thread removes as soon as the size has been read. */
    private class LeavesOnceCounted(
        element: String,
    ) : AbstractSet<String>() {
        private val elements = mutableListOf(element)

        /** Reports the element, then drops it. */
        override val size: Int
            get() = elements.size.also { elements.clear() }

        override fun iterator(): Iterator<String> = elements.iterator()
    }
}
