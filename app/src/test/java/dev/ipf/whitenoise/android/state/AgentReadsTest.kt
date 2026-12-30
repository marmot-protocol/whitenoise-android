package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.core.agent.AgentRightHolders.Everyone
import dev.ipf.whitenoise.android.core.agent.AgentRightHolders.Members
import dev.ipf.whitenoise.android.core.agent.AgentSessionRights
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the agents screens say about rights and running, and how much they read for it. */
@OptIn(ExperimentalCoroutinesApi::class)
class AgentReadsTest {
    /** Missing rights read as not reported, never as a permission. */
    @Test
    fun rightsNameWhatTheUserMayDo() {
        val me = Members(listOf(ME.uppercase()))
        val other = Members(listOf(OTHER))
        val none = Members(emptyList())
        mapOf(
            AgentSessionRights(prompt = Everyone, approve = me) to AgentStanding.AskAndApprove,
            AgentSessionRights(prompt = me, approve = other) to AgentStanding.Ask,
            AgentSessionRights(prompt = Everyone, approve = none) to AgentStanding.Ask,
            AgentSessionRights(prompt = other, approve = me) to AgentStanding.Approve,
            AgentSessionRights(prompt = other, approve = none) to AgentStanding.ViewOnly,
            null to AgentStanding.NotReported,
        ).forEach { (rights, standing) -> assertEquals("$rights", standing, agentStanding(rights, ME)) }
    }

    /** Offline is the whole answer, so no rights are read. */
    @Test
    fun anOfflineAgentIsCalledOfflineWithoutReadingItsRights() =
        runTest {
            val source = FakeSource(liveness = AgentLiveness(true, 100, 900))
            val reads = AgentReads(source) { 200 }
            val agent = agent("dm" to 2, "team" to 4)
            assertEquals(AgentSummary.Offline, reads.summary(agent))
            assertTrue(reads.isOffline(agent))
            assertTrue(source.standingReads.isEmpty())
        }

    /** The report lives in the chat with the user alone, so a group never says that an agent is offline. */
    @Test
    fun anAgentWithoutADirectChatIsNeverCalledOffline() =
        runTest {
            val source = FakeSource(liveness = AgentLiveness(true, 100, 900))
            assertFalse(AgentReads(source) { 200 }.readOffline(agent("team" to 3)))
            assertEquals(0, source.livenessReads)
        }

    /** Two direct chats can exist with one agent. The newest report counts, whichever chat it is in. */
    @Test
    fun theNewestReportOfAllDirectChatsCounts() =
        runTest {
            val stopped = AgentLiveness(true, 100, 900)
            val agent = agent("new" to 2, "old" to 2)

            val silent = FakeSource(reports = mapOf("old" to stopped))
            assertEquals(AgentSummary.Offline, AgentReads(silent) { 200 }.summary(agent))

            val running = FakeSource(reports = mapOf("new" to AgentLiveness(false, 150, 900), "old" to stopped))
            assertFalse(AgentReads(running) { 200 }.readOffline(agent))
        }

    /** The chat that was not read may say that the agent runs again. */
    @Test
    fun anUnreadDirectChatLeavesNoClaim() =
        runTest {
            val source = FakeSource(reports = mapOf("old" to AgentLiveness(true, 100, 900))).apply { unread = "new" }
            val reads = AgentReads(source) { 200 }
            val agent = agent("new" to 2, "old" to 2)
            assertFalse(reads.readOffline(agent))
            source.unread = null
            assertTrue(reads.readOffline(agent))
            assertEquals("each chat is read again", 4, source.livenessReads)

            source.unread = "old"
            assertFalse("a chat that cannot be read again is unread", reads.readOffline(agent))
        }

    /** An agent that keeps reporting is not offline because the screen showing it has been open for a while. */
    @Test
    fun anOpenScreenJudgesEachReportWhenItReadsIt() =
        runTest {
            var now = 200L
            val source = FakeSource(reports = mapOf("dm" to AgentLiveness(false, 100, 900)))
            val reads = AgentReads(source) { now }
            val agent = agent("dm" to 2)
            assertFalse(reads.readOffline(agent))

            now = 1_400
            assertFalse("the last report read is old, but there may be a newer one", reads.isOffline(agent))
            source.reports = mapOf("dm" to AgentLiveness(false, 1_300, 900))
            assertFalse(reads.readOffline(agent))
            assertFalse(reads.isOffline(agent))

            now = 2_501
            assertTrue("no newer report came", reads.readOffline(agent))
        }

