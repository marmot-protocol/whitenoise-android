package dev.ipf.whitenoise.android.state

import android.os.Looper
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ConversationWindowRevisionFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.state.TimelinePageOutcome.Advanced
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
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

/** #4718: post-accept reload shows a replacement window that was still mid-preparation when Join began. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class PostAcceptWindowDeliveryTest {
    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val first = timelineRecord(messageId = ConversationTimelineTestIds.MESSAGE_A, timelineAt = 1uL)

    @After
    fun tearDown() {
        main.cancel()
    }

    @Test
    fun joinShowsTheFirstMessageWhoseWindowWasStillBeingApplied() =
        withHeldReplacement(
            pendingInvite(),
            { _, _ -> pendingInvite().copy(pendingConfirmation = false) },
        ) { controller, prep ->
            val accepted = main.async { controller.acceptInvite(notify = false) }
            awaitConversationCondition { accepted.isCompleted }
            assertTrue("Join must succeed", accepted.getCompletedValue())
            settles { prep.heldCount >= 2 }
            prep.release()
            assertFirstMessageShownOnce(controller)
        }

    @Test
    fun reloadShowsTheInstalledWindowWithoutANativeRead() =
        withHeldReplacement(conversationTimelineTestGroup()) { controller, prep ->
            val account = ConversationTimelineTestIds.ACCOUNT_REF
            val reload = main.async { runCatching { controller.refreshCurrentTimeline(account) } }
            settles { reload.isCompleted || prep.heldCount >= 2 }
            prep.release()
            awaitConversationCondition { reload.isCompleted }
            assertTrue("the reload must not depend on a native read", reload.getCompletedValue().isSuccess)
            assertFirstMessageShownOnce(controller)
        }

    private fun withHeldReplacement(
        group: AppGroupRecordFfi,
        accept: InviteAcceptor = { _, _ -> error("this case does not join") },
        block: (ConversationController, HoldableDispatcher) -> Unit,
    ) {
        val preparation = HoldableDispatcher()
        val handle = GrowingWindowHandle()
        val controller = controller(handle, preparation, group, accept)
        try {
            awaitConversationCondition { handle.nextWindowCalls >= 1 && !controller.isLoading }
            assertEquals(emptyList<String>(), timelineMessageIds(controller))
            preparation.hold()
            handle.replace(timelinePage(first))
            awaitConversationCondition {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
                preparation.heldCount >= 1
            }
            block(controller, preparation)
        } finally {
            preparation.release()
            controller.onCleared()
        }
    }

    private fun assertFirstMessageShownOnce(controller: ConversationController) {
        val shown = settles { timelineMessageIds(controller) == listOf(first.messageIdHex) }
        assertTrue(
            "the first message must show without another message arriving, got ${timelineMessageIds(controller)}",
            shown,
        )
    }

    private fun settles(condition: () -> Boolean): Boolean =
        runCatching {
            awaitConversationCondition(timeoutMs = SETTLE_TIMEOUT_MS) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
                condition()
            }
        }.isSuccess

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> Deferred<T>.getCompletedValue(): T = getCompleted()

    private fun controller(
        handle: ConversationTimelineSubscriptionHandle,
        preparation: CoroutineDispatcher,
        group: AppGroupRecordFfi,
        accept: InviteAcceptor,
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

    private fun pendingInvite(): AppGroupRecordFfi =
        conversationTimelineTestGroup().copy(
            pendingConfirmation = true,
            welcomerAccountIdHex = ConversationTimelineTestIds.SENDER_ID,
            viaWelcomeMessageIdHex = "welcome",
        )

    private class HoldableDispatcher : CoroutineDispatcher() {
        private val held = ConcurrentLinkedQueue<Runnable>()

        @Volatile
        private var holding = false
        val heldCount: Int get() = held.size

        fun hold() {
            holding = true
        }

        fun release() {
            holding = false
            while (true) {
                held.poll()?.run() ?: return
            }
        }

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            if (holding) held += block else Dispatchers.Default.dispatch(context, block)
        }
    }

    private class GrowingWindowHandle : ConversationTimelineSubscriptionHandle {
        private val replacements = Channel<TimelinePageFfi>(Channel.UNLIMITED)
        private var sequence = 1uL

        @Volatile
        private var installed = InstalledConversationWindow(emptyTimelinePage(), frame(sequence))

        @Volatile
        var nextWindowCalls = 0
            private set

        fun replace(page: TimelinePageFfi) {
            sequence += 1uL
            installed = InstalledConversationWindow(page, frame(sequence))
            check(replacements.trySend(page).isSuccess) { "replacement stream is closed" }
        }

        override fun snapshot(): TimelinePageFfi = installed.page

        override suspend fun nextWindow(): TimelinePageFfi? {
            nextWindowCalls += 1
            return replacements.receiveCatching().getOrNull()
        }

        override suspend fun paginateBackwards(count: UInt): TimelinePageOutcome = Advanced(installed.page)

        override suspend fun paginateForwards(count: UInt): TimelinePageOutcome = Advanced(installed.page)

        override fun latestInstalledWindow(): InstalledConversationWindow = installed

        override fun close() {
            replacements.close()
        }

        private fun frame(sequence: ULong): ConversationWindowFrame =
            MarmotWindowTestFakes.conversationFrame("Timeline group").copy(
                revision = ConversationWindowRevisionFfi("test", sequence),
            )
    }

    private companion object {
        const val SETTLE_TIMEOUT_MS = 3_000L
    }
}
