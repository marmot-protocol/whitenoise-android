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
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.ui.conversation.media.AudioTranscriptPhase
import dev.ipf.whitenoise.android.ui.conversation.media.AudioTranscriptUi
import dev.ipf.whitenoise.android.ui.conversation.media.VoiceTranscriptionScope
import dev.ipf.whitenoise.android.ui.conversation.observeConversationVisibleReads
import kotlinx.coroutines.CompletableDeferred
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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
            runBeforeContent {
                state.setAppInForeground(true, dismissRetainedVisibleConversation = false)
                state.clearActiveConversation()
            }
            installObserver(state, controller, ReadLifecycleOwner()) { observing }
            activate(state, row.groupIdHex)
            awaitObserverCondition { commandStarted.isCompleted }
            composeRule.runOnIdle { state.setAppInForeground(false) }
            releaseCommand.complete(Unit)
            awaitObserverCondition { !controller.timelineSubscriptionActiveCallMutex.isLocked }
            composeRule.waitForIdle()
            composeRule.runOnIdle { state.setAppInForeground(true, dismissRetainedVisibleConversation = false) }
            awaitObserverCondition { subscription.anchorReports.size == 2 }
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
            runBeforeContent {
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
        val first = observerSubscription()
        val second = observerSubscription()
        val scripted = ScriptedConversationLiveSubscriptions(listOf(first, second), conversationTimelineTestGroup())
        state.liveSubscriptionOverrides.conversation = scripted.subscriptions
        val controller = controller(state, row)
        awaitTimeline(controller, first)
        var observing by mutableStateOf(true)
        try {
            runBeforeContent {
                state.setAppInForeground(true, dismissRetainedVisibleConversation = false)
                state.clearActiveConversation()
            }
            val lifecycleOwner = ReadLifecycleOwner()
            installObserver(state, controller, lifecycleOwner) { observing }
            activate(state, row.groupIdHex)
            awaitReads(fixture, controller, 1)
            awaitAnchor(controller, first)
            first.endWindows()
            awaitObserverCondition { first.closeCallCount == 1 }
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
            runBeforeContent {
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
            composeRule.runOnIdle {
                state.setAppInForeground(true, dismissRetainedVisibleConversation = false)
                Snapshot.sendApplyNotifications()
            }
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

    /** A visibility bounce and new manual reminder during in-flight read IO must still trigger the retry. */
    @Test
    fun foregroundBounceWhileInFlightReadIsSuspendedRetriesManualReminder() {
        val row = reminderRow()
        val fixture = fixture(row)
        runBlocking { fixture.bootstrap() }
        val state = fixture.appState
        val subscription = installTimeline(state)
        val anchorStarted = CompletableDeferred<Unit>()
        val releaseAnchor = CompletableDeferred<Unit>()
        subscription.beforeAnchorReply = {
            anchorStarted.complete(Unit)
            releaseAnchor.await()
        }
        val controller = controller(state, row)
        awaitTimeline(controller, subscription)
        var observing by mutableStateOf(true)
        try {
            runBeforeContent {
                state.setAppInForeground(true, dismissRetainedVisibleConversation = false)
                state.clearActiveConversation()
            }
            installObserver(state, controller, ReadLifecycleOwner()) { observing }
            activate(state, row.groupIdHex)
            awaitObserverCondition { anchorStarted.isCompleted && fixture.markReadCalls.get() > 0 }
            assertEquals(1, fixture.markReadCalls.get())
            composeRule.runOnIdle {
                state.setAppInForeground(false)
                controller.applyAuthoritativeChatListRow(ConversationTimelineTestIds.ACCOUNT_REF, row)
                Snapshot.sendApplyNotifications()
            }
            composeRule.waitForIdle()
            composeRule.runOnIdle {
                state.setAppInForeground(true, dismissRetainedVisibleConversation = false)
                Snapshot.sendApplyNotifications()
            }
            composeRule.waitForIdle()
            releaseAnchor.complete(Unit)
            awaitReads(fixture, controller, 2)
        } finally {
            releaseAnchor.complete(Unit)
            composeRule.runOnIdle { observing = false }
            composeRule.waitForIdle()
            controller.onCleared()
            fixture.close()
        }
    }

    /** Back preserves a just-seen mention while the earlier read is still committing. */
    @Test
    fun newerVisibleMentionIsReadWhenBackingOutDuringAnEarlierRead() {
        val firstMessage = ConversationTimelineTestIds.MESSAGE_B
        val latestMessage = "ac".repeat(32)
        val row = unreadMentionRow(firstMessage, latestMessage)
        val firstReadStarted = CompletableDeferred<Unit>()
        val latestAnchorObserved = CompletableDeferred<Unit>()
        val releaseReads = CountDownLatch(1)
        val fixture =
            fixture(row) {
                firstReadStarted.complete(Unit)
                check(releaseReads.await(30, TimeUnit.SECONDS))
                null
            }
        runBlocking { fixture.bootstrap() }
        val state = fixture.appState
        val subscription = installTimeline(state, latestMessage)
        val controller = controller(state, row)
        awaitTimeline(controller, subscription, expectedMessage = latestMessage)
        var anchor by mutableStateOf(firstMessage)
        var observing by mutableStateOf(true)
        try {
            runBeforeContent { state.setAppInForeground(true, dismissRetainedVisibleConversation = false) }
            installObserver(
                state,
                controller,
                ReadLifecycleOwner(),
                readAnchor = {
                    anchor.also { if (it == latestMessage) latestAnchorObserved.complete(Unit) }
                },
            ) { observing }
            activate(state, row.groupIdHex)
            awaitObserverCondition { firstReadStarted.isCompleted }
            composeRule.runOnIdle { anchor = latestMessage }
            awaitObserverCondition { latestAnchorObserved.isCompleted }
            composeRule.runOnIdle {
                state.clearActiveConversation()
                observing = false
            }
            composeRule.waitForIdle()

            val afterBack =
                state.attachedChatList.projectOptimisticReadRow(
                    ConversationTimelineTestIds.ACCOUNT_REF,
                    state.runtimeGeneration,
                    row,
                )
            assertEquals(0uL, afterBack.unreadCount)
            assertEquals(0uL, afterBack.unreadMentionCount)
            assertFalse(afterBack.unreadMention)
        } finally {
            releaseReads.countDown()
            composeRule.runOnIdle { observing = false }
            composeRule.waitForIdle()
            controller.onCleared()
            fixture.close()
        }
    }

    /** Two unread messages follow the opening cursor, with a mention at the tail. */
    private fun unreadMentionRow(
        firstMessage: String,
        latestMessage: String,
    ): ChatListRowFfi {
        val original = notificationChatListRow()
        return original.copy(
            lastMessage = checkNotNull(original.lastMessage).copy(messageIdHex = latestMessage, timelineAt = 3uL),
            lastReadMessageIdHex = ConversationTimelineTestIds.MESSAGE_A,
            lastReadTimelineAt = 1uL,
            unreadCount = 2uL,
            hasUnread = true,
            firstUnreadMessageIdHex = firstMessage,
            unreadMentionCount = 1uL,
            unreadMention = true,
        )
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
            runBeforeContent {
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

    /**
     * Runs [block] on the idle main thread before any content is set. The rule's own idle wait first waits seconds
     * for a Compose root that does not exist yet, so this idles Android directly.
     */
    private fun runBeforeContent(block: () -> Unit) {
        shadowOf(Looper.getMainLooper()).idle()
        block()
    }

    /** Mounts the production composable with a stable anchor and controllable presence in composition. */
    private fun installObserver(
        state: WhiteNoiseAppState,
        controller: ConversationController,
        lifecycleOwner: LifecycleOwner,
        readAnchor: () -> String = { ConversationTimelineTestIds.MESSAGE_B },
        observing: () -> Boolean,
    ) {
        composeRule.setContent {
            Text("Read observer")
            if (observing()) {
                observeConversationVisibleReads(state, controller, lifecycleOwner, readAnchor)
            }
        }
    }

    /** Supplies a real controller subscription path with one retained native timeline record. */
    private fun installTimeline(
        state: WhiteNoiseAppState,
        latestMessage: String? = null,
    ): ScriptedConversationTimelineSubscription {
        val subscription = observerSubscription(latestMessage)
        val scripted =
            ScriptedConversationLiveSubscriptions(
                timelineScripts = listOf(subscription),
                group = conversationTimelineTestGroup(),
            )
        state.liveSubscriptionOverrides.conversation = scripted.subscriptions
        return subscription
    }

    private fun observerSubscription(latestMessage: String? = null): ScriptedConversationTimelineSubscription {
        val first = timelineRecord(ConversationTimelineTestIds.MESSAGE_B, timelineAt = 2uL)
        val page =
            if (latestMessage == null) {
                timelinePage(first)
            } else {
                timelinePage(first, timelineRecord(latestMessage, timelineAt = 3uL))
            }
        return ScriptedConversationTimelineSubscription(page, anchorPage = page)
    }

    /** Waits until the controller owns the scripted subscription and retains its visible record. */
    private fun awaitTimeline(
        controller: ConversationController,
        subscription: ScriptedConversationTimelineSubscription,
        expectedMessage: String = ConversationTimelineTestIds.MESSAGE_B,
    ) = runBlocking {
        awaitConversationCondition {
            advanceAndroidWork()
            controller.timelineSubscription === subscription &&
                controller.window.readySubscription === subscription &&
                controller.retainsTimelineRecord(expectedMessage)
        }
    }

    /** Waits for the anchor reply to be applied before exercising the next observer transition. */
    private fun awaitAnchor(
        controller: ConversationController,
        subscription: ScriptedConversationTimelineSubscription,
    ) {
        awaitObserverCondition {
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
    private fun fixture(
        row: ChatListRowFfi,
        onRead: () -> ChatListRowFfi? = { row.copy(manuallyMarkedUnread = false, hasUnread = false) },
    ) = NotificationBootstrapTestFixture(
        context = ApplicationProvider.getApplicationContext(),
        accounts = listOf(account()),
        chatListRows = listOf(row),
        chatGroups = listOf(conversationTimelineTestGroup()),
        emitStartupNotification = false,
        onMarkTimelineMessageRead = onRead,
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
        awaitObserverCondition {
            fixture.markReadCalls.get() >= count && controller.latestChatListRow?.manuallyMarkedUnread == false
        }
        composeRule.waitForIdle()
        assertEquals(count, fixture.markReadCalls.get())
    }

    /**
     * Advances a Compose frame, idles composition, and pumps Android looper/snapshot work on each pass so
     * [observeConversationVisibleReads] effects never stall on an unadvanced frame clock (#5079).
     */
    private fun awaitObserverCondition(
        timeoutMillis: Long = 5_000L,
        condition: () -> Boolean,
    ) {
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (System.nanoTime() < deadlineNanos) {
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
            advanceAndroidWork()
            if (condition()) return
            Thread.sleep(10L)
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
        advanceAndroidWork()
        assertTrue("Condition was not satisfied within $timeoutMillis ms", condition())
    }

    /** Advances host timeline batching and delivers pending snapshot notifications. */
    private fun advanceAndroidWork() {
        // Compose's test clock does not advance the paused Android handler's
        // six-millisecond window batching timeout or publish background snapshots.
        Snapshot.sendApplyNotifications()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
        Snapshot.sendApplyNotifications()
    }

    /** Builds the running local account used by both the native fixture and controller ownership checks. */
    private fun account() =
        StateRecords.accountSummary(
            label = ConversationTimelineTestIds.ACCOUNT_REF,
            accountIdHex = ConversationTimelineTestIds.ACCOUNT_ID,
        )

    private class ReadLifecycleOwner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
    }
}
