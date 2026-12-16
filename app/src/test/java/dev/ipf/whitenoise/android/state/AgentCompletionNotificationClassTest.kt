package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AgentItemFfi
import dev.ipf.marmotkit.AgentItemStateFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.NotificationTrafficClassFfi
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.NotificationUserFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.notifications.AgentSenderRegistry
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which agent messages in a direct chat count as the final answer to the receiving account's own request, read
 * through a fake of MarmotKit's sender-filtered timeline pages.
 */
class AgentCompletionNotificationClassTest {
    private val me = "aa".repeat(32)
    private val other = "bb".repeat(32)
    private val agent = "cc".repeat(32)
    private val rows = mutableListOf<TimelineMessageRecordFfi>()
    private val queries = mutableListOf<TimelineMessageQueryFfi>()
    private val reads get() = queries.size

    /** Forgets the agents a test registered, so each test starts with no known agent. */
    @After
    fun forgetAgents() = AgentSenderRegistry.clearForTest()

    /** Stores a row from [sender], after every row stored so far. */
    private fun add(
        id: String,
        sender: String,
        tags: List<List<String>> = emptyList(),
        item: AgentItemFfi? = null,
        deleted: Boolean = false,
    ) {
        rows +=
            GlobalSearchTestFixtures
                .record(GROUP, id, at = rows.size.toULong() + 1u, sender = sender, deleted = deleted)
                .copy(tags = tags.map(::MessageTagFfi), agentItem = item)
    }

    /** Stores a request [sender] sends to the agent. */
    private fun prompt(
        id: String = "prompt",
        sender: String = me,
    ) = add(id, sender)

    /** Stores the agent's turn row for [turn], started by the message [startedBy]. */
    private fun turn(
        turn: String = "t1",
        startedBy: String? = "prompt",
    ) = add("turn-row-$turn", agent, item = item("turn", turn, startedBy))

    /** Stores one of the agent's tool rows in turn `t1`. */
    private fun tool(index: Int) = add("tool-$index", agent, item = item("tool", "t1", null))

    /** Stores an agent chat message with [tags], by default a final answer to turn `t1`. */
    private fun answer(
        id: String = "answer",
        tags: List<List<String>> = listOf(listOf("turn", "t1")),
        deleted: Boolean = false,
    ) = add(id, agent, tags, deleted = deleted)

    /** An agent item of [type] in [turn], started by [startedBy]. */
    private fun item(
        type: String,
        turn: String,
        startedBy: String?,
    ) = AgentItemFfi(
        version = 2u,
        state = AgentItemStateFfi.DONE,
        title = type,
        harness = "codex",
        itemId = "$type-$turn",
        seq = 1u,
        itemType = type,
        fieldsJson = "{}",
        session = "s1",
        turn = turn,
        startedByMessageIdHex = startedBy,
        settles = emptyList(),
        alerts = false,
    )

    /** MDK's page shape: oldest first, at most the limit, the newest rows before the cursor. */
    private fun read(query: TimelineMessageQueryFfi): TimelinePageFfi {
        queries += query
        val matching = rows.filter { it.sender == query.sender }
        val end = query.beforeMessageId?.let { id -> matching.indexOfFirst { it.messageIdHex == id } } ?: matching.size
        val start = (end - (query.limit?.toInt() ?: end)).coerceAtLeast(0)
        return TimelinePageFfi(matching.subList(start, end), hasMoreBefore = start > 0, hasMoreAfter = false)
    }

    /** Whether the agent's message [answer] completes a request of mine. */
    private fun completes(answer: String = "answer") = isCompletionFor(GROUP, agent, me, answer, ::read)

    /** A final answer to a turn my request started is a completion. */
    @Test
    fun aFinalAnswerToMyRequestIsACompletion() {
        prompt()
        turn()
        answer()
        assertTrue(completes())
    }

    /** A remark tagged as commentary ends no turn, and one short read settles it. */
    @Test
    fun aRemarkDuringTheTurnIsNot() {
        prompt()
        turn()
        answer(id = "remark", tags = listOf(listOf("turn", "t1"), listOf("phase", "commentary")))
        answer()
        assertFalse(completes("remark"))
        assertEquals("a remark is settled by the first short page", 1, reads)
        assertTrue(completes())
    }

    /** An answer to a turn another member's request started is not my completion. */
    @Test
    fun anAnswerToAnotherMembersRequestIsNot() {
        prompt(sender = other)
        turn()
        answer()
        assertFalse(completes())
    }

