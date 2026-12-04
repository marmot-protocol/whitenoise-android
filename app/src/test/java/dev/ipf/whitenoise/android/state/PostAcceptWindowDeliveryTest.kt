package dev.ipf.whitenoise.android.state

import android.os.Looper
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ConversationWindowRevisionFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.state.TimelinePageOutcome.Advanced
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext

/**
 * The inviter's first message reaches an open conversation as a window replacement, usually within moments of
 * Join. Join also reloads the whole window. A replacement that is still being prepared when that reload starts
 * must be shown by the reload itself: the reload has made the replacement's own apply stale, and no later window
 * arrives until someone sends another message (#4718).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class PostAcceptWindowDeliveryTest {
    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val first = timelineRecord(messageId = ConversationTimelineTestIds.MESSAGE_A, timelineAt = 1uL)

    /** Stops the coroutines this class started on the main looper. */
    @After
    fun tearDown() {
        main.cancel()
    }

    /** Joining shows a message whose window was mid-apply when the post-accept reload began. */
    @Test
    fun joinShowsTheFirstMessageWhoseWindowWasStillBeingApplied() {
        val preparation = HoldableDispatcher()
        val handle = GrowingWindowHandle()
        val pending = pendingInvite()
        val controller = controller(handle, preparation, pending) { _, _ -> pending.copy(pendingConfirmation = false) }
        try {
            awaitOpened(controller, handle)
            holdReplacementInPreparation(handle, preparation)

            val accepted = main.async { controller.acceptInvite(notify = false) }
            awaitConversationCondition { accepted.isCompleted }
            assertTrue("Join must succeed", accepted.getCompletedValue())
            // The reload re-applies the installed window, so it reaches preparation itself instead of a native read.
            settles { preparation.heldCount >= 2 }
            preparation.release()

            assertFirstMessageShownOnce(controller)
        } finally {
            preparation.release()
            controller.onCleared()
        }
    }

    /** A whole-window reload with a window installed shows that window even though no native read can answer. */
    @Test
    fun reloadShowsTheInstalledWindowWithoutANativeRead() {
        val preparation = HoldableDispatcher()
        val handle = GrowingWindowHandle()
        val controller = controller(handle, preparation, conversationTimelineTestGroup())
        try {
            awaitOpened(controller, handle)
            holdReplacementInPreparation(handle, preparation)

            // This fixture has no native runtime: a reload that waited on a native page would fail and apply nothing.
            val account = ConversationTimelineTestIds.ACCOUNT_REF
            val reload = main.async { runCatching { controller.refreshCurrentTimeline(account) } }
            settles { reload.isCompleted || preparation.heldCount >= 2 }
            preparation.release()
            awaitConversationCondition { reload.isCompleted }

            assertTrue("the reload must not depend on a native read", reload.getCompletedValue().isSuccess)
            assertFirstMessageShownOnce(controller)
        } finally {
            preparation.release()
            controller.onCleared()
        }
    }

    /** Waits until the opening snapshot is applied and the pump is waiting for the first replacement. */
    private fun awaitOpened(
        controller: ConversationController,
        handle: GrowingWindowHandle,
    ) {
        awaitConversationCondition { handle.nextWindowCalls >= 1 && !controller.isLoading }
        assertEquals(emptyList<String>(), timelineMessageIds(controller))
    }

    /** Delivers the window that carries the first message and parks its apply in the preparation step. */
    private fun holdReplacementInPreparation(
        handle: GrowingWindowHandle,
        preparation: HoldableDispatcher,
    ) {
        preparation.hold()
        handle.replace(timelinePage(first))
        // The pump's batch drain is a short main-looper timeout, so the paused looper is nudged forward.
        awaitConversationCondition {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            preparation.heldCount >= 1
        }
    }

    /** The message is on screen exactly once, with no further window delivered. */
    private fun assertFirstMessageShownOnce(controller: ConversationController) {
        val shown = settles { timelineMessageIds(controller) == listOf(first.messageIdHex) }
        assertTrue(
            "the first message must show without another message arriving, got ${timelineMessageIds(controller)}",
            shown,
        )
    }

    /** Pumps the main looper until [condition] holds, and reports whether it did within the deadline. */
    private fun settles(condition: () -> Boolean): Boolean =
        runCatching {
            awaitConversationCondition(timeoutMs = SETTLE_TIMEOUT_MS) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
                condition()
            }
        }.isSuccess

    /** The value of a completed main-looper job. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> kotlinx.coroutines.Deferred<T>.getCompletedValue(): T = getCompleted()

    /** A started controller on [handle] whose window preparation runs on [preparation]. */
    private fun controller(
        handle: ConversationTimelineSubscriptionHandle,
        preparation: CoroutineDispatcher,
        group: AppGroupRecordFfi,
        accept: InviteAcceptor = { _, _ -> error("this case does not join") },
    ): ConversationController {
        val subscriptions =
            ConversationLiveSubscriptions(
                openTimeline = { _, _, _ -> handle },
                openGroupState = { _, _ -> ScriptedConversationGroupStateSubscription(group) },
            )
        return ConversationController(
            appState = conversationTimelineTestAppState(subscriptions),
            initialGroup = group,
            initialMemberSnapshot = conversationTimelineMemberSnapshot(),
            groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
            startOnConstruction = true,
            inviteAcceptor = accept,
            windowPreparationDispatcher = preparation,
        )
    }

    /** The fixture group as an invitation the viewer has not answered yet. */
    private fun pendingInvite(): AppGroupRecordFfi =
        conversationTimelineTestGroup().copy(
            pendingConfirmation = true,
            welcomerAccountIdHex = ConversationTimelineTestIds.SENDER_ID,
            viaWelcomeMessageIdHex = "welcome",
        )

    /** Runs window preparation on the default pool until [hold], then parks each dispatch until [release]. */
    private class HoldableDispatcher : CoroutineDispatcher() {
        private val held = ConcurrentLinkedQueue<Runnable>()

        @Volatile
        private var holding = false

        /** How many preparations are parked. */
        val heldCount: Int get() = held.size

        /** Parks every later dispatch. */
        fun hold() {
            holding = true
        }

        /** Runs the parked preparations and stops parking. */
        fun release() {
            holding = false
            while (true) {
                held.poll()?.run() ?: return
            }
        }

        /** Parks [block] while holding, otherwise runs it where production does. */
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            if (holding) held += block else Dispatchers.Default.dispatch(context, block)
        }
    }

    /**
     * A window seam that opens empty and installs each replacement before streaming it, the order MDK's window
     * handle keeps: the newest replacement is already installed when the pump receives its page.
     */
    private class GrowingWindowHandle : ConversationTimelineSubscriptionHandle {
        private val replacements = Channel<TimelinePageFfi>(Channel.UNLIMITED)
        private var sequence = 1uL

        @Volatile
        private var installed = InstalledConversationWindow(emptyTimelinePage(), frame(sequence))

        /** How many times the pump asked for a replacement. */
        @Volatile
        var nextWindowCalls = 0
            private set

        /** Installs [page] as the newest replacement and streams it to the controller's pump. */
        fun replace(page: TimelinePageFfi) {
            sequence += 1uL
            installed = InstalledConversationWindow(page, frame(sequence))
            check(replacements.trySend(page).isSuccess) { "replacement stream is closed" }
        }

        /** The installed page doubles as the opening snapshot. */
        override fun snapshot(): TimelinePageFfi = installed.page

        /** Delivers the next replacement, or ends the stream once the seam is closed. */
        override suspend fun nextWindow(): TimelinePageFfi? {
            nextWindowCalls += 1
            return replacements.receiveCatching().getOrNull()
        }

        /** Paging leaves the installed window where it is. */
        override suspend fun paginateBackwards(count: UInt): TimelinePageOutcome = Advanced(installed.page)

        /** Paging leaves the installed window where it is. */
        override suspend fun paginateForwards(count: UInt): TimelinePageOutcome = Advanced(installed.page)

        /** The newest replacement installed by [replace]. */
        override fun latestInstalledWindow(): InstalledConversationWindow = installed

        /** Ends the stream so the pump finishes. */
        override fun close() {
            replacements.close()
        }

        /** A sidecar at [sequence] with no per-message references. */
        private fun frame(sequence: ULong): ConversationWindowFrame =
            MarmotWindowTestFakes.conversationFrame("Timeline group").copy(
                revision = ConversationWindowRevisionFfi("test", sequence),
            )
    }

    private companion object {
        const val SETTLE_TIMEOUT_MS = 3_000L
    }
}
