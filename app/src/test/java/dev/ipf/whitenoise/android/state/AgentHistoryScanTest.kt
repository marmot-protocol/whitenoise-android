package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentHistoryRows
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRecordingFixtures
import dev.ipf.whitenoise.android.ui.conversation.agent.FakeAgentTimeline
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** How far an open screen looks back for agents, what it remembers, and what it costs. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentHistoryScanTest {
    private val timeline = FakeAgentTimeline()
    private val found = mutableListOf<AgentCandidate>()

    /** Reads after this many wait forever, as when the screen closes during one. */
    private var answered = Int.MAX_VALUE
    private val scan =
        AgentHistoryScan(
            read = { query -> if (timeline.queries.size < answered) timeline.read(query) else awaitCancellation() },
            onAgent = { found += it },
        )

    /** An agent that wrote a lot since its only item is found, one page after the other. */
    @Test
    fun anItemBehindManyMessagesIsFound() =
        runTest {
            timeline.records = listOf(ITEM) + AgentHistoryRows().messages(count = 300, from = 200)
            look()
            assertEquals(listOf(AGENT), found)
            assertEquals(3, timeline.queries.size)
        }

    /** A long history does not hold up the people after it. */
    @Test
    fun everyonesNewestMessagesComeBeforeOlderPages() =
        runTest {
            timeline.records = listOf(ITEM) + AgentHistoryRows(PERSON).messages(count = 1_000, from = 200)
            look(people = listOf(AgentCandidate(PERSON, CHAT), AGENT))
            assertEquals(AGENT.accountIdHex, timeline.queries[1].sender)
            assertEquals(1, found.size)
        }

    /** A new message starts the look again with a new list. It goes on where it was, however many people there are. */
    @Test
    fun aRestartedLookDoesNotBeginAgain() =
        runTest {
            val people = List(3_000) { AgentCandidate("%064x".format(it + 1), CHAT) }
            answered = 2_500
            val first = launch { look(people = people) }
            runCurrent()
            assertEquals(2_500, timeline.queries.size)
            first.cancel()

            answered = Int.MAX_VALUE
            look(people = people)
            look(people = people)
            assertEquals("each person is read once", people.size, timeline.queries.size)
        }

    /** An older page that was read is not read again either. */
    @Test
    fun aRestartedLookKeepsItsPlaceInALongHistory() =
        runTest {
            timeline.records = listOf(ITEM) + AgentHistoryRows().messages(count = 300, from = 200)
            answered = 2
            val first = launch { look() }
            runCurrent()
            first.cancel()
            assertTrue(found.isEmpty())

            answered = Int.MAX_VALUE
            look()
            assertEquals(listOf(AGENT), found)
            assertEquals(3, timeline.queries.size)
        }

    /** A page that cannot be read leaves the person unsettled, so the next look reads it. */
    @Test
    fun aFailedPageIsReadByTheNextLook() =
        runTest {
            timeline.records = listOf(ITEM) + AgentHistoryRows().messages(count = 100, from = 200)
            timeline.failingOlderPages = true
            look()
            assertTrue(found.isEmpty())
            assertTrue(scan.failed)
            timeline.failingOlderPages = false
            look()
            assertEquals(listOf(AGENT), found)
            assertFalse(scan.failed)
        }

    /** When the message a look had reached is deleted, the next look begins at the newest one. */
    @Test
    fun aDeletedPlaceStartsTheHistoryOver() =
        runTest {
            timeline.records = listOf(ITEM) + AgentHistoryRows().messages(count = 300, from = 200)
            answered = 2
            val first = launch { look() }
            runCurrent()
            first.cancel()
            val lastRead = timeline.queries.last()
            val before = timeline.records.indexOfFirst { it.messageIdHex == lastRead.beforeMessageId }
            val reached = before - checkNotNull(lastRead.limit).toInt()
            timeline.records = timeline.records.filterIndexed { index, _ -> index != reached }

            answered = Int.MAX_VALUE
            look()
            assertEquals(listOf(AGENT), found)
            assertFalse(scan.failed)
            assertNull("it began at the newest message", timeline.queries[3].beforeMessageId)
        }

    /** A history that goes on failing in the same way is started over once in each look. */
    @Test
    fun aHistoryStartsOverOnceInEachLook() =
        runTest {
            timeline.records = AgentHistoryRows().messages(count = 300, from = 200)
            var reads = 0
            val broken =
                AgentHistoryScan(
                    read = { query ->
                        check(++reads < 20) { "no end" }
                        if (query.beforeMessageId != null) throw MarmotKitException.Runtime("cursor not found")
                        timeline.read(query)
                    },
                    onAgent = {},
                )
            broken.look(listOf(chat(1_000uL)), listOf(AGENT))
            assertEquals(4, reads)
            assertTrue(broken.failed)
        }

    /** Someone who sends a first agent item after the look is found, at the cost of one page for the whole chat. */
    @Test
    fun aFirstItemAfterTheLookIsFound() =
        runTest {
            timeline.records = AgentHistoryRows().messages(count = 60, from = 200)
            val people = listOf(AGENT) + List(50) { AgentCandidate("%064x".format(it + 1), CHAT) }
            look(at = 259uL, people = people)
            assertTrue(found.isEmpty())
            val before = timeline.queries.size

            look(at = 259uL, people = people)
            assertEquals("an unchanged chat is not read again", before, timeline.queries.size)

            timeline.put(AgentHistoryRows().session("later", at = 300))
            look(at = 300uL, people = people)
            assertEquals(listOf(AGENT), found)
            assertEquals(before + 1, timeline.queries.size)
        }

    /** An item that came in behind read messages while events were missed is found, though the chat looks the same. */
    @Test
    fun anItemMissedDuringAGapIsFoundInAnUnchangedChat() =
        runTest {
            timeline.records = AgentHistoryRows().messages(count = 1, from = 200)
            look()
            timeline.put(ITEM, index = 0)
            look()
            assertTrue("nothing says that the chat has to be read again", found.isEmpty())

            scan.missedEvents()
            look()
            assertEquals(listOf(AGENT), found)
            val reads = timeline.queries.size
            look()
            assertEquals("one gap is made up for once", reads, timeline.queries.size)
        }

    /** Everything new in a busy chat is looked at, back to what the last look knew and no further. */
    @Test
    fun aFirstItemUnderManyNewerMessagesIsFound() =
        runTest {
            val writer = AgentHistoryRows(PERSON)
            timeline.records = writer.messages(count = 2_000, from = 1_000)
            look(at = 2_999uL)
            val before = timeline.queries.size

            timeline.put(AgentHistoryRows().session("later", at = 3_000))
            writer.messages(count = 150, from = 3_001).forEach { timeline.records += it }
            look(at = 3_150uL)
            assertEquals(listOf(AGENT), found)
            assertEquals(before + 2, timeline.queries.size)
        }

    /** A failed read of the new messages is made up for by the next look. */
    @Test
    fun aFailedReadOfNewMessagesIsRepeated() =
        runTest {
            look(at = 100uL)
            timeline.put(AgentHistoryRows().session("later", at = 300))
            timeline.failing = true
            look(at = 300uL)
            assertTrue(found.isEmpty())
            assertTrue(scan.failed)
            timeline.failing = false
            look(at = 300uL)
            assertEquals(listOf(AGENT), found)
            assertFalse(scan.failed)
        }

    /** An item sent before its author left the chat counts once the author is back. */
    @Test
    fun anAgentThatLeftIsFoundWhenItReturns() =
        runTest {
            val other = AgentCandidate(PERSON, CHAT)
            look(at = 100uL, people = listOf(AGENT, other))
            timeline.put(AgentHistoryRows().session("later", at = 300))
            look(at = 300uL, people = listOf(other))
            assertTrue(found.isEmpty())

            look(at = 300uL, people = listOf(AGENT, other))
            assertEquals(listOf(AGENT), found)
        }

    /** The look is kept for one account and runtime, and goes with the account. */
    @Test
    fun theLookBelongsToOneAccountAndRuntime() {
        val scans = AgentHistoryScans()
        val create = { AgentHistoryScan(read = timeline::read, onAgent = {}) }
        val first = scans.of("alice", 1, create)
        assertSame(first, scans.of("alice", 1, create))
        scans.removeAccounts { it == "bob" }
        assertSame(first, scans.of("alice", 1, create))

        scans.removeAccounts { it == "alice" }
        val second = scans.of("alice", 1, create)
        assertNotSame(first, second)
        val third = scans.of("alice", 2, create)
        assertNotSame(second, third)
        assertNotSame(third, scans.of("bob", 2, create))
    }

    /** One look at [people] in the chat, whose newest message is at [at]. */
    private suspend fun look(
        at: ULong = 1_000uL,
        people: List<AgentCandidate> = listOf(AGENT),
    ) = scan.look(listOf(chat(at)), people)

    /** The chat with its newest message at [at]. */
    private fun chat(at: ULong) =
        ChatListItem(
            group = UiOtherFixtures.groupRecord(CHAT, "nostr"),
            latest = null,
            otherMemberAccount = null,
            memberCount = 2,
            memberSnapshot = null,
            projection = UiOtherFixtures.chatListRow(CHAT, "Chat").copy(activitySortAt = at),
        )

    private companion object {
        val CHAT = "c1".repeat(32)
        val PERSON = "55".repeat(32)
        val AGENT = AgentCandidate(AgentRecordingFixtures.AGENT_ID, CHAT)
        val ITEM: TimelineMessageRecordFfi = AgentHistoryRows().session("first", at = 100)
    }
}
