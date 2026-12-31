package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentHistoryRows
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRecordingFixtures
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentTranscriptHarness
import dev.ipf.whitenoise.android.ui.conversation.agent.FakeAgentTimeline
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Which stored session row tells the agents screens what the user may do in one chat. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TimelineAgentReadSourceTest {
    private val rows = AgentHistoryRows()
    private val timeline = FakeAgentTimeline()

    /** An agent that just joined states its rights in a finished row without a session id, and they already hold. */
    @Test
    fun aJoinedAgentsRightsAreReadBeforeItsFirstSession() {
        timeline.put(rows.placeholder(at = 100).mayPrompt(AgentRecordingFixtures.VIEWER_ID))
        assertEquals(AgentStanding.Ask, standing())
    }

    /** Once a session is open, its rights count and the row from joining does not. */
    @Test
    fun anOpenSessionReplacesTheRightsFromJoining() {
        timeline.put(rows.session("open", at = 100).mayPrompt(AgentRecordingFixtures.VIEWER_ID))
        timeline.put(rows.placeholder(at = 200).mayPrompt("33".repeat(32)))
        assertEquals(AgentStanding.Ask, standing())
    }

    /** An open session may be further back than this reads, so the finished row after it settles nothing. */
    @Test
    fun aFinishedRowDoesNotSpeakForAnOpenSessionFarBehindIt() {
        timeline.put(rows.session("open", at = 100).mayPrompt("33".repeat(32)))
        rows.messages(count = 5_000, from = 1_000).forEach { timeline.records += it }
        timeline.put(rows.placeholder(at = 10_000).mayPrompt(AgentRecordingFixtures.VIEWER_ID))
        assertEquals(AgentStanding.Unsettled, standing())
        assertTrue("${timeline.olderPages()}", timeline.olderPages() <= AGENT_CHECK_PAGES)
    }

    /** A chat with only a few messages is known to its start, so the agent really stated nothing. */
    @Test
    fun aShortHistoryWithoutASessionIsNotReported() {
        rows.messages(count = 3, from = 1_000).forEach { timeline.records += it }
        assertEquals(AgentStanding.NotReported, standing())
    }

    /** A chat without any session row is not read to its start, because the list asks for many chats at once. */
    @Test
    fun aLongHistoryWithoutASessionIsNotReadToItsStart() {
        rows.messages(count = 5_000, from = 1_000).forEach { timeline.records += it }
        assertEquals(AgentStanding.Unsettled, standing())
        assertTrue("${timeline.olderPages()}", timeline.olderPages() <= AGENT_CHECK_PAGES)
    }

    /** The search also finds longer messages with the word, and enough of those push the notice off its first page. */
    @Test
    fun aNoticeBehindAFullPageOfNewerMatchesIsFound() {
        timeline.records = listOf(rows.notice("stopped", at = 100)) + saying("The server stopped again", count = 250)
        assertEquals(AgentLiveness(stopped = true, updatedAt = 100, heartbeatSecs = 900), liveness())
        assertEquals(2, timeline.olderPages())
    }

    /** The newest notice counts, also when an older one with the other word is found many messages earlier. */
    @Test
    fun aNewerNoticeBehindMoreMatchesReplacesAnOlderOne() {
        val notices = listOf(rows.notice("stopped", at = 100), rows.notice("running", at = 200))
        timeline.records = notices + saying("Still running", count = 250)
        assertEquals(AgentLiveness(stopped = false, updatedAt = 200, heartbeatSecs = 900), liveness())
    }

    /** The last report counts wherever its notice stands, also behind another one with the same word. */
    @Test
    fun aNoticeEditedLaterCountsBehindOneWithTheSameWord() {
        val edited = rows.notice("running", at = 300).copy(timelineAt = 50uL)
        val others =
            listOf(rows.notice("running", at = 100), rows.notice("stopped", at = 200))
                .map { it.copy(timelineAt = 5_000uL) }
        timeline.records = listOf(edited) + saying("Still running", count = 250) + others
        assertEquals(AgentLiveness(stopped = false, updatedAt = 300, heartbeatSecs = 900), liveness())
    }

    /** While a newer notice may still be further back, the older one is not taken for the current state. */
    @Test
    fun anUnfinishedSearchLeavesTheStateUnknown() {
        timeline.records = listOf(rows.notice("stopped", at = 100)) + saying("Still running", count = 5_000)
        assertThrows(IllegalStateException::class.java) { liveness() }
    }

    /** What another direct chat said counts for nothing while the search in this one is unfinished. */
    @Test
    fun anUnfinishedSearchInOneDirectChatWithholdsOffline() {
        val searched = source()
        val source =
            object : AgentReadSource by searched {
                override suspend fun liveness(
                    agentIdHex: String,
                    groupIdHex: String,
                ): AgentLiveness? =
                    if (groupIdHex == "other") {
                        AgentLiveness(stopped = true, updatedAt = 100, heartbeatSecs = 900)
                    } else {
                        searched.liveness(agentIdHex, groupIdHex)
                    }
            }
        val chats = listOf("other", AgentRecordingFixtures.GROUP_ID).map(::directChat)
        val agent = AgentDirectoryEntry(AgentRecordingFixtures.AGENT_ID, mine = false, chats)
        assertTrue("no notice in this chat", runBlocking { AgentReads(source, nowSecs = { 200 }).readOffline(agent) })

        timeline.records = listOf(rows.notice("running", at = 150)) + saying("Still running", count = 5_000)
        assertFalse("a newer notice", runBlocking { AgentReads(source, nowSecs = { 200 }).readOffline(agent) })
    }

    /** An agent that never reported its state does not cost a read of everything it wrote. */
    @Test
    fun theSearchForANoticeIsBounded() {
        timeline.records = saying("Still running", count = 5_000)
        assertThrows(IllegalStateException::class.java) { liveness() }
        assertTrue("${timeline.olderPages()}", timeline.olderPages() < AGENT_CHECK_PAGES)
    }

    /** An open screen asks again every minute, and a search with too many matches would only read the same pages. */
    @Test
    fun aSearchWithTooManyMatchesIsNotRepeated() {
        timeline.records = saying("Still running", count = 5_000)
        val source = source()
        repeat(2) {
            assertThrows(IllegalStateException::class.java) { liveness(source) }
            assertEquals("words and pages", 11, timeline.queries.size)
        }
    }

    private fun directChat(id: String): ChatListItem {
        val members = List(2) { AppGroupMemberRecordFfi("$it".repeat(64), null, it == 0) }
        return ChatListItem(
            group = UiOtherFixtures.groupRecord(id, "nostr-$id"),
            latest = null,
            otherMemberAccount = null,
            memberCount = members.size,
            memberSnapshot = GroupMemberSnapshot(members),
            projection = UiOtherFixtures.chatListRow(id, "Chat $id"),
        )
    }

    /** What the source reports for the viewer in the agent's chat. */
    private fun standing(): AgentStanding {
        val source = source()
        return runBlocking { source.standing(AgentRecordingFixtures.AGENT_ID, AgentRecordingFixtures.GROUP_ID) }
    }

    /** The agent's own report that the source finds in the chat. */
    private fun liveness(source: AgentReadSource = source()): AgentLiveness? =
        runBlocking { source.liveness(AgentRecordingFixtures.AGENT_ID, AgentRecordingFixtures.GROUP_ID) }

    /** The source under test over [timeline]. */
    private fun source(): TimelineAgentReadSource {
        val state = AgentTranscriptHarness().appState("Claude", timeline.marmot())
        return TimelineAgentReadSource(state, "alice", AgentRecordingFixtures.VIEWER_ID)
    }

    /** [count] messages of the agent with [text], newer than any notice here. */
    private fun saying(
        text: String,
        count: Int,
    ): List<TimelineMessageRecordFfi> = rows.messages(count, from = 1_000).map { it.copy(plaintext = text) }

    /** This session row, stating that only [person] may ask and nobody may approve. */
    private fun TimelineMessageRecordFfi.mayPrompt(person: String): TimelineMessageRecordFfi {
        val item = checkNotNull(agentItem)
        val fields = JSONObject(item.fieldsJson)
        val rights = JSONObject().put("prompt", JSONArray().put(person)).put("approve", JSONArray())
        fields.getJSONObject("body").put("rights", rights)
        return copy(agentItem = item.copy(fieldsJson = fields.toString()))
    }
}
