package dev.ipf.whitenoise.android.ui.conversation.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** When a chat reads its agents again after a read could not look at everything. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h1200dp-mdpi")
class AgentReadRetryTest : AgentStopRoutesCase() {
    /**
     * A read finds a running turn, but never the row of its session further back. A turn of that session that loads
     * later ended in the same moment and is taken for the later one, so it replaces the running one after each read.
     * The retries still wait longer each time, and the replaced turn is kept once.
     */
    @Test
    fun aTurnReplacedAfterEveryFailedReadDoesNotSpeedUpTheRetries() {
        val ended = claude.turn("z1", "far", 1_001).finished()
        val running = claude.turn("a1", "far", 1_001)
        val near = claude.session("near", 1_000)
        native.failingOlderPages = true
        native.records = listOf(claude.session("far", 0)) + claude.messages(300, from = 10) + near + ended + running
        open(loaded = listOf(near))
        val reads = controller.agentTimeline.sessionReads
        await { native.failures > 0 && working.any { it.rowId == running.messageIdHex } }
        composeRule.runOnIdle { load(listOf(near, ended)) }
        await { replaced() == listOf(running.messageIdHex) }
        settle()

        val before = reads.nextSerial
        val failures = native.failures
        repeat(IDLE_SETTLES) { settle() }
        val retries = reads.nextSerial - before
        assertTrue("the look must go on failing", native.failures > failures)
        assertTrue("$retries reads in about ten seconds", retries <= MOST_RETRIES)
        assertEquals(listOf(running.messageIdHex), replaced())
    }

    /**
     * The shown turn has ended, and the search for a running one behind it fails. The chat repeats it on its own, and
     * the running turn has its Stop once it succeeds.
     */
    @Test
    fun aFailedSearchBehindAnEndedTurnIsRepeated() {
        val running = claude.turn("o1", "old", 3)
        val recent = listOf(claude.session("new", 999), claude.turn("n1", "new", 1_000).finished())
        native.failingOlderPages = true
        native.records = listOf(claude.session("old", 0), running) + claude.messages(300, from = 10) + recent
        open(loaded = recent)
        await { native.failures > 0 }
        settle()
        assertEquals(emptyList<String>(), working.map { it.rowId })
        native.failingOlderPages = false
        await { working.any { it.rowId == running.messageIdHex } }
    }

    /** The rows of Claude's turns that the next read looks for again. */
    private fun replaced(): List<String> {
        val lost = controller.agentTimeline.sessionReads.lost
        return lost[claude.sender.lowercase()].orEmpty().map { it.rowId }
    }

    private companion object {
        /** Each lasts about two seconds. */
        const val IDLE_SETTLES = 5

        /** The first retries wait 2, 4 and 8 seconds. Without the delay there would be one every 300 ms. */
        const val MOST_RETRIES = 4L
    }
}
