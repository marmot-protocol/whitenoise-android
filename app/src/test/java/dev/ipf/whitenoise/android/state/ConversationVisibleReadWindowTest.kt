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

/** Visible reads against MDK's conversation window: following-latest stays following (#4805). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ConversationVisibleReadWindowTest {
    @get:Rule val composeRule = createComposeRule()
    private var observing = true
    private var observed = false

    @Test
    fun theNewestMessageOfAWindowFollowingTheLatestIsNotAnchored() =
        withWindow(ConversationAnchorKindFfi.LATEST) { _, controller, subscription ->
            assertTrue(report(controller, MESSAGE_B, subscription))
            assertEquals(emptyList<String>(), subscription.anchorReports)
            assertTrue(report(controller, MESSAGE_A, subscription))
            assertEquals(listOf(MESSAGE_A), subscription.anchorReports)
        }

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
                val latestFrame = frame(ConversationAnchorKindFfi.LATEST)
                subscription.installedWindow = InstalledConversationWindow(newer, latestFrame)
                subscription.emitWindow(newer)
                awaitCondition { controller.retainsTimelineRecord(MESSAGE_C) }
            } finally {
                releaseRead.countDown()
            }
            awaitSettled(controller) { readReturned.get() > 0 }
            assertEquals(emptyList<String>(), subscription.anchorReports)
        }
    }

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
            awaitSettled(controller) { reads.get() > 0 }
            assertEquals(emptyList<String>(), subscription.anchorReports)
        }
    }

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

    @Test
    fun aParkFromARowOlderThanTheWindowAnchorsItsOldestRow() =
        withWindow(ConversationAnchorKindFfi.LATEST) { _, controller, subscription ->
            val seen = checkNotNull(subscription.installedWindow).frame.revision
            assertTrue(offMain { controller.parkFollowingWindowAt("d0".repeat(32), seen) { true } })
            assertEquals(listOf(MESSAGE_A), subscription.anchorReports)
        }

    @Test
    fun aReturnToTheLatestWaitsForAParkInFlight() =
        withWindow(ConversationAnchorKindFfi.LATEST) { _, controller, subscription ->
            val installed = checkNotNull(subscription.installedWindow)
            val (anchorStarted, releaseAnchor) = holdAnchor(subscription)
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

    @Test
    fun aReturnQueuedBehindTeardownNeverCallsTheClosedHandle() =
        withWindow(ConversationAnchorKindFfi.LATEST, spare = true) { _, controller, subscription ->
            subscription.endWindows()
            awaitCondition { subscription.closeCallCount == 1 && controller.timelineSubscription !== subscription }
            val guard = controller.timelineSubscriptionActiveCallMutex
            assertFalse(offMain { guard.withLock { controller.returnToLatestOn(subscription) } })
            assertEquals("the closed handle must not be asked to return", 0, subscription.returnToLatestCallCount)
        }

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
            val prepared = scope.async { controller.followLatestForSend() }
            repeat(SETTLED_POLLS) { awaitCondition { true } }
            assertFalse("the send must wait for the park in flight", prepared.isCompleted)
            releaseAnchor.complete(Unit)
            awaitCondition { park.isCompleted && prepared.isCompleted }
            assertTrue(runBlocking { prepared.await() })
            assertEquals(1, subscription.returnToLatestCallCount)
            assertTrue(controller.window.followsLatest)
        }

    @Test
    fun aSendWhoseReturnFailsIsNotPrepared() =
        withWindow(ConversationAnchorKindFfi.FIRST_UNREAD) { _, controller, subscription ->
            assertFalse(offMain { controller.followLatestForSend() })
            assertEquals(1, subscription.returnToLatestCallCount)
            assertFalse(controller.window.followsLatest)
        }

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

    private fun awaitSettled(
        controller: ConversationController,
        ready: () -> Boolean,
    ) {
        var settledPolls = 0
        awaitCondition {
            if (ready() && !controller.timelineSubscriptionActiveCallMutex.isLocked) settledPolls++
            settledPolls >= SETTLED_POLLS
        }
    }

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

    private fun report(
        controller: ConversationController,
        messageId: String,
        subscription: ScriptedConversationTimelineSubscription,
    ): Boolean = offMain { controller.reportVisibleMessage(messageId, subscription) }

    private fun offMain(block: suspend () -> Boolean): Boolean {
        val reply = CoroutineScope(Dispatchers.Default).async { block() }
        awaitCondition { reply.isCompleted }
        return runBlocking { reply.await() }
    }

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
                shadowOf(Looper.getMainLooper()).idle()
            }
            controller.onCleared()
            fixture.close()
        }
    }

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

    private fun awaitCondition(condition: () -> Boolean) {
        composeRule.waitUntil(timeoutMillis = 5_000) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            Snapshot.sendApplyNotifications()
            condition()
        }
    }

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

        fun page(vararg ids: String): TimelinePageFfi {
            val rows = ids.mapIndexed { index, id -> timelineRecord(id, timelineAt = (index + 1).toULong()) }
            return timelinePage(*rows.toTypedArray())
        }

        fun frame(
            kind: ConversationAnchorKindFfi,
            sequence: ULong = 1uL,
        ) = MarmotWindowTestFakes.conversationFrame("Window").copy(
            revision = ConversationWindowRevisionFfi("test", sequence),
            anchor = ConversationAnchorOutcomeFfi(kind, 1u),
        )

        fun reminderRow(): ChatListRowFfi =
            notificationChatListRow().copy(
                lastReadMessageIdHex = MESSAGE_B,
                manuallyMarkedUnread = true,
                hasUnread = true,
                unreadCount = 0uL,
            )

        fun account() =
            StateRecords.accountSummary(
                label = ConversationTimelineTestIds.ACCOUNT_REF,
                accountIdHex = ConversationTimelineTestIds.ACCOUNT_ID,
            )
    }
}
