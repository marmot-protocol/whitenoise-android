package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which agents the list in AI agents shows, and in which chats. */
class AgentDirectoryTest {
    private val known = KnownAgentAccounts.of(listOf(CODEX, CLAUDE), ownAccountIdHex = ME)

    /** Marked agents lead, and recent chats decide the order in both parts. */
    @Test
    fun myAgentsComeFirstAndEachPartIsRecentFirst() {
        val chats =
            listOf(chat("1", ME, CLAUDE), chat("2", ME, CODEX, HUMAN), chat("3", ME, HERMES), chat("4", ME, CODEX))
        val agents = agentDirectory(chats, ME, known, MyAgents(setOf(HERMES)))

        assertEquals(listOf(HERMES, CLAUDE, CODEX), agents.map { it.accountIdHex })
        assertEquals(listOf(true, false, false), agents.map { it.mine })
        assertEquals(listOf("2", "4"), agents.last().chatIds)
        assertEquals(listOf("4"), agents.last().directChatIds)
    }

    /** The chat list puts a pinned chat first however old it is. Here the newest chat leads, and so does its agent. */
    @Test
    fun aPinnedChatDoesNotComeBeforeANewerOne() {
        val pinned = chat("1", ME, CODEX, HERMES).activeAt(100uL, pinned = true)
        val newer = chat("2", ME, CODEX, HUMAN).activeAt(300uL)
        val other = chat("3", ME, CLAUDE).activeAt(200uL)
        val listed = listOf(pinned, newer, other)

        val agents = agentDirectory(listed, ME, known, MyAgents.None)
        assertEquals(listOf(CODEX, CLAUDE), agents.map { it.accountIdHex })
        assertEquals(listOf("2", "1"), agents.first().chatIds)
        assertEquals("newer people first", HUMAN, agentCandidates(listed, ME, known).first().accountIdHex)
    }

    /** What this device remembers of an agent does not matter once it is in no chat anymore. */
    @Test
    fun anAgentThatLeftEveryChatIsNotListed() {
        val mine = MyAgents(setOf(CODEX))
        assertEquals(1, agentDirectory(listOf(chat("1", ME, CODEX)), ME, known, mine).size)
        assertTrue(agentDirectory(listOf(chat("1", ME, HUMAN)), ME, known, mine).isEmpty())
    }

    /** A chat with unread members, an invitation and a chat the user left never list an agent. */
    @Test
    fun onlyJoinedChatsWithAReadMemberListCount() {
        val unread = chat("1", ME, CODEX).copy(memberSnapshot = null)
        val invite = chat("2", ME, CODEX).let { it.copy(group = it.group.copy(pendingConfirmation = true)) }
        val left = chat("3", CODEX, HUMAN)
        val removed = chat("4", ME, CODEX).copy(removed = true)
        assertTrue(agentDirectory(listOf(unread, invite, left, removed), ME, known, MyAgents.None).isEmpty())
    }

    /** Neither the user, even with a mark, nor a person appears among the agents. */
    @Test
    fun theUserAndPeopleAreNeverListed() {
        val all = KnownAgentAccounts.of(listOf(ME, CODEX), ownAccountIdHex = null)
        val agents = agentDirectory(listOf(chat("1", ME, CODEX, HUMAN)), ME.uppercase(), all, MyAgents(setOf(ME)))
        assertEquals(listOf(CODEX), agents.map { it.accountIdHex })
        assertTrue(agentDirectory(listOf(chat("1", ME, CODEX)), null, known, MyAgents.None).isEmpty())
    }

    /** A chat found twice counts once, and a group is never taken for the two-person chat. */
    @Test
    fun aRepeatedChatCountsOnceAndAGroupIsNoDirectChat() {
        val group = chat("1", ME, CODEX, HUMAN)
        val agent = agentDirectory(listOf(group, group), ME, known, MyAgents.None).single()
        assertEquals(1, agent.chats.size)
        assertTrue(agent.directChatIds.isEmpty())
    }

    /** A group that only the user and the agent are left in holds no report of whether the agent runs. */
    @Test
    fun aNewerGroupOfTwoDoesNotHideTheDirectChat() {
        val pair = chat("1", ME, CODEX)
        val projection = checkNotNull(pair.projection).copy(conversationKind = ChatConversationKindFfi.GROUP)
        val group = pair.copy(projection = projection)
        val direct = chat("2", ME, CODEX)
        val agents = agentDirectory(listOf(group, direct), ME, known, MyAgents.None)
        assertEquals(listOf("2"), agents.single().directChatIds)
    }

    /** A mark or an accepted direct chat makes an agent trusted. A group and a direct chat that ended do not. */
    @Test
    fun aMarkOrAnAcceptedDirectChatIsTrust() {
        val direct = chat("1", ME, CODEX)
        // A chat the user is leaving is not listed at all, so this one ended without the user leaving it.
        val broken = checkNotNull(direct.projection).copy(lifecycleState = GroupLifecycleStateFfi.UNRECOVERABLE)
        val ended = direct.copy(projection = broken)

        fun trusted(
            chat: ChatListItem,
            mine: MyAgents = MyAgents.None,
        ) = agentDirectory(listOf(chat), ME, known, mine).single().trusted

        assertTrue(trusted(direct))
        assertFalse(trusted(ended))
        assertFalse(trusted(chat("2", ME, CODEX, HUMAN)))
        assertTrue(trusted(ended, MyAgents(setOf(CODEX))))
    }

    /** People who may be agents are looked up in the smallest chat first, and never the user or a known agent. */
    @Test
    fun candidatesAreTheUnknownPeopleOfReadChats() {
        val chats =
            listOf(
                chat("1", ME, HUMAN, HERMES, CODEX),
                chat("2", ME, HERMES),
                chat("3", ME, CLAUDE),
                chat("4", ME, "1".repeat(64)).copy(memberSnapshot = null),
                chat("5", "2".repeat(64), "3".repeat(64)),
            )
        val expected = listOf(HERMES to "2", HUMAN to "1", HERMES to "1")
        assertEquals(expected, agentCandidates(chats, ME, known).map { it.accountIdHex to it.groupIdHex })
        assertTrue(agentCandidates(chats, null, known).isEmpty())
    }

    /** Small chats come before a crowd, and nobody in the crowd is left out. */
    @Test
    fun aCrowdIsLookedAtAfterTheSmallChats() {
        val crowd = Array(200) { it.toString(16).padStart(64, '0') }
        val candidates = agentCandidates(listOf(chat("1", ME, *crowd), chat("2", ME, HERMES)), ME, known)
        assertEquals(crowd.size + 1, candidates.size)
        assertEquals(AgentCandidate(HERMES, "2"), candidates.first())
    }

    /** This chat with its newest message at [at]. */
    private fun ChatListItem.activeAt(
        at: ULong,
        pinned: Boolean = false,
    ) = copy(projection = projection?.copy(activitySortAt = at, pinned = pinned))

    /** A chat with the given members. */
    private fun chat(
        id: String,
        vararg members: String,
    ) = ChatListItem(
        group = UiOtherFixtures.groupRecord(id, "nostr-$id"),
        latest = null,
        otherMemberAccount = null,
        memberCount = members.size,
        memberSnapshot = GroupMemberSnapshot(members.map { AppGroupMemberRecordFfi(it, null, it == ME) }),
        projection = UiOtherFixtures.chatListRow(id, "Chat $id"),
    )

    private companion object {
        val ME = "e".repeat(64)
        val HUMAN = "d".repeat(64)
        val CODEX = "a".repeat(64)
        val CLAUDE = "b".repeat(64)
        val HERMES = "c".repeat(64)
    }
}
