package dev.ipf.whitenoise.android.state

import android.os.Looper
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.ConversationAnchorKindFfi
import dev.ipf.marmotkit.ConversationAnchorOutcomeFfi
import dev.ipf.marmotkit.ConversationWindowRevisionFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.ui.conversation.media.AudioTranscriptPhase
import dev.ipf.whitenoise.android.ui.conversation.media.AudioTranscriptUi
import dev.ipf.whitenoise.android.ui.conversation.media.VoiceTranscriptionScope
import dev.ipf.whitenoise.android.ui.conversation.observeConversationVisibleReads
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** Drives the exact production Compose read observer without manual mark-read calls. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ConversationVisibleReadObserverTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun chatListDepartureClearsTranscriptsWithoutAMountedConversation() {
        val row = reminderRow()
        val fixture = fixture(row)
        try {
            val state = fixture.appState
            val account = ConversationTimelineTestIds.ACCOUNT_REF
            val cache = state.receivedVoiceTranscripts
            val complete = AudioTranscriptUi(AudioTranscriptPhase.COMPLETE, "On my way")
            val departing = VoiceTranscriptionScope(cache, account, automatic = false, group = row.groupIdHex)
            val other = VoiceTranscriptionScope(cache, account, automatic = false, group = "other-group")
            departing.storeResult("recording", complete)
            departing.setShown("message", true)
            other.storeResult("recording", complete)

            val pending = row.copy(selfMembership = SelfMembershipFfi.LEFT, leaveRequestPending = true)
            state.publishConversationChatListRow(account, pending)
            assertEquals(complete, departing.result("recording"))
            assertTrue(departing.shown("message"))

            val removed = row.copy(selfMembership = SelfMembershipFfi.REMOVED)
            state.publishConversationChatListRow(account, removed)
            departing.storeResult("recording", complete)
            val newScope = VoiceTranscriptionScope(cache, account, automatic = false, group = row.groupIdHex)
            assertNull(newScope.result("recording"))
            assertFalse(newScope.shown("message"))
            assertEquals(complete, other.result("recording"))

            val afterDeparture = cache.groupEpoch(account, row.groupIdHex)
            state.publishConversationChatListRow(account, removed)
            assertEquals(afterDeparture, cache.groupEpoch(account, row.groupIdHex))

            state.publishConversationChatListRow(account, row.copy(selfMembership = SelfMembershipFfi.MEMBER))
            state.publishConversationChatListRow(account, removed)
            assertEquals(afterDeparture + 1, cache.groupEpoch(account, row.groupIdHex))
        } finally {
            fixture.close()
        }
    }

    /**
     * A window MDK reports following the latest already keeps its newest message in view, so reporting that message
     * leaves the window alone: anchoring it there would park the window and hold back every later row, including the
     * reader's own sends (#4805). A message below the newest is still reported.
     */
    @Test
    fun theNewestMessageOfAWindowFollowingTheLatestIsNotAnchored() =
        withWindow(ConversationAnchorKindFfi.LATEST) { controller, subscription ->
            assertTrue(report(controller, ConversationTimelineTestIds.MESSAGE_B, subscription))
            assertEquals(emptyList<String>(), subscription.anchorReports)
            assertTrue(report(controller, ConversationTimelineTestIds.MESSAGE_A, subscription))
            assertEquals(listOf(ConversationTimelineTestIds.MESSAGE_A), subscription.anchorReports)
        }

    /**
     * The reader saw a row as the newest, then a newer one arrived while the read was still being recorded. The
     * window still follows the latest, so that late report must not anchor and park it (#4805).
     */
    @Test
    fun aRowSeenAsNewestStaysUnanchoredAfterANewerRowArrives() =
        withWindow(ConversationAnchorKindFfi.LATEST) { controller, subscription ->
            assertTrue(report(controller, ConversationTimelineTestIds.MESSAGE_A, subscription, newestWhenSeen = true))
            assertEquals(emptyList<String>(), subscription.anchorReports)
        }

    /**
     * A return asked for the parked window the reader saw must not replace a newer window, such as a jump the screen
     * has not shown yet; only the window it was asked for returns to the latest (#4805).
     */
    @Test
    fun aParkedWindowReturnsOnlyFromTheRevisionTheReaderSaw() =
        withWindow(ConversationAnchorKindFfi.FIRST_UNREAD) { controller, subscription ->
            val parked = checkNotNull(subscription.installedWindow)
            val seen = parked.frame.revision
            subscription.latestReplies += parked.withAnchor(ConversationAnchorKindFfi.LATEST)
            assertFalse(returnToLatest(controller, seen.copy(sequence = seen.sequence - 1uL)))
            assertEquals(0, subscription.returnToLatestCallCount)
            assertTrue(returnToLatest(controller, seen))
            assertEquals(1, subscription.returnToLatestCallCount)
            assertTrue(controller.window.followsLatest)
        }

    @Test
    fun retiredAnchorReplyCannotInstallItsOldTimelinePage() {
        val row = reminderRow()
        val fixture = fixture(row)
        runBlocking { fixture.bootstrap() }
        val state = fixture.appState
        val first =
            ScriptedConversationTimelineSubscription(
                timelinePage(timelineRecord(ConversationTimelineTestIds.MESSAGE_B, timelineAt = 2uL)),
                anchorPage = emptyTimelinePage(),
            )
        state.liveSubscriptionOverrides.conversation =
            ScriptedConversationLiveSubscriptions(listOf(first), conversationTimelineTestGroup()).subscriptions
        val controller = controller(state, row)
        awaitTimeline(controller, first)
        try {
            runBlocking {
                val started = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                first.beforeAnchorReply = {
                    started.complete(Unit)
                    release.await()
                }
                val reply = async { controller.reportVisibleMessage(ConversationTimelineTestIds.MESSAGE_B, first) }
                started.await()
                // The ready owner can change while IO is returning; its old page
                // must not clear records belonging to the current presentation.
                controller.window.readySubscription = null
                release.complete(Unit)
                assertFalse(reply.await())
                assertTrue(controller.retainsTimelineRecord(ConversationTimelineTestIds.MESSAGE_B))
            }
        } finally {
            controller.onCleared()
            fixture.close()
        }
    }

    @Test
    fun anchorTimeoutRetriesTheSameMessageWhenVisibilityReturns() {
        val row = reminderRow()
        val fixture = fixture(row)
        runBlocking { fixture.bootstrap() }
        val state = fixture.appState
        val subscription = installTimeline(state)
        val commandStarted = CompletableDeferred<Unit>()
        val releaseCommand = CompletableDeferred<Unit>()
        subscription.beforeAnchorReply = {
            commandStarted.complete(Unit)
            releaseCommand.await()
        }
        subscription.anchorReplies += null
        val controller = controller(state, row)
        awaitTimeline(controller, subscription)
        var observing by mutableStateOf(true)
        try {
            composeRule.runOnIdle {
                state.setAppInForeground(true, dismissRetainedVisibleConversation = false)
                state.clearActiveConversation()
            }
            installObserver(state, controller, ReadLifecycleOwner()) { observing }
            activate(state, row.groupIdHex)
            composeRule.waitUntil(5_000) {
                advanceAndroidWork()
                commandStarted.isCompleted
            }
            composeRule.runOnIdle { state.setAppInForeground(false) }
            releaseCommand.complete(Unit)
            composeRule.waitUntil(5_000) {
                advanceAndroidWork()
                !controller.timelineSubscriptionActiveCallMutex.isLocked
            }
            composeRule.waitForIdle()
            composeRule.runOnIdle { state.setAppInForeground(true, dismissRetainedVisibleConversation = false) }
            composeRule.waitUntil(5_000) {
                advanceAndroidWork()
                subscription.anchorReports.size == 2
            }
            assertEquals(List(2) { ConversationTimelineTestIds.MESSAGE_B }, subscription.anchorReports)
        } finally {
            releaseCommand.complete(Unit)
            composeRule.runOnIdle { observing = false }
            composeRule.waitForIdle()
            controller.onCleared()
            fixture.close()
        }
    }

    @Test
    fun firstStreamedPageMakesAnInitiallyUnavailableWindowReportable() {
        val row = reminderRow()
        val fixture = fixture(row)
        runBlocking { fixture.bootstrap() }
        val state = fixture.appState
        val page = timelinePage(timelineRecord(ConversationTimelineTestIds.MESSAGE_B, timelineAt = 2uL))
        val subscription = ScriptedConversationTimelineSubscription(null, anchorPage = page)
        state.liveSubscriptionOverrides.conversation =
            ScriptedConversationLiveSubscriptions(listOf(subscription), conversationTimelineTestGroup()).subscriptions
        val controller = controller(state, row)
        runBlocking { awaitConversationCondition { controller.timelineSubscription === subscription } }
        var observing by mutableStateOf(true)
        try {
            composeRule.runOnIdle {
                state.setAppInForeground(true, dismissRetainedVisibleConversation = false)
                state.clearActiveConversation()
            }
            installObserver(state, controller, ReadLifecycleOwner()) { observing }
            activate(state, row.groupIdHex)
            composeRule.waitForIdle()
            assertTrue(subscription.anchorReports.isEmpty())
            subscription.emitWindow(page)
            awaitTimeline(controller, subscription)
            awaitAnchor(controller, subscription)
            assertEquals(listOf(ConversationTimelineTestIds.MESSAGE_B), subscription.anchorReports)
        } finally {
            composeRule.runOnIdle { observing = false }
            composeRule.waitForIdle()
            controller.onCleared()
            fixture.close()
        }
    }

    /** A retained reader must seed each replacement native window with its settled row. */
    @Test
    fun retainedObserverReportsSameAnchorToReplacementTimelineWindow() {
        val row = reminderRow()
        val fixture = fixture(row)
        runBlocking { fixture.bootstrap() }
        val state = fixture.appState
        val first =
            observerSubscription()
        val second =
            observerSubscription()
        val scripted =
            ScriptedConversationLiveSubscriptions(listOf(first, second), conversationTimelineTestGroup())
        state.liveSubscriptionOverrides.conversation = scripted.subscriptions
        val controller = controller(state, row)
        awaitTimeline(controller, first)
        var observing by mutableStateOf(true)
        try {
            composeRule.runOnIdle {
                state.setAppInForeground(true, dismissRetainedVisibleConversation = false)
                state.clearActiveConversation()
            }
            val lifecycleOwner = ReadLifecycleOwner()
            installObserver(state, controller, lifecycleOwner) { observing }
            activate(state, row.groupIdHex)
            awaitReads(fixture, controller, 1)
            awaitAnchor(controller, first)
            first.endWindows()
            composeRule.waitUntil(timeoutMillis = 5_000) {
                advanceAndroidWork()
                first.closeCallCount == 1
            }
            // Use the same public retry signal as the existing reconnect fixtures,
            // rather than relying on an unadvanced paused-looper backoff timer.
            runBlocking { controller.retryLoadFailure() }
            awaitTimeline(controller, second)
            // Replacing the native window alone must wake the retained observer,
            // even with an unchanged row and no reminder or viewport mutation.
            awaitAnchor(controller, second)
            assertEquals(listOf(ConversationTimelineTestIds.MESSAGE_B), second.anchorReports)
        } finally {
            composeRule.runOnIdle { observing = false }
            composeRule.waitForIdle()
            controller.onCleared()
            fixture.close()
        }
    }

    /**
     * Exercises the production observer: ownership reentry retries three reads while reporting one unchanged
     * anchor.
     */
    @Test
    fun resumedSettledAnchorRetriesWhenConversationAndForegroundOwnershipReturn() {
        val row = reminderRow()
        val fixture = fixture(row)
        runBlocking { fixture.bootstrap() }
        val state = fixture.appState
        val subscription = installTimeline(state)
        val controller = controller(state, row)
        awaitTimeline(controller, subscription)
        var observing by mutableStateOf(true)
        try {
            composeRule.runOnIdle {
                state.setAppInForeground(true, dismissRetainedVisibleConversation = false)
                state.clearActiveConversation()
            }
            val lifecycleOwner = ReadLifecycleOwner()
            assertEquals(Lifecycle.State.RESUMED, lifecycleOwner.lifecycle.currentStateFlow.value)
            installObserver(state, controller, lifecycleOwner) { observing }
            composeRule.waitForIdle()
            assertEquals(0, fixture.markReadCalls.get())
            composeRule.runOnIdle { state.setActiveConversationFromUi("another-account", row.groupIdHex) }
            composeRule.waitForIdle()
            assertEquals(0, fixture.markReadCalls.get())
            activate(state, row.groupIdHex)
            awaitReads(fixture, controller, 1)
            awaitAnchor(controller, subscription)
            assertEquals(listOf(ConversationTimelineTestIds.MESSAGE_B), subscription.anchorReports)

            composeRule.runOnIdle { state.clearActiveConversation() }
            composeRule.waitForIdle()
            composeRule.runOnIdle {
                controller.applyAuthoritativeChatListRow(ConversationTimelineTestIds.ACCOUNT_REF, row)
                Snapshot.sendApplyNotifications()
            }
            composeRule.waitForIdle()
            assertEquals(1, fixture.markReadCalls.get())
            activate(state, row.groupIdHex)
            awaitReads(fixture, controller, 2)

            composeRule.runOnIdle {
                state.setAppInForeground(false)
                controller.applyAuthoritativeChatListRow(ConversationTimelineTestIds.ACCOUNT_REF, row)
                Snapshot.sendApplyNotifications()
            }
            composeRule.waitForIdle()
            assertEquals(2, fixture.markReadCalls.get())
            composeRule.runOnIdle { state.setAppInForeground(true, dismissRetainedVisibleConversation = false) }
            awaitReads(fixture, controller, 3)
            assertEquals(listOf(ConversationTimelineTestIds.MESSAGE_B), subscription.anchorReports)
            assertEquals(Lifecycle.State.RESUMED, lifecycleOwner.lifecycle.currentState)
        } finally {
            composeRule.runOnIdle { observing = false }
            composeRule.waitForIdle()
            controller.onCleared()
            fixture.close()
        }
    }

    /** While an inbound chat link resolves over the open chat, it reads nothing until the route settles (#4186). */
    @Test
    fun heldReadsWaitForTheInboundRouteToSettle() {
        val row = reminderRow()
        val fixture = fixture(row)
        runBlocking { fixture.bootstrap() }
        val state = fixture.appState
        val subscription = installTimeline(state)
        val controller = controller(state, row)
        awaitTimeline(controller, subscription)
        var observing by mutableStateOf(true)
        try {
            composeRule.runOnIdle {
                state.setAppInForeground(true, dismissRetainedVisibleConversation = false)
                state.holdConversationReads(true)
                state.setActiveConversationFromUi(ConversationTimelineTestIds.ACCOUNT_REF, row.groupIdHex)
            }
            installObserver(state, controller, ReadLifecycleOwner()) { observing }
            composeRule.waitForIdle()
            advanceAndroidWork()
            assertEquals(0, fixture.markReadCalls.get())

            composeRule.runOnIdle { state.holdConversationReads(false) }
            awaitReads(fixture, controller, 1)
        } finally {
            composeRule.runOnIdle { observing = false }
            composeRule.waitForIdle()
            controller.onCleared()
            fixture.close()
        }
    }

    /** Mounts the production composable with a stable anchor and controllable presence in composition. */
    private fun installObserver(
        state: WhiteNoiseAppState,
        controller: ConversationController,
        lifecycleOwner: LifecycleOwner,
        observing: () -> Boolean,
    ) {
        composeRule.setContent {
            Text("Read observer")
            if (observing()) {
                observeConversationVisibleReads(state, controller, lifecycleOwner) {
                    ConversationTimelineTestIds.MESSAGE_B
                }
            }
        }
    }

    /** Supplies a real controller subscription path with one retained native timeline record. */
    private fun installTimeline(state: WhiteNoiseAppState): ScriptedConversationTimelineSubscription {
        val subscription =
            observerSubscription()
        val scripted =
            ScriptedConversationLiveSubscriptions(
                timelineScripts = listOf(subscription),
                group = conversationTimelineTestGroup(),
            )
        state.liveSubscriptionOverrides.conversation = scripted.subscriptions
        return subscription
    }

    private fun observerSubscription(): ScriptedConversationTimelineSubscription {
        val page = timelinePage(timelineRecord(ConversationTimelineTestIds.MESSAGE_B, timelineAt = 2uL))
        return ScriptedConversationTimelineSubscription(page, anchorPage = page)
    }

    /** Waits until the controller owns the scripted subscription and retains its visible record. */
    private fun awaitTimeline(
        controller: ConversationController,
        subscription: ScriptedConversationTimelineSubscription,
    ) = runBlocking {
        awaitConversationCondition {
            advanceAndroidWork()
            controller.timelineSubscription === subscription &&
                controller.window.readySubscription === subscription &&
                controller.retainsTimelineRecord(ConversationTimelineTestIds.MESSAGE_B)
        }
    }

    /** Reports [messageId] off the main thread, which its page apply needs, and returns the report's result. */
    private fun report(
        controller: ConversationController,
        messageId: String,
        subscription: ScriptedConversationTimelineSubscription,
        newestWhenSeen: Boolean = false,
    ): Boolean = offMain { controller.reportVisibleMessage(messageId, subscription, newestWhenSeen) }

    /** Asks the parked window seen at [revision] to return to the latest, off the main thread. */
    private fun returnToLatest(
        controller: ConversationController,
        revision: ConversationWindowRevisionFfi,
    ): Boolean = offMain { controller.returnParkedWindowToLatest(revision) }

    /** Runs [block] off the main thread while idling the looper its main-thread commit needs. */
    private fun offMain(block: suspend () -> Boolean): Boolean {
        val reply = CoroutineScope(Dispatchers.Default).async { block() }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            advanceAndroidWork()
            reply.isCompleted
        }
        return runBlocking { reply.await() }
    }

    /** Runs [check] on a live controller over rows A and B whose installed window reports [kind]. */
    private fun withWindow(
        kind: ConversationAnchorKindFfi,
        check: (ConversationController, ScriptedConversationTimelineSubscription) -> Unit,
    ) {
        val row = reminderRow()
        val fixture = fixture(row)
        runBlocking { fixture.bootstrap() }
        val page =
            timelinePage(
                timelineRecord(ConversationTimelineTestIds.MESSAGE_A, timelineAt = 1uL),
                timelineRecord(ConversationTimelineTestIds.MESSAGE_B, timelineAt = 2uL),
            )
        val subscription = ScriptedConversationTimelineSubscription(page, anchorPage = page)
        val frame = MarmotWindowTestFakes.conversationFrame("Window")
        subscription.installedWindow = InstalledConversationWindow(page, frame).withAnchor(kind)
        fixture.appState.liveSubscriptionOverrides.conversation =
            ScriptedConversationLiveSubscriptions(listOf(subscription), conversationTimelineTestGroup()).subscriptions
        val controller = controller(fixture.appState, row)
        awaitTimeline(controller, subscription)
        try {
            check(controller, subscription)
        } finally {
            controller.onCleared()
            fixture.close()
        }
    }

    /** This window with its MDK anchor outcome set to [kind]. */
    private fun InstalledConversationWindow.withAnchor(kind: ConversationAnchorKindFfi) =
        copy(frame = frame.copy(anchor = ConversationAnchorOutcomeFfi(kind, 1u)))

    /** Waits for the anchor reply to be applied before exercising the next observer transition. */
    private fun awaitAnchor(
        controller: ConversationController,
        subscription: ScriptedConversationTimelineSubscription,
    ) {
        composeRule.waitUntil(timeoutMillis = 5_000) {
            advanceAndroidWork()
            subscription.anchorReports.isNotEmpty() && !controller.timelineSubscriptionActiveCallMutex.isLocked
        }
        Snapshot.sendApplyNotifications()
        composeRule.waitForIdle()
    }

    /** Transfers visible ownership on the Compose thread and publishes its snapshot transition. */
    private fun activate(
        state: WhiteNoiseAppState,
        groupIdHex: String,
    ) {
        composeRule.runOnIdle {
            state.setActiveConversationFromUi(ConversationTimelineTestIds.ACCOUNT_REF, groupIdHex)
            assertTrue(state.isConversationReadVisible(ConversationTimelineTestIds.ACCOUNT_REF, groupIdHex))
            Snapshot.sendApplyNotifications()
        }
    }

    /** Builds manual attention at the retained message without any actual unread messages. */
    private fun reminderRow() =
        notificationChatListRow().copy(
            lastReadMessageIdHex = ConversationTimelineTestIds.MESSAGE_B,
            manuallyMarkedUnread = true,
            hasUnread = true,
            unreadCount = 0uL,
        )

    /** Provides a native read result that clears attention while preserving the saved cursor. */
    private fun fixture(row: ChatListRowFfi) =
        NotificationBootstrapTestFixture(
            context = ApplicationProvider.getApplicationContext(),
            accounts = listOf(account()),
            chatListRows = listOf(row),
            chatGroups = listOf(conversationTimelineTestGroup()),
            emitStartupNotification = false,
            onMarkTimelineMessageRead = { row.copy(manuallyMarkedUnread = false, hasUnread = false) },
        )

    /** Starts a controller bound to the fixture account so the observer uses a real opened timeline. */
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

    /** Pumps Android and Compose until the expected native read count and cleared reminder are observed. */
    private fun awaitReads(
        fixture: NotificationBootstrapTestFixture,
        controller: ConversationController,
        count: Int,
    ) {
        composeRule.waitUntil(timeoutMillis = 5_000) {
            advanceAndroidWork()
            fixture.markReadCalls.get() >= count && controller.latestChatListRow?.manuallyMarkedUnread == false
        }
        composeRule.waitForIdle()
        assertEquals(count, fixture.markReadCalls.get())
    }

    /** Advances host timeline batching and delivers pending snapshot notifications. */
    private fun advanceAndroidWork() {
        // Compose's test clock does not advance the paused Android handler's
        // six-millisecond window batching timeout or publish background snapshots.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
        Snapshot.sendApplyNotifications()
    }

    /** Builds the running local account used by both the native fixture and controller ownership checks. */
    private fun account() =
        AccountSummaryFfi(
            label = ConversationTimelineTestIds.ACCOUNT_REF,
            accountIdHex = ConversationTimelineTestIds.ACCOUNT_ID,
            localSigning = true,
            externalSigning = false,
            signedOut = false,
            running = true,
            unlinked = false,
        )

    private class ReadLifecycleOwner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
    }
}
