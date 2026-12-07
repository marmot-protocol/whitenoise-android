package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.random.Random

/**
 * A link request reaches the screen only because the user tapped its chat-list notice, and never while the shell is
 * blocked. Someone holding the key decides when requests arrive, so nothing they send may open a dialog by itself.
 */
class DeviceLinkRequestPresentationCoverageTest {
    /**
     * Whatever MDK lists, and whatever the user puts off or closes, nothing is presented until an unblocked open; and
     * an open while blocked presents nothing either.
     */
    @Test
    fun onlyAnUnblockedOpenPresentsARequest() {
        val random = Random(4111)
        repeat(RUNS) {
            var queue = DeviceLinkRequestQueue()
            repeat(STEPS) {
                val requests = randomRequests(random)
                queue =
                    when (random.nextInt(4)) {
                        0 -> queue.offer(requests)
                        1 -> requests.randomOrNull(random)?.let(queue::dismiss) ?: queue
                        2 -> queue.close()
                        else -> requests.randomOrNull(random)?.let { queue.open(it, blocked = true) } ?: queue
                    }
                assertNull(queue.presented)
            }
            val notice = queue.offer(listOf(DeviceLinkRequest("a", "open", 1))).notice!!
            assertEquals(notice, queue.offer(listOf(notice)).open(notice, blocked = false).presented)
        }
    }

    /** Up to three requests on two profiles, open or settled, some repeated. */
    private fun randomRequests(random: Random): List<DeviceLinkRequest> =
        List(random.nextInt(4)) { index ->
            DeviceLinkRequest(
                accountRef = if (random.nextBoolean()) "a" else "b",
                promptId = "p$index",
                requestedAtSeconds = index.toLong(),
                open = random.nextInt(4) != 0,
                comparing = random.nextBoolean(),
                repeated = random.nextBoolean(),
            )
        }

    private companion object {
        const val RUNS = 200
        const val STEPS = 20
    }
}
