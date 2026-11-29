package dev.ipf.whitenoise.android.media

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessagePublicationFenceTest {
    /** A fence rejects earlier permits of the fenced messages and no others. */
    @Test
    fun aFenceRejectsOnlyEarlierPermitsOfItsMessages() {
        val fence = MessagePublicationFence()
        val earlier = fence.capture()

        fence.fence(listOf("ABC"))

        assertFalse(fence.isCurrent("abc", earlier))
        assertTrue("another message keeps its permit", fence.isCurrent("abcd", earlier))
        assertTrue("a permit captured after the purge is current", fence.isCurrent("abc", fence.capture()))
    }

    /** Past its tracking limit the fence rejects every earlier permit. */
    @Test
    fun pastItsLimitTheFenceCollapsesToRejectingEveryEarlierPermit() {
        val fence = MessagePublicationFence(maxTrackedMessages = 2)
        val earlier = fence.capture()
        fence.fence(listOf("a", "b"))

        fence.fence(listOf("c"))

        assertFalse("a collapsed fence still rejects earlier permits", fence.isCurrent("a", earlier))
        assertFalse(fence.isCurrent("other", earlier))
        assertTrue(fence.isCurrent("a", fence.capture()))
    }
}
