package dev.ipf.whitenoise.android.state

import android.os.Looper
import dev.ipf.marmotkit.ConversationCapabilitiesFfi
import dev.ipf.marmotkit.ConversationParticipationFfi.ACTIVE
import dev.ipf.marmotkit.ConversationParticipationFfi.LEAVING
import dev.ipf.marmotkit.ConversationParticipationFfi.LEFT
import dev.ipf.marmotkit.ConversationParticipationFfi.REMOVED
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    /** While the leave is outstanding, only a return from LEFT proves that the account stayed. */
    @Test
    fun memberReadEndsAnOutstandingLeaveOnlyAfterAReturn() {
        for (leave in listOf(BlockedLeave.BLOCKED, BlockedLeave.GOING_ON)) {
            assertTrue(leave.endsWithMemberRead(participation = null, previous = SelfMembershipFfi.LEFT))
            assertTrue(leave.endsWithMemberRead(participation = ACTIVE, previous = SelfMembershipFfi.LEFT))
            assertFalse(leave.endsWithMemberRead(participation = LEAVING, previous = SelfMembershipFfi.LEFT))
            assertFalse(leave.endsWithMemberRead(participation = ACTIVE, previous = SelfMembershipFfi.MEMBER))
            assertFalse(leave.endsWithMemberRead(participation = null, previous = SelfMembershipFfi.MEMBER))
        }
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
            "goes on" to { controller, engine ->
                controller.applyGroupStateForTest(engine.group().copy(leaveBlocked = false))
            },
            "goes on, then a details read" to { controller, engine ->
                controller.applyGroupStateForTest(engine.group().copy(leaveBlocked = false))
                assertTrue(controller.refreshManagementState())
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
        const val NOTICE_COLUMNS =
            "leave | no window | opening | live, blocked | live, goes on | member | left | removed"
        const val NOTICE_TABLE = """
            leave | no window | opening | live, blocked | live, goes on | member | left | removed
            blocked | cancel, grey | cancel, grey | cancel | cancel, grey | cancel, grey | - | -
            blocked, then a details read | cancel, grey | cancel, grey | cancel | cancel, grey | cancel, grey | - | -
            goes on | - | - | cancel | - | - | - | -
            goes on, then a details read | - | - | cancel | - | - | - | -
            over, members unread | refresh | cancel, grey | cancel | cancel, grey | refresh | - | -
            over, members read | - | - | - | - | - | - | -
            cancelled, members unread | refresh | refresh | refresh | refresh | refresh | refresh | refresh
            removed from the group | - | - | - | - | - | - | -
        """
    }
}
