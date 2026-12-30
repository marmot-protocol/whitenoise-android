package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentSenderNotificationClassTest {
    private var now = 0L
    private val classifier = AgentSenderClassifier(nowMillis = { now })

    private var reads = 0

    private fun check(
        result: Boolean?,
        sender: String = "agent",
    ) = runBlocking {
        classifier.isAgent("account", "group", sender) {
            reads++
            result
        }
    }

    @Test
    fun anAgentIsRememberedWithoutReadingAgain() {
        assertTrue(check(true))
        now += 24 * 60 * 60 * 1000L
        assertTrue(check(true))
        assertEquals(1, reads)
    }

    @Test
    fun aMemberWhoIsNotAnAgentIsRecheckedAfterTheWindowSoANewAgentIsNoticed() {
        assertFalse(check(false))
        assertFalse(check(true))
        assertEquals(1, reads)
        now += 3 * 60 * 1000L
        assertTrue(check(true))
        assertEquals(2, reads)
    }

    @Test
    fun aFailedReadIsNotRememberedAndNeverMarksAnAgent() {
        assertFalse(check(null))
        assertTrue(check(true))
        assertEquals(2, reads)
    }

    @Test
    fun senderCaseDoesNotSplitTheAnswer() {
        assertTrue(check(true, sender = "ABCDEF"))
        assertTrue(check(true, sender = "abcdef"))
        assertEquals(1, reads)
    }

    /** A look at many people that starts over must get past those it already read. */
    @Test
    fun manyPeopleAreNotReadAgainWithinTheWindow() {
        repeat(2) { repeat(1_000) { person -> check(false, sender = "person-$person") } }
        assertEquals(1_000, reads)
    }
}
