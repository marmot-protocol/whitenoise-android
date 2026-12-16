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

class AgentCompletionNotificationClassTest {
    private val me = "aa".repeat(32)
    private val other = "bb".repeat(32)
    private val agent = "cc".repeat(32)
    private val rows = mutableListOf<TimelineMessageRecordFfi>()
    private var reads = 0

    @After
    fun forgetAgents() = AgentSenderRegistry.clearForTest()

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

    private fun prompt(
        id: String = "prompt",
        sender: String = me,
    ) = add(id, sender)

    private fun turn(
        turn: String = "t1",
        startedBy: String? = "prompt",
    ) = add("turn-row-$turn", agent, item = item("turn", turn, startedBy))

    private fun tool(index: Int) = add("tool-$index", agent, item = item("tool", "t1", null))

    private fun answer(
        id: String = "answer",
        tags: List<List<String>> = listOf(listOf("turn", "t1")),
        deleted: Boolean = false,
    ) = add(id, agent, tags, deleted = deleted)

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
        reads++
        val matching = rows.filter { it.sender == query.sender }
        val end = query.beforeMessageId?.let { id -> matching.indexOfFirst { it.messageIdHex == id } } ?: matching.size
        val start = (end - (query.limit?.toInt() ?: end)).coerceAtLeast(0)
        return TimelinePageFfi(matching.subList(start, end), hasMoreBefore = start > 0, hasMoreAfter = false)
    }

    private fun completes(answer: String = "answer") = isCompletionFor(GROUP, agent, me, answer, ::read)

    @Test
    fun aFinalAnswerToMyRequestIsACompletion() {
        prompt()
        turn()
        answer()
        assertTrue(completes())
    }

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

    @Test
    fun anAnswerToAnotherMembersRequestIsNot() {
        prompt(sender = other)
        turn()
        answer()
        assertFalse(completes())
    }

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

    @Test
    fun anUntaggedOrDeletedAnswerIsNot() {
        prompt()
        turn()
        answer(id = "untagged", tags = emptyList())
        answer(id = "deleted", deleted = true)
        assertFalse(completes("untagged"))
        assertFalse(completes("deleted"))
    }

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

    @Test
    fun aTurnRowBehindManyToolRowsIsFoundOnTheNextPage() {
        prompt()
        turn()
        repeat(250) { tool(it) }
        answer()
        assertTrue(completes())
        assertEquals("three pages of the agent's rows, one of mine", 4, reads)
    }

    @Test
    fun readingStopsAfterThreePagesOfTheAgentsRows() {
        prompt()
        turn()
        repeat(450) { tool(it) }
        answer()
        assertFalse(completes())
        assertEquals(3, reads)
    }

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
