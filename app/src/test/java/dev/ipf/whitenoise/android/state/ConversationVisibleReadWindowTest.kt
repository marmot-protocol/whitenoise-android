package dev.ipf.whitenoise.android.state

import android.os.Looper
import androidx.compose.material3.Text
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ConversationAnchorKindFfi
import dev.ipf.marmotkit.ConversationAnchorOutcomeFfi
import dev.ipf.marmotkit.ConversationWindowRevisionFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.ui.conversation.observeConversationVisibleReads
import dev.ipf.whitenoise.android.ui.conversation.prepareNewestEdgeForSend
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Visible reads against MDK's conversation window: a window that follows the latest must stay following while the
 * reader sits on its newest message, and a parked one returns to the latest only from the window the reader saw
 * (#4805).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ConversationVisibleReadWindowTest {
    @get:Rule val composeRule = createComposeRule()

    /**
     * A window MDK reports following the latest already keeps its newest message in view, so reporting that message
     * leaves the window alone: anchoring it there would park the window and hold back every later row, including the
     * reader's own sends. A message below the newest is still reported.
     */
    @Test
    fun theNewestMessageOfAWindowFollowingTheLatestIsNotAnchored() =
        withWindow(ConversationAnchorKindFfi.LATEST) { _, controller, subscription ->
            assertTrue(report(controller, MESSAGE_B, subscription))
            assertEquals(emptyList<String>(), subscription.anchorReports)
            assertTrue(report(controller, MESSAGE_A, subscription))
            assertEquals(listOf(MESSAGE_A), subscription.anchorReports)
        }

    /**
     * Through the production read observer: the reader sees B as the newest row, C arrives while B's read is still
     * being recorded, and the window still follows the latest, so the late report of B must not anchor and park it.
     */
    @Test
    fun aReadHeldWhileANewerRowArrivesLeavesAFollowingWindowAlone() {
        val readStarted = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val readReturned = AtomicInteger()
        withWindow(
            ConversationAnchorKindFfi.LATEST,
            onRead = {
                readStarted.countDown()
                check(releaseRead.await(LATCH_SECONDS, TimeUnit.SECONDS))
                readReturned.incrementAndGet()
            },
        ) { state, controller, subscription ->
            try {
                observe(state, controller)
                awaitCondition { readStarted.count == 0L }
                val newer = page(MESSAGE_A, MESSAGE_B, MESSAGE_C)
                subscription.installedWindow =
                    InstalledConversationWindow(newer, frame(ConversationAnchorKindFfi.LATEST))
                subscription.emitWindow(newer)
                awaitCondition { controller.retainsTimelineRecord(MESSAGE_C) }
            } finally {
                releaseRead.countDown()
            }
            // The report follows the read on the main thread, so give it a settled stretch after the read returns.
            var settledPolls = 0
            awaitCondition {
                if (readReturned.get() > 0 && !controller.timelineSubscriptionActiveCallMutex.isLocked) settledPolls++
                settledPolls >= SETTLED_POLLS
            }
            assertEquals(emptyList<String>(), subscription.anchorReports)
        }
    }

    /**
     * The transcript never shows an edit, so a following window whose last raw row is an edit of the newest shown
     * message still keeps that message in view: reading it through the production observer must not anchor the window.
     */
    @Test
    fun readingTheNewestShownRowIgnoresATrailingEdit() {
        val reads = AtomicInteger()
        withWindow(
            ConversationAnchorKindFfi.LATEST,
            trailing = listOf(timelineRecord(EDIT_ID, timelineAt = 3uL).copy(kind = MESSAGE_EDIT_EVENT_KIND)),
            onRead = { reads.incrementAndGet() },
        ) { state, controller, subscription ->
            check(controller.timeline.any { it.record.messageIdHex == EDIT_ID }) { "the edit must be a retained row" }
            observe(state, controller)
            var settledPolls = 0
            awaitCondition {
                if (reads.get() > 0 && !controller.timelineSubscriptionActiveCallMutex.isLocked) settledPolls++
                settledPolls >= SETTLED_POLLS
            }
            assertEquals(emptyList<String>(), subscription.anchorReports)
        }
    }

    @Test
    fun readingTheNewestShownRowIgnoresAPendingLocalHide() {
        val reads = AtomicInteger()
        withWindow(
            ConversationAnchorKindFfi.LATEST,
            trailing = listOf(timelineRecord(MESSAGE_C, timelineAt = 3uL)),
            onRead = { reads.incrementAndGet() },
        ) { state, controller, subscription ->
            check(controller.retainsTimelineRecord(MESSAGE_C)) { "the hidden row must be retained by MDK" }
            controller.batchDeletePresentation.pendingLocalHideIds.value = setOf(MESSAGE_C)
            observe(state, controller)
            var settledPolls = 0
            awaitCondition {
                if (reads.get() > 0 && !controller.timelineSubscriptionActiveCallMutex.isLocked) settledPolls++
                settledPolls >= SETTLED_POLLS
            }
            assertEquals(emptyList<String>(), subscription.anchorReports)
        }
    }

    /**
     * A read that failed is tried again once the conversation is visible again, even though the reader still sees
     * the same row: hiding and showing the conversation is what retries it.
     */
    @Test
    fun aFailedReadRetriesWhenTheConversationIsVisibleAgain() {
        val reads = AtomicInteger()
        withWindow(
            ConversationAnchorKindFfi.LATEST,
            onRead = { check(reads.incrementAndGet() > 1) { "first read rejected" } },
        ) { state, controller, _ ->
            observe(state, controller)
            awaitCondition { reads.get() == 1 }
            composeRule.runOnIdle { state.setAppInForeground(false) }
            composeRule.waitForIdle()
            composeRule.runOnIdle { state.setAppInForeground(true, dismissRetainedVisibleConversation = false) }
            awaitCondition { reads.get() == 2 }
        }
    }

    /**
     * A return asked for the parked window the reader saw must not replace a newer window, such as a jump the screen
     * has not shown yet; only the window it was asked for returns to the latest.
     */
    @Test
    fun aParkedWindowReturnsOnlyFromTheRevisionTheReaderSaw() =
        withWindow(ConversationAnchorKindFfi.FIRST_UNREAD) { _, controller, subscription ->
            val parked = checkNotNull(subscription.installedWindow)
            val seen = parked.frame.revision
            subscription.latestReplies += parked.copy(frame = frame(ConversationAnchorKindFfi.LATEST))
            assertFalse(offMain { controller.returnParkedWindowToLatest(seen.copy(sequence = seen.sequence - 1uL)) })
            assertEquals(0, subscription.returnToLatestCallCount)
            assertFalse(offMain { controller.returnParkedWindowToLatest(seen) { false } })
            assertEquals("a reader who left the newest keeps it parked", 0, subscription.returnToLatestCallCount)
            assertTrue(offMain { controller.returnParkedWindowToLatest(seen) })
            assertEquals(1, subscription.returnToLatestCallCount)
            assertTrue(controller.window.followsLatest)
        }

    /** Automatic parked returns stay single-attempt on NOT_READY so they do not hold the guard across retries. */
    @Test
    fun aParkedWindowReturnDoesNotRetryTransientNotReadyUnderTheGuard() =
        withWindow(ConversationAnchorKindFfi.FIRST_UNREAD) { _, controller, subscription ->
            val parked = checkNotNull(subscription.installedWindow)
            val seen = parked.frame.revision
            val latestWindow = parked.copy(frame = frame(ConversationAnchorKindFfi.LATEST))
            subscription.latestOutcomes +=
                TimelinePageOutcome.Unchanged(ConversationWindowUnchangedReason.NOT_READY, parked.page)
            subscription.latestOutcomes += TimelinePageOutcome.Advanced(latestWindow.page)
            subscription.latestReplies += latestWindow

            assertFalse(offMain { controller.returnParkedWindowToLatest(seen) })
            assertEquals(1, subscription.returnToLatestCallCount)
            assertFalse(controller.window.followsLatest)
        }

    /**
     * A park that waited for the window's lock must not act on a newer window, such as one a Jump to newest installed
     * meanwhile, nor once the reader has left history; only the following window it was asked for parks.
     */
    @Test
    fun aParkActsOnlyOnTheFollowingWindowItWasAskedFor() =
        withWindow(ConversationAnchorKindFfi.LATEST) { _, controller, subscription ->
            val seen = checkNotNull(subscription.installedWindow).frame.revision
            val older = seen.copy(sequence = seen.sequence - 1uL)
            assertFalse(offMain { controller.parkFollowingWindowAt(MESSAGE_A, older) { true } })
            assertFalse(offMain { controller.parkFollowingWindowAt(MESSAGE_A, seen) { false } })
            assertEquals(emptyList<String>(), subscription.anchorReports)
            assertTrue(offMain { controller.parkFollowingWindowAt(MESSAGE_A, seen) { true } })
            assertEquals(listOf(MESSAGE_A), subscription.anchorReports)
        }

    /**
     * A row kept on screen from earlier paging can lie older than MDK's window, which cannot anchor on it; the window
     * then parks at its own oldest row, so arrivals stop sliding it toward the reader's row.
     */
    @Test
    fun aParkFromARowOlderThanTheWindowAnchorsItsOldestRow() =
        withWindow(ConversationAnchorKindFfi.LATEST) { _, controller, subscription ->
            val seen = checkNotNull(subscription.installedWindow).frame.revision
            val olderThanWindow = "d0".repeat(32)
            assertTrue(offMain { controller.parkFollowingWindowAt(olderThanWindow, seen) { true } })
            assertEquals(listOf(MESSAGE_A), subscription.anchorReports)
        }

    /**
     * A return to the latest, as Jump to newest asks, waits for a park already inside its anchor command rather than
     * moving the window underneath it, so the reader's return is the last word and the window ends up following.
     */
    @Test
    fun aReturnToTheLatestWaitsForAParkInFlight() =
        withWindow(ConversationAnchorKindFfi.LATEST) { _, controller, subscription ->
            val installed = checkNotNull(subscription.installedWindow)
            val anchorStarted = CompletableDeferred<Unit>()
            val releaseAnchor = CompletableDeferred<Unit>()
            subscription.beforeAnchorReply = {
                anchorStarted.complete(Unit)
                releaseAnchor.await()
            }
            subscription.latestReplies += installed.copy(frame = frame(ConversationAnchorKindFfi.LATEST))
            val scope = CoroutineScope(Dispatchers.Default)
            val park = scope.async { controller.parkFollowingWindowAt(MESSAGE_A, installed.frame.revision) { true } }
            awaitCondition { anchorStarted.isCompleted }
            val returned = scope.async { controller.returnToLatestWindow() }
            repeat(SETTLED_POLLS) { awaitCondition { true } }
            assertEquals("the return must wait for the park in flight", 0, subscription.returnToLatestCallCount)
            releaseAnchor.complete(Unit)
            awaitCondition { park.isCompleted && returned.isCompleted }
            assertEquals(
                listOf("setVisibleAnchor", "returnToLatest"),
                subscription.lifecycleEventOrder.filter { it == "setVisibleAnchor" || it == "returnToLatest" },
            )
            assertTrue(controller.window.followsLatest)
        }

    /**
     * A return that captured the timeline handle, then waited behind its teardown, must not call into the closed
     * handle: teardown closes it under the same guard, so the shared return step checks ownership once it holds the
     * guard. The handle is retired first, so the check is exercised without depending on which waiter queues first.
     */
    @Test
    fun aReturnQueuedBehindTeardownNeverCallsTheClosedHandle() =
        withWindow(ConversationAnchorKindFfi.LATEST, spare = true) { _, controller, subscription ->
            subscription.endWindows()
            awaitCondition { subscription.closeCallCount == 1 && controller.timelineSubscription !== subscription }
            val guard = controller.timelineSubscriptionActiveCallMutex
            val returned = offMain { guard.withLock { controller.returnToLatestOn(subscription) } }
            assertFalse(returned)
            assertEquals("the closed handle must not be asked to return", 0, subscription.returnToLatestCallCount)
        }

    /**
     * A send prepared while a park is still in flight waits for it, then returns the window the park left behind, so
     * the send is never held back by a window that parked underneath its reveal.
     */
    @Test
    fun aSendWaitsForAParkInFlightThenReturnsTheWindow() =
        withWindow(ConversationAnchorKindFfi.LATEST) { _, controller, subscription ->
            val opened = checkNotNull(subscription.installedWindow)
            val (anchorStarted, releaseAnchor) =
                holdAnchor(subscription) {
                    subscription.installedWindow = opened.copy(frame = frame(ConversationAnchorKindFfi.RETAINED, 2uL))
                }
            subscription.latestReplies += opened.copy(frame = frame(ConversationAnchorKindFfi.LATEST, 3uL))
            val scope = CoroutineScope(Dispatchers.Default)
            val park = scope.async { controller.parkFollowingWindowAt(MESSAGE_A, opened.frame.revision) { true } }
            awaitCondition { anchorStarted.isCompleted }
            val prepared = scope.async { controller.ensureWindowFollowsLatest() }
            repeat(SETTLED_POLLS) { awaitCondition { true } }
            assertFalse("the send must wait for the park in flight", prepared.isCompleted)
            releaseAnchor.complete(Unit)
            awaitCondition { park.isCompleted && prepared.isCompleted }
            assertTrue(runBlocking { prepared.await() })
            assertEquals(1, subscription.returnToLatestCallCount)
            assertTrue(controller.window.followsLatest)
        }

    /** A parked window whose return MDK does not answer is not ready for a send's reveal. */
    @Test
    fun aSendWhoseReturnFailsIsNotPrepared() =
        withWindow(ConversationAnchorKindFfi.FIRST_UNREAD) { _, controller, subscription ->
            assertFalse(offMain { controller.ensureWindowFollowsLatest() })
            assertEquals(1, subscription.returnToLatestCallCount)
            assertFalse(controller.window.followsLatest)
        }

    /**
     * Through the send reveal's own preparation: a parked window whose first return MDK does not answer still
     * reaches the latest through the bounded recovery that follows, instead of the reveal giving up, and is ready only
     * once the window follows the latest.
     */
    @Test
    fun aSendRecoversAfterAReturnMdkDidNotAnswer() =
        withWindow(ConversationAnchorKindFfi.FIRST_UNREAD) { _, controller, subscription ->
            val parked = checkNotNull(subscription.installedWindow)
            subscription.latestReplies += null
            subscription.latestReplies += parked.copy(frame = frame(ConversationAnchorKindFfi.LATEST, 2uL))
            assertTrue(offMain { controller.prepareNewestEdgeForSend() })
            assertEquals(2, subscription.returnToLatestCallCount)
            assertTrue(controller.window.followsLatest)
        }

    /**
     * Holds [subscription]'s next anchor command until the returned release completes, running [onAnchor] first, as
     * MDK installs the anchored window before it answers. Returns the started signal and the release.
     */
    private fun holdAnchor(
        subscription: ScriptedConversationTimelineSubscription,
        onAnchor: () -> Unit = {},
    ): Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>> {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        subscription.beforeAnchorReply = {
            started.complete(Unit)
            release.await()
            onAnchor()
        }
        return started to release
    }

    /** Reports [messageId] off the main thread, which its page apply needs, and returns the report's result. */
    private fun report(
        controller: ConversationController,
        messageId: String,
        subscription: ScriptedConversationTimelineSubscription,
    ): Boolean = offMain { controller.reportVisibleMessage(messageId, subscription) }

    /** Runs [block] off the main thread while idling the looper its main-thread commit needs. */
    private fun offMain(block: suspend () -> Boolean): Boolean {
        val reply = CoroutineScope(Dispatchers.Default).async { block() }
        awaitCondition { reply.isCompleted }
        return runBlocking { reply.await() }
    }

    /**
     * Runs [check] on a live controller over rows A and B whose installed window reports [kind]. [onRead] runs inside
     * each native mark-read before it answers; [spare] scripts a second subscription for a reopen, and [trailing]
     * rows follow B in the opening window.
     */
    private fun withWindow(
        kind: ConversationAnchorKindFfi,
        spare: Boolean = false,
        trailing: List<TimelineMessageRecordFfi> = emptyList(),
        onRead: () -> Unit = {},
        check: (WhiteNoiseAppState, ConversationController, ScriptedConversationTimelineSubscription) -> Unit,
    ) {
        val row = reminderRow()
        val fixture =
            NotificationBootstrapTestFixture(
                context = ApplicationProvider.getApplicationContext(),
                accounts = listOf(account()),
                chatListRows = listOf(row),
                chatGroups = listOf(conversationTimelineTestGroup()),
                emitStartupNotification = false,
                onMarkTimelineMessageRead = {
                    onRead()
                    row.copy(manuallyMarkedUnread = false, hasUnread = false)
                },
            )
        runBlocking { fixture.bootstrap() }
        val state = fixture.appState
        val opening = page(MESSAGE_A, MESSAGE_B).let { it.copy(messages = it.messages + trailing) }
        val subscription = ScriptedConversationTimelineSubscription(opening, anchorPage = opening)
        subscription.installedWindow = InstalledConversationWindow(opening, frame(kind))
        // A spare subscription answers the reopen that follows a torn-down stream.
        val scripts = listOfNotNull(subscription, ScriptedConversationTimelineSubscription(opening).takeIf { spare })
        state.liveSubscriptionOverrides.conversation =
            ScriptedConversationLiveSubscriptions(scripts, conversationTimelineTestGroup()).subscriptions
        val controller = controller(state, row)
        try {
            awaitCondition {
                controller.window.readySubscription === subscription && controller.retainsTimelineRecord(MESSAGE_B)
            }
            check(state, controller, subscription)
        } finally {
            if (observed) {
                composeRule.runOnIdle { observing = false }
                composeRule.waitForIdle()
            } else {
                // Without content the rule's idle waits first wait seconds for a Compose root; idle Android directly.
                shadowOf(Looper.getMainLooper()).idle()
            }
            controller.onCleared()
            fixture.close()
        }
    }

    private var observing = true

    /** Whether [observe] set content, so teardown has a Compose root to wait on. */
    private var observed = false

    /** Mounts the production read observer, settled on B, and gives the conversation visible foreground ownership. */
    private fun observe(
        state: WhiteNoiseAppState,
        controller: ConversationController,
    ) {
        observed = true
        composeRule.setContent {
            Text("Read observer")
            if (observing) observeConversationVisibleReads(state, controller, ResumedOwner()) { MESSAGE_B }
        }
        composeRule.runOnIdle {
            state.setAppInForeground(true, dismissRetainedVisibleConversation = false)
            state.setActiveConversationFromUi(ConversationTimelineTestIds.ACCOUNT_REF, controller.group.groupIdHex)
            Snapshot.sendApplyNotifications()
        }
    }

    /** Waits for [condition] while advancing the paused Android handler that batches window delivery. */
    private fun awaitCondition(condition: () -> Boolean) {
        composeRule.waitUntil(timeoutMillis = 5_000) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            Snapshot.sendApplyNotifications()
            condition()
        }
    }

    /** A controller bound to the fixture account, so reads use its real opened timeline. */
    private fun controller(
        state: WhiteNoiseAppState,
        row: ChatListRowFfi,
    ) = ConversationController(
        appState = state,
        initialGroup = conversationTimelineTestGroup(),
        initialMemberSnapshot = conversationTimelineMemberSnapshot(),
        initialChatListRow = row,
        accountRefOverride = ConversationTimelineTestIds.ACCOUNT_REF,
        groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
        startOnConstruction = true,
    )

    /** A lifecycle owner held in the resumed state. */
    private class ResumedOwner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
    }

    private companion object {
        val MESSAGE_A = ConversationTimelineTestIds.MESSAGE_A
        val MESSAGE_B = ConversationTimelineTestIds.MESSAGE_B
        val MESSAGE_C = "d3".repeat(32)
        val EDIT_ID = "e9".repeat(32)
        const val LATCH_SECONDS = 15L
        const val SETTLED_POLLS = 30

        /** Rows [ids] in timeline order. */
        fun page(vararg ids: String): TimelinePageFfi {
            val rows = ids.mapIndexed { index, id -> timelineRecord(id, timelineAt = (index + 1).toULong()) }
            return timelinePage(*rows.toTypedArray())
        }

        /** A window sidecar at revision [sequence] whose MDK anchor outcome is [kind]. */
        fun frame(
            kind: ConversationAnchorKindFfi,
            sequence: ULong = 1uL,
        ) = MarmotWindowTestFakes.conversationFrame("Window").copy(
            revision = ConversationWindowRevisionFfi("test", sequence),
            anchor = ConversationAnchorOutcomeFfi(kind, 1u),
        )

        /** The unread reminder row the fixture serves; its read clears the manual flag. */
        fun reminderRow(): ChatListRowFfi =
            notificationChatListRow().copy(
                lastReadMessageIdHex = MESSAGE_B,
                manuallyMarkedUnread = true,
                hasUnread = true,
                unreadCount = 0uL,
            )

        /** The fixture's running local account. */
        fun account() =
            StateRecords.accountSummary(
                label = ConversationTimelineTestIds.ACCOUNT_REF,
                accountIdHex = ConversationTimelineTestIds.ACCOUNT_ID,
            )
    }
}
