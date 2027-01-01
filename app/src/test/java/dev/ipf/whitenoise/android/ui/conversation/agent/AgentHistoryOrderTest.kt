package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.ui.test.performClick
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.state.sendAgentRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Sender history can establish the order of turns that never appear together on screen. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h1200dp-mdpi")
class AgentHistoryOrderTest : AgentStopRoutesCase() {
    /** A successor first met after it expires still ends the predecessor on another page. */
    @Test
    fun anExpiredSuccessorOnAnotherPageStillRefusesStopForItsPredecessor() {
        val sessions = listOf(claude.session("old", 0), claude.session("new", 1))
        val earlier = claude.turn("n0", "new", 8)
        val replacement = claude.turn("n1", "new", 9).finished().copy(retentionExpiresAt = 10uL)
        native.records = sessions + earlier
        native.failingSenders += claude.sender
        open(loaded = native.records)
        await { working.map { it.rowId } == listOf(earlier.messageIdHex) }

        composeRule.runOnIdle {
            pushOffPage(earlier)
            putOnPage(replacement)
            activity.show(claude.sender)
        }
        await { pagesOpened == 1 }
        settle()
        val earlierItem = checkNotNull(controller.agentTimeline.itemFor(earlier))
        val over = controller.agentTimeline.sessionReads.over
        assertTrue("An expired successor still ends the predecessor", earlierItem in over)
        assertEquals(emptyList<String>(), working.map { it.rowId })
        assertEquals(0, stops(claude))

        composeRule.runOnIdle { takeFromChat(replacement) }
        settle()
        recoverReads(claude)
        assertTrue(earlierItem in over)
        assertEquals(emptyList<String>(), working.map { it.rowId })
        val sent =
            CoroutineScope(Dispatchers.Main).async {
                controller.sendAgentRequest(earlierItem, AgentRequest.Interrupt(words = "Stop"), "token")
            }
        await { sent.isCompleted }
        assertNull(runBlocking { sent.await() })
        assertStopped()
    }

    /** A shared history read beats the earlier turn's newer timestamp, even while later reads fail. */
    @Test
    fun aSenderHistoryReadKeepsTheNewTurnWorkingWhenActivityMeetsTheOlderOne() {
        val sessions = listOf(claude.session("old", 0), claude.session("new", 1))
        val earlier = claude.turn("n9", "new", 20).finished().copy(sourceEpoch = 5uL, retentionExpiresAt = 21uL)
        val running = claude.turn("n1", "new", 8).copy(sourceEpoch = 5uL)
        native.records = sessions + earlier + running
        open(loaded = sessions)
        await { activity.sessions?.read(claude.sender) != null }
        settle()
        assertEquals(listOf(running.messageIdHex), working.map { it.rowId })

        native.failingSenders += claude.sender
        val oldItem = checkNotNull(controller.agentTimeline.itemFor(earlier))
        val runningItem = checkNotNull(controller.agentTimeline.itemFor(running))
        val reads = controller.agentTimeline.sessionReads
        repeat(2) {
            composeRule.runOnIdle { reads.learn(listOf(oldItem), orderedTurns = listOf(oldItem)) }
            settle()
            assertEquals(
                "Activity must keep the turn found by the sender-history read",
                listOf(runningItem.rowId),
                working.map { it.rowId },
            )
            assertTrue(runningItem !in reads.over)
        }
        composeRule.runOnIdle { activity.show(claude.sender, runningItem) }
        settle()
        assertEquals(1, stops(claude))

        composeRule.runOnIdle { takeFromChat(earlier) }
        settle()
        recoverReads(claude)
        assertEquals(listOf(runningItem.rowId), working.map { it.rowId })
        assertEquals(1, stops(claude))
        detailsStop(claude).performClick()
        assertStopped(running)
    }
}