    /** Without the request, the turn row or its `started_by`, the answer stays on ordinary routing. */
    @Test
    fun aMissingRequestOrTurnLeavesOrdinaryRouting() {
        turn(startedBy = "absent")
        answer()
        assertFalse(completes())
        rows.clear()
        prompt()
        answer()
        assertFalse(completes())
        rows.clear()
        prompt()
        turn(startedBy = null)
        answer()
        assertFalse(completes())
    }

    /** A message with no `turn` tag, or a deleted one, ends no turn. */
    @Test
    fun anUntaggedOrDeletedAnswerIsNot() {
        prompt()
        turn()
        answer(id = "untagged", tags = emptyList())
        answer(id = "deleted", deleted = true)
        assertFalse(completes("untagged"))
        assertFalse(completes("deleted"))
    }

    /** Each answer is matched to the turn its own tag names, not to the newest turn. */
    @Test
    fun theAnswerMatchesItsOwnTurnNotTheNewest() {
        prompt(id = "mine")
        turn(turn = "t1", startedBy = "mine")
        prompt(id = "theirs", sender = other)
        turn(turn = "t2", startedBy = "theirs")
        answer(id = "first", tags = listOf(listOf("turn", "t1")))
        answer(id = "second", tags = listOf(listOf("turn", "t2")))
        assertTrue(completes("first"))
        assertFalse(completes("second"))
    }

    /**
     * A turn row behind 250 tool rows is found on the third page: one 20-row page, then 200-row pages, each read
     * before the oldest row of the page before it.
     */
    @Test
    fun aTurnRowBehindManyToolRowsIsFoundOnTheNextPage() {
        prompt()
        turn()
        repeat(250) { tool(it) }
        answer()
        assertTrue(completes())
        assertEquals("three pages of the agent's rows, one of mine", 4, reads)
        val agentPages = queries.filter { it.sender == agent }
        assertEquals(listOf(20u, 200u, 200u), agentPages.map { it.limit })
        agentPages.zipWithNext { earlier, later ->
            val oldest = read(earlier).messages.first()
            assertEquals(oldest.messageIdHex, later.beforeMessageId)
            assertEquals(oldest.timelineAt, later.before)
        }
    }

    /**
     * MarmotKit lists rows stored in the same second by sequence number, so a turn row can come out newer than its
     * answer. The answer still finds the turn row it passed on the way.
     */
    @Test
    fun aTurnRowStoredInTheSameSecondAsItsAnswerIsFound() {
        prompt()
        answer()
        turn()
        assertTrue(completes())
    }

    /** Reading stops after three pages of the agent's rows, and the answer then stays on ordinary routing. */
    @Test
    fun readingStopsAfterThreePagesOfTheAgentsRows() {
        prompt()
        turn()
        repeat(450) { tool(it) }
        answer()
        assertFalse(completes())
        assertEquals(3, reads)
    }

    /** Only a known agent's plain, non-mentioning message in a direct chat is read at all. */
    @Test
    fun onlyAKnownAgentsPlainMessageInADirectChatIsRead() {
        val plain = update()
        assertFalse(plain.isCompletionCandidate(directConversation = true))
        AgentSenderRegistry.remember("account", GROUP, agent)
        assertTrue(plain.isCompletionCandidate(directConversation = true))
        assertFalse(plain.isCompletionCandidate(directConversation = false))
        assertFalse(update(isMention = true).isCompletionCandidate(directConversation = true))
        assertFalse(update(reactionEmoji = "👍").isCompletionCandidate(directConversation = true))
        assertFalse(update(messageIdHex = null).isCompletionCandidate(directConversation = true))
        assertFalse(update(isFromSelf = true).isCompletionCandidate(directConversation = true))
    }

    /** A notification for the agent's message `answer`, with the given overrides. */
    private fun update(
        isMention: Boolean = false,
        reactionEmoji: String? = null,
        messageIdHex: String? = "answer",
        isFromSelf: Boolean = false,
    ) = NotificationUpdateFfi(
        isMention = isMention,
        notificationKey = "key",
        conversationKey = "conversation",
        trigger = NotificationTriggerFfi.NEW_MESSAGE,
        trafficClass = NotificationTrafficClassFfi.STANDARD,
        accountRef = "account",
        accountIdHex = me,
        groupIdHex = GROUP,
        groupName = "Agent",
        isDm = true,
        messageIdHex = messageIdHex,
        sender = NotificationUserFfi(accountIdHex = agent, displayName = "Agent", pictureUrl = null),
        receiver = NotificationUserFfi(accountIdHex = me, displayName = "Me", pictureUrl = null),
        previewText = "Done",
        timestampMs = 1234,
        isFromSelf = isFromSelf,
        reactionEmoji = reactionEmoji,
        reactedToPreview = null,
        sticker = null,
    )

    private companion object {
        const val GROUP = "group"
    }
}
