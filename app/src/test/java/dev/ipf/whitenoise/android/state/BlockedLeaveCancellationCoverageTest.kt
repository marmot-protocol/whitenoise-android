package dev.ipf.whitenoise.android.state

import android.os.Looper
import dev.ipf.marmotkit.ConversationCapabilitiesFfi
import dev.ipf.marmotkit.ConversationParticipationFfi.ACTIVE
import dev.ipf.marmotkit.ConversationParticipationFfi.LEAVING
import dev.ipf.marmotkit.ConversationParticipationFfi.LEFT
import dev.ipf.marmotkit.ConversationParticipationFfi.REMOVED
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * MarmotKit blocks a leave that would leave a group without an admin, and offers to cancel it in the conversation
 * window. The chat and Chat info must pass that offer on, and must never make one up from a failed or retired read.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class BlockedLeaveCancellationCoverageTest {
    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val controllers = mutableListOf<ConversationController>()

    /** Closes the conversations and the coroutines this class started. */
    @After
    fun tearDown() {
        controllers.forEach(ConversationController::onCleared)
        main.cancel()
    }

    /** A chat opened while the leave is already blocked offers Cancel leave, which brings every member back. */
    @Test
    fun chatOpenedWhileBlockedOffersCancelLeave() {
        val engine = BlockedLeaveEngine(blocked = true)
        val controller = openChat(engine)
        assertOffersCancelLeave(controller)
        assertCancelLeaveRestoresTheGroup(controller, engine)
    }

    /** The other admin steps down while the chat is open, and the action works without leaving the chat. */
    @Test
    fun blockArrivingInAnOpenChatOffersCancelLeave() {
        val engine = BlockedLeaveEngine(blocked = false)
        val controller = openChat(engine)
        assertFalse(controller.showsBlockedLeave)
        engine.block()
        assertOffersCancelLeave(controller)
        assertCancelLeaveRestoresTheGroup(controller, engine)
    }

    /** Chat info reads details that do not mention the leave, which must not turn Cancel leave into Refresh. */
    @Test
    fun chatInfoKeepsCancelLeaveWhenItsDetailsOmitTheLeave() {
        val engine = BlockedLeaveEngine(blocked = true)
        val controller = openChat(engine)
        assertTrue(onMain { controller.refreshManagementState() })
        assertOffersCancelLeave(controller)
        assertCancelLeaveRestoresTheGroup(controller, engine)
    }

    /** A details read can beat the live window. The leave is still blocked then, so Cancel leave waits instead. */
    @Test
    fun detailsReadBeforeTheLiveWindowKeepsCancelLeaveWaiting() {
        val engine = BlockedLeaveEngine(blocked = true).apply { withholdPermissions() }
        val controller = openChat(engine)
        assertTrue(onMain { controller.refreshManagementState() })
        assertWaitsForTheLiveWindow(controller)
        assertFalse(onMain { controller.cancelBlockedLeave() })
        assertEquals(emptyList<Pair<String, String>>(), engine.cancellations)
        engine.goLive()
        assertOffersCancelLeave(controller)
        assertCancelLeaveRestoresTheGroup(controller, engine)
    }

    /** A leave that was never published keeps the account a member, which must not read as a finished cancellation. */
    @Test
    fun detailsReadOfAnUnpublishedLeaveKeepsCancelLeave() {
        val engine = BlockedLeaveEngine(blocked = true, leavePublished = false).apply { withholdPermissions() }
        val controller = openChat(engine)
        assertTrue(onMain { controller.refreshManagementState() })
        assertWaitsForTheLiveWindow(controller)
        assertFalse(controller.canSendMessages)
        engine.goLive()
        assertOffersCancelLeave(controller)
        assertCancelLeaveRestoresTheGroup(controller, engine)
    }

    /** MarmotKit cancelled the leave and only its answer got lost. The old window must not keep the chat blocked. */
    @Test
    fun cancellationWhoseAnswerIsLostFreesTheChat() {
        val engine = BlockedLeaveEngine(blocked = true).apply { announcesCancellation = false }
        val controller = openChat(engine)
        assertOffersCancelLeave(controller)
        engine.cancelBreaksOff = CancelBreak.BEFORE_THE_ANSWER_ARRIVES
        assertCancelLeaveRestoresTheGroup(controller, engine)
        assertNull("the cancellation did not fail", controller.lastMutationError)
        assertEquals("the old window is still up", engine.frame.revision, controller.window.frame?.revision)
        assertTrue("its permissions are outdated", controller.canSendMessages)
        engine.block()
        assertOffersCancelLeave(controller)
        assertFalse("the next window counts again", controller.canSendMessages)
    }

    /** Opening Chat Info during readback must not lose the proof that a cancellation committed. */
    @Test
    fun chatInfoCannotSupersedeCancellationReadback() {
        val engine = BlockedLeaveEngine(blocked = true).apply { announcesCancellation = false }
        val controller = openChat(engine)
        assertOffersCancelLeave(controller)
        engine.cancelBreaksOff = CancelBreak.BEFORE_THE_ANSWER_ARRIVES
        val reading = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        engine.beforeDetails = {
            engine.beforeDetails = {}
            reading.complete(Unit)
            resume.await()
        }
        val cancellation = main.async { controller.cancelBlockedLeave() }
        try {
            awaitConversationCondition { reading.isCompleted }
            assertEquals(1, engine.cancellations.size)
            assertFalse("Chat Info cannot settle a lost reply", onMain { controller.refreshManagementState() })
            assertFalse(controller.canSendMessages)
        } finally {
            resume.complete(Unit)
        }
        assertTrue("the superseded cancellation must read again", onMain { cancellation.await() })
        assertNull(controller.lastMutationError)
        assertTrue(controller.canSendMessages)
        assertEquals(1, engine.cancellations.size)
    }

    /** A failed Chat Info read takes the token without verifying membership after a successful cancel. */
    @Test
    fun acceptedCancellationSurvivesFailedChatInfoRead() {
        val engine = BlockedLeaveEngine(blocked = true).apply { announcesCancellation = false }
        val controller = openChat(engine)
        assertOffersCancelLeave(controller)
        val reading = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        engine.beforeDetails = {
            engine.beforeDetails = {}
            reading.complete(Unit)
            resume.await()
        }
        val cancellation = main.async { controller.cancelBlockedLeave() }
        try {
            awaitConversationCondition { reading.isCompleted }
            assertEquals(BlockedLeave.CANCELLED, controller.blockedLeave)
            engine.detailsFailure = IllegalStateException("Chat Info unavailable")
            assertFalse(onMain { controller.refreshManagementState() })
        } finally {
            engine.detailsFailure = null
            resume.complete(Unit)
        }
        assertTrue(onMain { cancellation.await() })
        assertTrue(controller.canSendMessages)
        assertFalse(controller.showsBlockedLeave)
        assertEquals(1, engine.cancellations.size)
    }

    /** Continuous token replacement must leave a manual refresh available without repeating the cancel. */
    @Test
    fun repeatedSupersessionStopsAtTheReadLimit() {
        val engine = BlockedLeaveEngine(blocked = true).apply { announcesCancellation = false }
        val controller = openChat(engine)
        assertOffersCancelLeave(controller)
        var reads = 0
        engine.beforeDetails = {
            reads += 1
            if (reads <= MAX_ROSTER_AUTHORITY_READS) controller.managementStateLifetime.advance()
        }
        assertFalse(onMain { controller.cancelBlockedLeave() })
        assertEquals(MAX_ROSTER_AUTHORITY_READS, reads)
        assertTrue(controller.blockedLeaveNeedsReadback)
        assertTrue(onMain { controller.cancelBlockedLeave() })
        assertEquals(1, engine.cancellations.size)
    }

    /** A pre-cancel window may reach Compose after membership has already been restored. */
    @Test
    fun queuedLeavingFrameCannotUndoRestoration() {
        val engine = BlockedLeaveEngine(blocked = true).apply { announcesCancellation = false }
        val controller = openChat(engine)
        assertOffersCancelLeave(controller)
        engine.queueLeavingFrame()
        val queued = engine.frame
        assertTrue(onMain { controller.cancelBlockedLeave() })
        controller.window.install(queued)
        assertTrue(controller.canSendMessages)
        assertNull(controller.window.capabilities)
        engine.block()
        assertOffersCancelLeave(controller)
        assertFalse(controller.canSendMessages)
    }

    /** The same error before anything was saved. The member list looks the same, so it must not free the chat. */
    @Test
    fun cancellationThatFailsKeepsTheLeaveAndCanBeRepeated() {
        for (published in listOf(true, false)) {
            val engine = BlockedLeaveEngine(blocked = true, leavePublished = published)
            val controller = openChat(engine)
            assertOffersCancelLeave(controller)
            engine.cancelBreaksOff = CancelBreak.BEFORE_THE_LEAVE_IS_CLEARED
            assertFalse(onMain { controller.cancelBlockedLeave() })
            assertNotNull("the failure must be shown", controller.lastMutationError)
            assertFalse(controller.canSendMessages)
            assertOffersCancelLeave(controller)
            engine.cancelBreaksOff = null
            assertTrue(onMain { controller.cancelBlockedLeave() })
            assertNull(controller.lastMutationError)
            assertFalse(controller.showsBlockedLeave)
            assertTrue(controller.isSelfMember)
            assertEquals(2, engine.cancellations.size)
        }
    }

    /**
     * The leave is cleared, but the membership write failed. MarmotKit still reads as left then, and refuses a second
     * cancellation. Nothing proves the outcome until MarmotKit repairs the membership, so the chat waits for that.
     */
    @Test
    fun cancellationWithoutItsMembershipWriteWaitsForMarmotKit() {
        val engine = BlockedLeaveEngine(blocked = true).apply { announcesCancellation = false }
        val controller = openChat(engine)
        assertOffersCancelLeave(controller)
        engine.cancelBreaksOff = CancelBreak.BEFORE_THE_MEMBERSHIP_IS_WRITTEN
        repeat(2) {
            assertFalse(onMain { controller.cancelBlockedLeave() })
            assertNotNull("the failure must be shown", controller.lastMutationError)
            assertFalse(controller.canSendMessages)
        }
        engine.reopenAccount()
        assertTrue(settles { controller.canSendMessages && !controller.showsBlockedLeave })
        assertTrue(controller.isSelfMember)
    }

    /** MarmotKit reports the leave as over while the answer is lost. Then nothing may claim that Cancel failed. */
    @Test
    fun lostAnswerAfterTheGroupUpdateShowsNoFailure() {
        val engine = BlockedLeaveEngine(blocked = true).apply { announcesCancellation = false }
        val controller = openChat(engine)
        assertOffersCancelLeave(controller)
        engine.cancelBreaksOff = CancelBreak.BEFORE_THE_ANSWER_ARRIVES
        engine.beforeDetails = {
            engine.beforeDetails = {}
            controller.applyGroupStateForTest(engine.group())
        }
        assertTrue("read membership again after the group update", onMain { controller.cancelBlockedLeave() })
        assertEquals(BlockedLeave.NONE, controller.blockedLeave)
        assertNull("nothing failed", controller.lastMutationError)
        assertEquals(1, engine.cancellations.size)
        assertTrue(controller.canSendMessages)
    }

    /** An ordinary refresh under a window that says leaving changes nothing, whatever membership it returns. */
    @Test
    fun ordinaryRefreshUnderALeavingWindowChangesNothing() {
        val engine = BlockedLeaveEngine(blocked = true)
        val controller = openChat(engine)
        assertOffersCancelLeave(controller)
        assertTrue(onMain { controller.refreshManagementState() })
        assertOffersCancelLeave(controller)
        engine.endLeave()
        assertFalse("a member that still reads as left is not settled", onMain { controller.refreshManagementState() })
        assertOffersCancelLeave(controller)
        assertFalse(controller.canSendMessages)
        engine.goLive()
        assertTrue(settles { controller.canSendMessages && !controller.showsBlockedLeave })
        assertEquals(emptyList<Pair<String, String>>(), engine.cancellations)
    }

    /**
     * When a read that lists the account as a member ends the notice, in every state. A row is the leave and the
     * membership before the read. A column is the reason for the read and what the window says.
     */
    @Test
    fun memberReadEndsTheLeaveOnlyWithProof() {
        val columns =
            listOf(
                MemberRead.OTHER to ACTIVE,
                MemberRead.REFRESH to null,
                MemberRead.REFRESH to LEAVING,
                MemberRead.REFRESH to ACTIVE,
                MemberRead.AFTER_CANCEL to null,
                MemberRead.AFTER_CANCEL to LEAVING,
                MemberRead.AFTER_CANCEL to ACTIVE,
            )
        val rows =
            BlockedLeave.entries.flatMap { leave ->
                listOf(SelfMembershipFfi.LEFT, SelfMembershipFfi.MEMBER).map { previous ->
                    val cells = columns.map { (read, window) -> leave.endsWithMemberRead(read, window, previous) }
                    (listOf("$leave, was $previous") + cells.map { if (it) "ends" else "-" }).joinToString(" | ")
                }
            }
        assertEquals(MEMBER_READ_TABLE.trimIndent(), (listOf(MEMBER_READ_COLUMNS) + rows).joinToString("\n"))
    }

    /**
     * The notice in every state. A row is what MarmotKit's group stream, a details read and the person's own cancel
     * said about the leave, a column is what the conversation window says. An opening window and a live one without
     * the permission look the same, so the group stream decides between them. Refresh appears only where the leave is
     * over or cancelled and the members are still unread.
     */
    @Test
    fun noticeFollowsMarmotKitInEveryState() {
        val rows =
            leaveHistories.map { (label, happens) ->
                val engine = BlockedLeaveEngine(blocked = true)
                val controller = openChat(engine)
                onMain { happens(controller, engine) }
                val cells =
                    windowAnswers(engine).map { answer ->
                        val notice = blockedLeaveNotice(controller.blockedLeave, answer, detailsOffer = false)
                        NOTICE_LABELS.getValue(notice)
                    }
                (listOf(label) + cells).joinToString(" | ")
            }
        assertEquals(NOTICE_TABLE.trimIndent(), (listOf(NOTICE_COLUMNS) + rows).joinToString("\n"))
    }

    /** Nothing offers the action until MarmotKit does: not an opening window, and not a failed details read. */
    @Test
    fun failedDetailsReadNeverOffersCancelLeave() {
        val engine = BlockedLeaveEngine(blocked = true).apply { withholdPermissions() }
        engine.detailsFailure = IllegalStateException("details unavailable")
        val controller = openChat(engine)
        assertFalse(onMain { controller.refreshManagementState() })
        assertTrue(controller.showsBlockedLeave)
        assertFalse(controller.canCancelBlockedLeave)
        assertFalse(onMain { controller.cancelBlockedLeave() })
        assertEquals(emptyList<Pair<String, String>>(), engine.cancellations)
        engine.goLive()
        assertOffersCancelLeave(controller)
    }

    /** An offer that arrives after the person switched account or closed the chat never reaches MarmotKit. */
    @Test
    fun lateOfferAfterAnAccountOrChatSwitchCannotCancel() {
        val switches =
            listOf<(ConversationController) -> Unit>(
                { it.appState.replaceActiveAccountForTest("bob") },
                ConversationController::onCleared,
            )
        switches.forEach { switchAway ->
            val engine = BlockedLeaveEngine(blocked = true).apply { withholdPermissions() }
            val controller = openChat(engine)
            switchAway(controller)
            engine.goLive()
            controller.window.install(engine.frame)
            assertTrue("only the ownership check may refuse the tap", controller.canCancelBlockedLeave)
            assertFalse(onMain { controller.cancelBlockedLeave() })
            assertEquals(emptyList<Pair<String, String>>(), engine.cancellations)
        }
    }

    /** An accepted cancellation only retries the member read, even while the old window still offers to cancel. */
    @Test
    fun acceptedCancellationIsNotRepeatedWhileItsReadbackFails() {
        val engine = BlockedLeaveEngine(blocked = true)
        val controller = openChat(engine)
        assertOffersCancelLeave(controller)
        engine.announcesCancellation = false
        engine.detailsFailure = IllegalStateException("details unavailable")
        assertFalse(onMain { controller.cancelBlockedLeave() })
        assertTrue(controller.blockedLeaveNeedsReadback)
        assertTrue(controller.canCancelBlockedLeave)
        engine.detailsFailure = null
        assertTrue(onMain { controller.cancelBlockedLeave() })
        assertEquals(1, engine.cancellations.size)
        assertFalse(controller.showsBlockedLeave)
        assertEquals(3, controller.members.size)
    }

    /** The reason is up and its Cancel leave is disabled. Nothing asks to refresh. */
    private fun assertWaitsForTheLiveWindow(controller: ConversationController) {
        assertEquals(BlockedLeaveNotice.CANCEL_WAITING, controller.blockedLeaveNotice)
        assertTrue("the notice must stay", controller.showsBlockedLeave)
        assertFalse("nothing is over yet, so nothing asks to refresh", controller.blockedLeaveNeedsReadback)
        assertEquals(R.string.group_leave_blocked_hint, controller.blockedLeaveHint())
        assertFalse("MarmotKit has not granted the cancellation", controller.canCancelBlockedLeave)
    }

    /** What the window can say, in the order of the table's columns. */
    private fun windowAnswers(engine: BlockedLeaveEngine): List<ConversationCapabilitiesFfi?> {
        val live = engine.frame.header.capabilities
        val base = live.copy(canSend = false, canLeave = false, canCancelLeave = false)
        return listOf(
            null,
            base.copy(participation = LEAVING),
            base.copy(participation = LEAVING, canCancelLeave = true),
            base.copy(participation = LEAVING),
            base.copy(participation = ACTIVE, canSend = true),
            base.copy(participation = LEFT),
            base.copy(participation = REMOVED),
        )
    }

    /** What happened to a leave that was blocked when the chat opened, by row of the table. */
    private val leaveHistories: List<Pair<String, suspend (ConversationController, BlockedLeaveEngine) -> Unit>> =
        listOf(
            "blocked" to { _, _ -> },
            "blocked, then a details read" to { controller, _ -> assertTrue(controller.refreshManagementState()) },
            "blocked, then a cancel that failed" to { controller, engine ->
                engine.cancelBreaksOff = CancelBreak.BEFORE_THE_LEAVE_IS_CLEARED
                assertFalse(controller.cancelBlockedLeave())
            },
            "goes on" to { controller, engine ->
                controller.applyGroupStateForTest(engine.group().copy(leaveBlocked = false))
            },
            "goes on, then a details read" to { controller, engine ->
                controller.applyGroupStateForTest(engine.group().copy(leaveBlocked = false))
                assertTrue(controller.refreshManagementState())
                assertTrue(controller.group.leaveRequestPending)
                assertFalse(controller.group.leaveBlocked)
            },
            "over, members unread" to { controller, engine ->
                engine.detailsFailure = IllegalStateException("details unavailable")
                val over = engine.group().copy(leaveRequestPending = false, leaveBlocked = false)
                controller.applyGroupStateForTest(over)
                assertFalse(controller.refreshManagementState())
            },
            "over, members read" to { controller, engine ->
                engine.endLeave()
                controller.applyGroupStateForTest(engine.group())
                assertTrue(controller.refreshManagementState())
            },
            "cancelled, members unread" to { controller, engine ->
                engine.announcesCancellation = false
                engine.detailsFailure = IllegalStateException("details unavailable")
                assertFalse(controller.cancelBlockedLeave())
                assertEquals(1, engine.cancellations.size)
            },
            "cancelled, answer lost, members read" to { controller, engine ->
                engine.announcesCancellation = false
                engine.cancelBreaksOff = CancelBreak.BEFORE_THE_ANSWER_ARRIVES
                assertTrue(controller.cancelBlockedLeave())
            },
            "removed from the group" to { controller, engine ->
                controller.applyGroupStateForTest(engine.group().copy(selfMembership = SelfMembershipFfi.REMOVED))
            },
        )

    /** The notice is up, its button works, and it reads Cancel leave rather than Refresh. */
    private fun assertOffersCancelLeave(controller: ConversationController) {
        settles { controller.canCancelBlockedLeave && !controller.blockedLeaveNeedsReadback }
        assertTrue("the chat must say that the leave is blocked", controller.showsBlockedLeave)
        assertFalse("the notice must say Cancel leave, not Refresh", controller.blockedLeaveNeedsReadback)
        assertTrue("MarmotKit's window offers to cancel, so the button must work", controller.canCancelBlockedLeave)
    }

    /** One tap reaches MarmotKit once, and the account is back among all three members. */
    private fun assertCancelLeaveRestoresTheGroup(
        controller: ConversationController,
        engine: BlockedLeaveEngine,
    ) {
        onMain { controller.cancelBlockedLeave() }
        assertTrue("the notice must go away", settles { !controller.showsBlockedLeave && controller.isSelfMember })
        assertEquals(
            listOf(ConversationTimelineTestIds.ACCOUNT_REF to ConversationTimelineTestIds.GROUP_ID),
            engine.cancellations,
        )
        assertEquals(3, controller.members.size)
    }

    /** Opens the conversation and closes it after the test. */
    private fun openChat(engine: BlockedLeaveEngine): ConversationController {
        val controller = engine.openConversation()
        controllers += controller
        return controller
    }

    /** Runs [block] on the main looper and returns its result. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> onMain(block: suspend () -> T): T {
        val result = main.async { block() }
        awaitConversationCondition { result.isCompleted }
        return result.getCompleted()
    }

    /**
     * Pumps the main looper until [condition] holds, and reports whether it did within the deadline. Live windows are
     * batched for a few milliseconds on that looper, so its paused clock is nudged forward.
     */
    private fun settles(condition: () -> Boolean): Boolean {
        val outcome =
            runCatching {
                awaitConversationCondition(SETTLE_TIMEOUT_MS) {
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(WINDOW_BATCH_MS))
                    condition()
                }
            }
        return outcome.isSuccess
    }

    private companion object {
        const val SETTLE_TIMEOUT_MS = 2_000L
        const val WINDOW_BATCH_MS = 10L

        /** How the table spells each notice. */
        val NOTICE_LABELS =
            mapOf(
                BlockedLeaveNotice.HIDDEN to "-",
                BlockedLeaveNotice.CANCEL_WAITING to "cancel, grey",
                BlockedLeaveNotice.CANCEL to "cancel",
                BlockedLeaveNotice.REFRESH to "refresh",
            )
        const val MEMBER_READ_COLUMNS =
            "leave | other | refresh, no window | refresh, leaving | refresh, member | " +
                "cancel, no window | cancel, leaving | cancel, member"
        const val MEMBER_READ_TABLE = """
            leave | other | refresh, no window | refresh, leaving | refresh, member | cancel, no window | cancel, leaving | cancel, member
            NONE, was LEFT | - | - | - | - | - | - | -
            NONE, was MEMBER | - | - | - | - | - | - | -
            BLOCKED, was LEFT | - | ends | - | ends | ends | ends | ends
            BLOCKED, was MEMBER | - | - | - | - | - | - | -
            GOING_ON, was LEFT | - | ends | - | ends | ends | ends | ends
            GOING_ON, was MEMBER | - | - | - | - | - | - | -
            OVER, was LEFT | - | ends | ends | ends | ends | ends | ends
            OVER, was MEMBER | - | ends | ends | ends | ends | ends | ends
            CANCELLED, was LEFT | - | ends | ends | ends | ends | ends | ends
            CANCELLED, was MEMBER | - | ends | ends | ends | ends | ends | ends
        """
        const val NOTICE_COLUMNS =
            "leave | no window | opening | live, blocked | live, goes on | member | left | removed"
        const val NOTICE_TABLE = """
            leave | no window | opening | live, blocked | live, goes on | member | left | removed
            blocked | cancel, grey | cancel, grey | cancel | cancel, grey | cancel, grey | - | -
            blocked, then a details read | cancel, grey | cancel, grey | cancel | cancel, grey | cancel, grey | - | -
            blocked, then a cancel that failed | cancel, grey | cancel, grey | cancel | cancel, grey | cancel, grey | - | -
            goes on | - | - | - | - | - | - | -
            goes on, then a details read | - | - | - | - | - | - | -
            over, members unread | refresh | cancel, grey | cancel | cancel, grey | refresh | - | -
            over, members read | - | - | - | - | - | - | -
            cancelled, members unread | refresh | refresh | refresh | refresh | refresh | refresh | refresh
            cancelled, answer lost, members read | - | - | - | - | - | - | -
            removed from the group | - | - | - | - | - | - | -
        """
    }
}
