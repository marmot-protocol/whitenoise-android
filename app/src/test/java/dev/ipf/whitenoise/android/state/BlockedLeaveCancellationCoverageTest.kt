package dev.ipf.whitenoise.android.state

import android.os.Looper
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

    /** Opens the conversation the way the app does and waits for its first window. */
    private fun openChat(engine: BlockedLeaveEngine): ConversationController {
        val controller =
            ConversationController(
                appState = conversationTimelineTestAppState(engine.subscriptions, marmotRuntime = engine.runtime),
                initialGroup = engine.group(),
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                groupRosterReader = { _, _ -> engine.roster() },
                groupSnapshotReader = { _, _ -> engine.details() },
                startOnConstruction = true,
            )
        controllers += controller
        awaitConversationCondition { !controller.isLoading && controller.window.frame != null }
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
    }
}