    /** A stopped agent that was started again is not called offline any longer. */
    @Test
    fun anAgentThatRunsAgainIsNoLongerOffline() =
        runTest {
            val source = FakeSource(reports = mapOf("dm" to AgentLiveness(true, 100, 900)))
            val reads = AgentReads(source) { 200 }
            val agent = agent("dm" to 2)
            assertEquals(AgentSummary.Offline, reads.summary(agent))
            source.reports = mapOf("dm" to AgentLiveness(false, 150, 900))
            assertEquals(AgentSummary.Unknown, reads.summary(agent))
            assertFalse(reads.isOffline(agent))
        }

    /** A direct chat that is not listed yet may say that the agent runs again, and another chat may grant a right. */
    @Test
    fun anIncompleteChatListLeavesNoClaim() =
        runTest {
            val stopped = FakeSource(reports = mapOf("dm" to AgentLiveness(true, 100, 900)))
            val offline = AgentReads(stopped) { 200 }
            val agent = agent("dm" to 2)
            assertEquals(AgentSummary.Unknown, offline.summary(agent.copy(complete = false)))
            assertFalse(offline.isOffline(agent.copy(complete = false)))
            assertEquals(AgentSummary.Offline, offline.summary(agent))

            val viewOnly = AgentReads(FakeSource(mapOf("dm" to AgentStanding.ViewOnly)))
            assertEquals(AgentSummary.Unknown, viewOnly.summary(agent.copy(complete = false)))
            assertEquals(AgentSummary.ViewOnly, viewOnly.summary(agent))
        }

    /** Every direct chat has to be read for "Offline", and more than the limit are not read. */
    @Test
    fun aDirectChatBeyondTheLimitLeavesNoClaim() =
        runTest {
            val stopped = AgentLiveness(true, 100, 900)
            val four = (1..AgentReads.MAX_CHATS_PER_AGENT).map { "$it" to 2 }.toTypedArray()
            val reports = four.associate { it.first to stopped } + ("last" to AgentLiveness(false, 150, 900))

            val reads = AgentReads(FakeSource(reports = reports)) { 200 }
            assertTrue("four read chats settle it", reads.readOffline(agent(*four)))
            val five = agent(*four, "last" to 2)
            assertFalse("the fifth chat was not read", reads.isOffline(five))
            assertFalse(reads.readOffline(five))
        }

    /** Reports that were read while the agent had fewer chats are no longer read, so they do not count either. */
    @Test
    fun earlierReportsBeyondTheLimitLeaveNoClaim() =
        runTest {
            val stopped = AgentLiveness(true, 100, 900)
            val five = (0..AgentReads.MAX_CHATS_PER_AGENT).map { "$it" to 2 }.toTypedArray()
            val reads = AgentReads(FakeSource(reports = five.associate { it.first to stopped })) { 200 }
            assertTrue(reads.readOffline(agent(*five.drop(1).toTypedArray())))
            assertTrue(reads.readOffline(agent(*five.dropLast(1).toTypedArray())))
            assertFalse("no read would find that it runs again", reads.isOffline(agent(*five)))
        }

    /** Reading stops at the first chat where the user may ask. */
    @Test
    fun theFirstChatWhereTheUserMayAskAnswersTheSummary() =
        runTest {
            val source = FakeSource(mapOf("dm" to AgentStanding.Ask))
            assertEquals(AgentSummary.CanAsk, AgentReads(source).summary(agent("team" to 4, "dm" to 2)))
            assertEquals(listOf("dm"), source.standingReads)
        }

    /** "View only" would be wrong as long as one chat was not read or says nothing. */
    @Test
    fun viewOnlyNeedsEveryChatToSaySo() =
        runTest {
            val view = AgentStanding.ViewOnly
            val two = agent("a" to 3, "b" to 3)
            assertEquals(
                AgentSummary.ViewOnly,
                AgentReads(FakeSource(mapOf("a" to view, "b" to view))).summary(two),
            )
            assertEquals(AgentSummary.Unknown, AgentReads(FakeSource(mapOf("a" to view))).summary(two))

            val many = (1..6).map { "$it" to 3 }.toTypedArray()
            val source = FakeSource(many.associate { it.first to view })
            assertEquals(AgentSummary.Unknown, AgentReads(source).summary(agent(*many)))
            assertEquals(AgentReads.MAX_CHATS_PER_AGENT, source.standingReads.size)
        }

