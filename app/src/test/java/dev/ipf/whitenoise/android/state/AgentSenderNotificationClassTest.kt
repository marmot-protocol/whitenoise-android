package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentSenderNotificationClassTest {
    private var now = 0L
    private val classifier = AgentSenderClassifier(nowMillis = { now })

    private fun check(
        sender: String = "agent",
        probe: () -> Boolean?,
    ) = runBlocking { classifier.isAgent("account", "group", sender) { probe() } }

    @Test
    fun anAgentIsRememberedWithoutReadingAgain() {
        var reads = 0
        assertTrue(check { reads++; true })
        now += 24 * 60 * 60 * 1000L
        assertTrue(check { reads++; true })
        assertEquals(1, reads)
    }

    @Test
    fun aMemberWhoIsNotAnAgentIsRecheckedAfterTheWindowSoANewAgentIsNoticed() {
        var reads = 0
        assertFalse(check { reads++; false })
        assertFalse(check { reads++; true })
        assertEquals(1, reads)
        now += 3 * 60 * 1000L
        assertTrue(check { reads++; true })
        assertEquals(2, reads)
    }

    @Test
    fun aFailedReadIsNotRememberedAndNeverMarksAnAgent() {
        var reads = 0
        assertFalse(check { reads++; null })
        assertTrue(check { reads++; true })
        assertEquals(2, reads)
    }

    @Test
    fun senderCaseDoesNotSplitTheAnswer() {
        var reads = 0
        assertTrue(check(sender = "ABCDEF") { reads++; true })
        assertTrue(check(sender = "abcdef") { reads++; true })
        assertEquals(1, reads)
    }
}