    /** A failure leaves the row without a claim and is not remembered. */
    @Test
    fun aFailedReadSaysNothingAndIsTriedAgain() =
        runTest {
            val source = FakeSource(mapOf("a" to AgentStanding.Ask)).apply { failing = true }
            val reads = AgentReads(source)
            assertNull(reads.readStanding(AGENT, "a"))
            assertNull(reads.standing(AGENT, "a"))
            source.failing = false
            assertEquals(AgentStanding.Ask, reads.readStanding(AGENT, "a"))
            reads.readStanding(AGENT, "a")
            assertEquals("a finished read is kept", 2, source.standingReads.size)
        }

    /** A failure is known until Retry, which reads that chat again by itself, or until a read succeeds. */
    @Test
    fun aFailedReadIsKnownUntilItIsTriedAgain() =
        runTest {
            val source = FakeSource(mapOf("a" to AgentStanding.Ask)).apply { failing = true }
            val reads = AgentReads(source)
            assertFalse("not read yet", reads.standingFailed(AGENT, "a"))
            reads.readStanding(AGENT, "a")
            assertTrue(reads.standingFailed(AGENT, "a"))
            assertFalse("another chat", reads.standingFailed(AGENT, "b"))

            val before = reads.attempt
            reads.retryFailed()
            assertEquals(before + 1, reads.attempt)
            assertTrue("it failed again", reads.standingFailed(AGENT, "a"))

            source.failing = false
            reads.retryFailed()
            assertFalse(reads.standingFailed(AGENT, "a"))
            assertEquals(AgentStanding.Ask, reads.standing(AGENT, "a"))
            reads.retryFailed()
            assertEquals("nothing is left to read", 3, source.standingReads.size)
        }

    /** Leaving a row is not a failure. */
    @Test
    fun aCancelledReadIsNotAFailure() =
        runTest {
            val reads = AgentReads(FakeSource().apply { hold = CompletableDeferred() })
            val row = launch { reads.readStanding(AGENT, "a") }
            runCurrent()
            row.cancel()
            runCurrent()
            assertFalse(reads.standingFailed(AGENT, "a"))
        }

    /** Many rows at once stay at the limit, and a row that leaves gives its place back. */
    @Test
    fun readsAreBoundedAndCancelled() =
        runTest {
            val source = FakeSource().apply { hold = CompletableDeferred() }
            val reads = AgentReads(source)
            val rows = (1..20).map { launch { reads.readStanding(AGENT, "$it") } }
            runCurrent()
            assertEquals(AgentReads.MAX_PARALLEL_READS, source.running)
            rows.take(AgentReads.MAX_PARALLEL_READS).forEach { it.cancel() }
            runCurrent()
            assertEquals(AgentReads.MAX_PARALLEL_READS, source.running)
            assertEquals(2 * AgentReads.MAX_PARALLEL_READS, source.standingReads.size)
            rows.forEach { it.cancel() }
            runCurrent()
            assertEquals(0, source.running)
        }

    private class FakeSource(
        private val standings: Map<String, AgentStanding> = emptyMap(),
        private val liveness: AgentLiveness? = null,
        var reports: Map<String, AgentLiveness> = emptyMap(),
    ) : AgentReadSource {
        val standingReads = mutableListOf<String>()
        var livenessReads = 0
        var running = 0
        var failing = false
        var unread: String? = null
        var hold: CompletableDeferred<Unit>? = null

        /** Records the read, then answers from the prepared standings. */
        override suspend fun standing(
            agentIdHex: String,
            groupIdHex: String,
        ): AgentStanding {
            standingReads += groupIdHex
            check(!failing)
            running++
            try {
                if (hold != null) awaitCancellation()
            } finally {
                running--
            }
            return standings[groupIdHex] ?: AgentStanding.NotReported
        }

        /** Answers from the prepared notices. */
        override suspend fun liveness(
            agentIdHex: String,
            groupIdHex: String,
        ): AgentLiveness? {
            livenessReads++
            check(groupIdHex != unread)
            return reports[groupIdHex] ?: liveness
        }
    }

    /** An agent in chats named and sized by [chats]. */
    private fun agent(vararg chats: Pair<String, Int>) =
        AgentDirectoryEntry(
            AGENT,
            mine = false,
            chats =
                chats.map { (id, size) ->
                    val members = List(size) { AppGroupMemberRecordFfi("$it".repeat(64), null, it == 0) }
                    ChatListItem(
                        group = UiOtherFixtures.groupRecord(id, "nostr-$id"),
                        latest = null,
                        otherMemberAccount = null,
                        memberCount = size,
                        memberSnapshot = GroupMemberSnapshot(members),
                        projection = UiOtherFixtures.chatListRow(id, "Chat $id"),
                    )
                },
        )

    private companion object {
        val ME = "e".repeat(64)
        val OTHER = "d".repeat(64)
        val AGENT = "a".repeat(64)
    }
}
