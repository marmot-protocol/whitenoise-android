package dev.ipf.whitenoise.android.ui.navigation

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.os.SystemClock
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.onAllNodesWithTag
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.marmotkit.NotificationSettingsFfi
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.notifications.NativePushCapability
import dev.ipf.whitenoise.android.notifications.NotificationScenario
import dev.ipf.whitenoise.android.notifications.NotificationStreamForegroundService
import dev.ipf.whitenoise.android.notifications.PushServerConfig
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import dev.ipf.whitenoise.android.notifications.PushTokenStore
import dev.ipf.whitenoise.android.notifications.startNotificationRouteTrace
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.MarmotWindowTestFakes
import dev.ipf.whitenoise.android.state.NotificationBootstrapTestFixture
import dev.ipf.whitenoise.android.state.NotificationFirstPostTimingEvent
import dev.ipf.whitenoise.android.state.NotificationFirstPostTimingStage
import dev.ipf.whitenoise.android.state.NotificationOpenPriorityCoordinator
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.awaitMainLooper
import dev.ipf.whitenoise.android.state.chatRow
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.projectedTimelineMessage
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.common.FULL_SCREEN_LOADING_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.CONVERSATION_INITIAL_LOADING_TEST_TAG
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Invariant gate and repeatable eval benchmark for notification arrival and tap-to-open (#5229):
 * 1) Receive -> first post reads the presented row and one timeline page once each and resolves content without the
 *    fallback. The main clock is held here, so `NotificationHapticVisualTimingDeviceTest` and the deadline boundary
 *    cases in `NotificationFirstPostContentCoordinatorTest` own real timing
 * 2) Warm push-wake runtime start begins catch-up ahead of push-token sync without skipping sync
 * 3) Notification tap-to-open renders zero full-screen or transcript loading spinners
 * 4) Foreground maintenance defers until notification first frame while App Lock keeps cold-start isolation
 * 5) Cold-start message notification activates its target account directly
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-w360dp-h780dp-mdpi")
class NotificationPerformanceEvalTest : NotificationRouteTimelinePresentationFixture() {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    private val appContext: Application = RuntimeEnvironment.getApplication()

    /** Grants notification permission and clears posted notifications so each eval starts clean. */
    @Before
    fun setUp() {
        shadowOf(appContext).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        appContext.getSystemService(NotificationManager::class.java).cancelAll()
    }

    /** Cancels every posted notification so no card leaks into the next eval. */
    @After
    fun tearDown() {
        appContext.getSystemService(NotificationManager::class.java).cancelAll()
    }

    /** Receive-to-first-post reads the presented row and the 30-row timeline page once each before posting. */
    @Test
    fun evalReceiveToFirstPostMetrics() =
        runBlocking {
            val counters = ReceiveEvalCounters()
            val groupId = "ab".repeat(32)
            val messageId = "cd".repeat(32)
            val row = chatRow(groupId).copy(conversationKind = ChatConversationKindFfi.GROUP)
            val record = requireNotNull(projectedTimelineMessage(timelineAppMessage(messageId, 10uL)).projected)
            createReceiveFixture(counters, groupId, messageId, row, record).use { fixture ->
                fixture.bootstrap()
                counters.reset()
                val startWallNanos = System.nanoTime()
                fixture.emitNotification(
                    fixture.update.copy(
                        groupName = "Team Chat",
                        isDm = false,
                        trigger = NotificationTriggerFfi.NEW_MESSAGE,
                    ),
                )
                // The content budget and its timeout run on the main-looper clock; hold it until content resolves,
                // so loaded CI cannot burn the 75ms budget by pumping the looper while the slowed reads run.
                fixture.awaitNotificationPosted(
                    advanceMainClock = { counters.stage(NotificationFirstPostTimingStage.ContentComplete) != null },
                )
                awaitMainLooper {
                    counters.events.any { it.stage == NotificationFirstPostTimingStage.NotifyWritten }
                }
                val wallMs = (System.nanoTime() - startWallNanos) / 1_000_000L
                val content = counters.stage(NotificationFirstPostTimingStage.ContentComplete)
                val gate = counters.stage(NotificationFirstPostTimingStage.CandidateGateComplete)
                val notify = counters.stage(NotificationFirstPostTimingStage.NotifyWritten)
                println(
                    "EVAL_RECEIVE: firstPostPresentedRows=${counters.presentedRowsAtFirstPost.get()} " +
                        "totalPresentedRows=${counters.presentedRows.get()} " +
                        "firstPostTimelinePages=${counters.timelinePagesAtFirstPost.get()} " +
                        "agentProbeCalls=${counters.agentProbes.get()} chatRowCalls=${counters.chatRows.get()} " +
                        "displayNameCalls=${counters.displayNames.get()} " +
                        "markdownCalls=${fixture.markdownParseCalls.get()} contentOutcome=${content?.outcome} " +
                        "contentStageMs=${content?.stageElapsedMillis} gateStageMs=${gate?.stageElapsedMillis} " +
                        "notifyElapsedMs=${notify?.elapsedSinceReceiptMillis} wallMs=$wallMs",
                )
                assertEquals(
                    "per-update scope must reuse presentedChatListRow before first post",
                    1,
                    counters.presentedRowsAtFirstPost.get(),
                )
                assertEquals(
                    "candidate gate must reuse first-post timeline page before first post",
                    1,
                    counters.timelinePagesAtFirstPost.get(),
                )
                assertEquals("resolved_before_deadline", content?.outcome)
            }
        }

    /** Warm push-wake runtime start begins catch-up before push registration sync, and sync still completes. */
    @Test
    fun evalWarmPushWakeCatchUpLatency() =
        runBlocking {
            val catchUpAtMs = AtomicLong(0L)
            val syncAtMs = AtomicLong(0L)
            val syncDone = AtomicBoolean(false)
            val nativeOrder = java.util.Collections.synchronizedList(mutableListOf<String>())
            val account = evalAccount("account-a", "11".repeat(32))
            PushTokenStore.create(appContext).setToken("eval-fcm-token-123")
            try {
                NotificationBootstrapTestFixture(
                    context = appContext,
                    accounts = listOf(account),
                    initialActiveAccountRef = "account-a",
                    initialNotificationSettings =
                        NotificationSettingsFfi("account-a", "11".repeat(32), true, nativePushEnabled = true),
                    emitStartupNotification = false,
                    pushServerConfigProvider = { PushServerConfig("https://push.example.test", "aa".repeat(32)) },
                    fcmTokenReader = { "eval-fcm-token-123" },
                    nativePushCapabilityResolver = { NativePushCapability.Available },
                    onUpsertPushRegistration = {
                        nativeOrder += "sync"
                        syncAtMs.compareAndSet(0L, SystemClock.elapsedRealtime())
                        Thread.sleep(60L)
                        syncDone.set(true)
                    },
                    onCatchUpAccounts = {
                        nativeOrder += "catchUp"
                        catchUpAtMs.compareAndSet(0L, SystemClock.elapsedRealtime())
                    },
                ).use { fixture ->
                    fixture.bootstrap()
                    PushTokenStore.create(appContext).recordPendingPushWakeCatchUp()
                    PushTokenStore.create(appContext).recordPendingNativePushRegistrationSync()
                    catchUpAtMs.set(0L)
                    syncAtMs.set(0L)
                    syncDone.set(false)
                    nativeOrder.clear()
                    val wakeStartMs = SystemClock.elapsedRealtime()
                    fixture.ensureNotificationRuntimeStarted()
                    val catchUpDelayMs = (catchUpAtMs.get() - wakeStartMs).coerceAtLeast(0L)
                    val catchUpBeforeSync = syncAtMs.get() == 0L || catchUpAtMs.get() <= syncAtMs.get()
                    println(
                        "EVAL_PUSH_WAKE: catchUpStartDelayMs=$catchUpDelayMs " +
                            "catchUpBeforePushSync=$catchUpBeforeSync syncRan=${syncAtMs.get() != 0L}",
                    )
                    assertTrue("push-wake catch-up must execute", catchUpAtMs.get() > 0L)
                    assertTrue("pending push sync must still complete before return", syncDone.get())
                    assertTrue("catch-up must not wait behind push registration sync", catchUpBeforeSync)
                    assertEquals(listOf("catchUp", "sync"), nativeOrder.toList())
                }
            } finally {
                NotificationStreamForegroundService.stop(appContext)
            }
        }

    /** Notification tap-to-open never renders the full-screen or transcript loading spinner. */
    @Test
    fun evalTapToOpenHasZeroLoadingScreens() {
        val routeGate = NotificationRouteGate(exactPreloadBeforeBroadBind = true, holdRoster = true)
        val appState = notificationRouteAppState(evalScriptedTimeline(), routeGate)
        val routed = routedTarget("bob")
        val handled = AtomicBoolean(false)
        val inboundRequestId = mutableStateOf(routed.notificationRequestId)
        val shellMounted = mutableStateOf(true)
        var fullScreenLoadingCount = 0
        var conversationInitialLoadingCount = 0
        val tapStartMs = SystemClock.elapsedRealtime()
        try {
            mountNotificationRoute(appState, routed, handled, inboundRequestId, shellMounted)
            repeat(5) {
                composeRule.mainClock.advanceTimeByFrame()
                fullScreenLoadingCount += countTag(FULL_SCREEN_LOADING_TEST_TAG)
                conversationInitialLoadingCount += countTag(CONVERSATION_INITIAL_LOADING_TEST_TAG)
            }
            val mountedController =
                awaitMountedNotificationConversation(
                    routeGate = routeGate,
                    handled = handled,
                    appState = appState,
                    expectedMessageIds =
                        listOf(ConversationTimelineTestIds.MESSAGE_A, ConversationTimelineTestIds.MESSAGE_B),
                )
            val chromeReadyMs = SystemClock.elapsedRealtime() - tapStartMs
            composeRule.mainClock.advanceTimeBy(450L)
            composeRule.waitForIdle()
            fullScreenLoadingCount += countTag(FULL_SCREEN_LOADING_TEST_TAG)
            conversationInitialLoadingCount += countTag(CONVERSATION_INITIAL_LOADING_TEST_TAG)
            routeGate.releaseRoster.countDown()
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                countTag(PerformanceTestTags.CONVERSATION_TRANSCRIPT_VISIBLE) > 0
            }
            val transcriptReadyMs = SystemClock.elapsedRealtime() - tapStartMs
            println(
                "EVAL_TAP_OPEN: fullScreenLoadingFrames=$fullScreenLoadingCount " +
                    "conversationInitialLoadingFrames=$conversationInitialLoadingCount " +
                    "chromeReadyMs=$chromeReadyMs transcriptReadyMs=$transcriptReadyMs",
            )
            assertEquals("notification open must never show full-screen loader", 0, fullScreenLoadingCount)
            assertEquals("notification open must never show transcript loader", 0, conversationInitialLoadingCount)
            disposeNotificationRoute(shellMounted, appState, mountedController)
        } finally {
            routeGate.releasePreload.countDown()
            routeGate.releaseBroadBind.countDown()
            routeGate.releaseRoster.countDown()
        }
    }

    /** Foreground maintenance waits for the matching route release, and App Lock blocks the cold-start target. */
    @Test
    fun evalForegroundMaintenanceDefersUntilFirstFrameAndRespectsAppLock() =
        runTest {
            val coordinator = NotificationOpenPriorityCoordinator(maxDeferMs = 1_500L)
            val scope = TestScope(StandardTestDispatcher(testScheduler))
            val target = NotificationScenario.target(accountRef = "account-b", groupIdHex = "aa".repeat(32))
            var runs = 0

            coordinator.runOrDeferForegroundMaintenance(scope, { true }) { runs += 1 }
            assertEquals("normal foreground runs maintenance immediately", 1, runs)

            coordinator.beginRoute(requestId = 7L, target = target, stageColdStart = true)
            coordinator.runOrDeferForegroundMaintenance(scope, { true }) { runs += 1 }
            testScheduler.runCurrent()
            assertEquals("active notification route defers foreground maintenance", 1, runs)

            coordinator.releaseRoute(requestId = 99L)
            testScheduler.runCurrent()
            assertEquals("stale release id must not unlock active route", 1, runs)

            coordinator.releaseRoute(requestId = 7L)
            testScheduler.runCurrent()
            assertEquals("first-frame release runs deferred maintenance promptly", 2, runs)

            assertNotNull(
                coordinator.eligibleColdStartMessageTarget(
                    target = target,
                    appLockRequired = false,
                    appLockScreenVisible = false,
                    appLockEvaluationPending = false,
                ),
            )
            assertNull(
                coordinator.eligibleColdStartMessageTarget(
                    target = target,
                    appLockRequired = true,
                    appLockScreenVisible = false,
                    appLockEvaluationPending = false,
                ),
            )
        }

    /** Cold-start notification bootstrap activates the tapped account without preloading any chat list. */
    @Test
    fun evalColdStartNotificationActivatesTargetAccountDirectly() =
        runBlocking {
            val presentedAccounts = CopyOnWriteArrayList<String>()
            val accounts =
                listOf(
                    evalAccount("account-a", "11".repeat(32)),
                    evalAccount("account-b", "22".repeat(32)),
                )
            NotificationBootstrapTestFixture(
                context = appContext,
                accounts = accounts,
                initialActiveAccountRef = "account-a",
                emitStartupNotification = false,
                onPresentedRows = { accountRef ->
                    presentedAccounts += accountRef
                    emptyList()
                },
            ).use { fixture ->
                val target = NotificationScenario.target(accountRef = "account-b", groupIdHex = "bb".repeat(32))
                fixture.appState.startNotificationRouteTrace(
                    requestId = 1L,
                    lifecycle = WarmResumeLifecycleClass.ColdProcessStart,
                    target = target,
                )
                val startMs = SystemClock.elapsedRealtime()
                fixture.bootstrap()
                val bootstrapMs = SystemClock.elapsedRealtime() - startMs
                println(
                    "EVAL_COLD_START: activeAccount=${fixture.appState.activeAccountRef} " +
                        "presentedAccounts=$presentedAccounts bootstrapMs=$bootstrapMs",
                )
                assertEquals(
                    "cold start must activate tapped account directly",
                    "account-b",
                    fixture.appState.activeAccountRef,
                )
                assertFalse("cold start must not preload previous account rows", "account-a" in presentedAccounts)
                assertFalse(
                    "target-first cold start must skip broad chat-list preload",
                    "account-b" in presentedAccounts,
                )
            }
        }

    /** Builds a two-message scripted timeline whose newest message is the notified one. */
    private fun evalScriptedTimeline() =
        ScriptedConversationLiveSubscriptions(
            timelineScripts =
                listOf(
                    ScriptedConversationTimelineSubscription(
                        timelinePage(
                            timelineRecord(ConversationTimelineTestIds.MESSAGE_A, 1uL, plaintext = "older"),
                            timelineRecord(ConversationTimelineTestIds.MESSAGE_B, 2uL, plaintext = "notified body"),
                        ),
                    ),
                ),
            group = conversationTimelineTestGroup(),
        )

    /** Builds a running, locally signed account summary with the given label and id. */
    private fun evalAccount(
        label: String,
        id: String,
    ) = AccountSummaryFfi(
        label = label,
        accountIdHex = id,
        running = true,
        signedOut = false,
        localSigning = true,
        externalSigning = false,
        unlinked = false,
    )

    /** Returns 1 when any node carries [tag] in the current frame, otherwise 0. */
    private fun countTag(tag: String): Int {
        val nodes = composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes()
        return if (nodes.isNotEmpty()) 1 else 0
    }

    /** Builds a bootstrap fixture whose FFI reads are slowed and counted in [counters]. */
    private fun createReceiveFixture(
        counters: ReceiveEvalCounters,
        groupId: String,
        messageId: String,
        row: ChatListRowFfi,
        record: TimelineMessageRecordFfi,
    ): NotificationBootstrapTestFixture =
        NotificationBootstrapTestFixture(
            context = appContext,
            accounts = listOf(evalAccount("account-a", "11".repeat(32))),
            initialActiveAccountRef = "account-a",
            groupIdHex = groupId,
            messageIdHex = messageId,
            previewText = "**hello** from eval",
            isDm = false,
            notificationUsersHaveDisplayNames = false,
            emitStartupNotification = false,
            onPresentedRows = { _ ->
                counters.presentedRows.incrementAndGet()
                Thread.sleep(15L)
                MarmotWindowTestFakes.windowSnapshot(ChatListViewFfi.CHATS, listOf(row)).rows
            },
            onChatListRow = { _, _ ->
                counters.chatRows.incrementAndGet()
                Thread.sleep(15L)
                row
            },
            onTimelineQuery = { _, query ->
                if (query.sender != null) {
                    counters.agentProbes.incrementAndGet()
                } else {
                    counters.timelinePages.incrementAndGet()
                }
                Thread.sleep(15L)
                TimelinePageFfi(listOf(record), hasMoreBefore = false, hasMoreAfter = false)
            },
            onDisplayName = { _, _ ->
                counters.displayNames.incrementAndGet()
                Thread.sleep(10L)
                "Alice"
            },
            notificationFirstPostTimingObserver = counters::recordEvent,
        )

    /** Counts FFI reads on the receive path and snapshots them when the first post is written. */
    private class ReceiveEvalCounters {
        val presentedRows = AtomicInteger(0)
        val presentedRowsAtFirstPost = AtomicInteger(-1)
        val chatRows = AtomicInteger(0)
        val timelinePages = AtomicInteger(0)
        val timelinePagesAtFirstPost = AtomicInteger(-1)
        val agentProbes = AtomicInteger(0)
        val displayNames = AtomicInteger(0)
        val events = CopyOnWriteArrayList<NotificationFirstPostTimingEvent>()

        /** Records a timing event and snapshots read counts when the first post is written. */
        fun recordEvent(event: NotificationFirstPostTimingEvent) {
            if (event.stage == NotificationFirstPostTimingStage.NotifyWritten) {
                presentedRowsAtFirstPost.compareAndSet(-1, presentedRows.get())
                timelinePagesAtFirstPost.compareAndSet(-1, timelinePages.get())
            }
            events += event
        }

        /** Returns the first recorded event for stage [s], or null. */
        fun stage(s: NotificationFirstPostTimingStage) = events.firstOrNull { it.stage == s }

        /** Clears all counters and events, for example after bootstrap reads. */
        fun reset() {
            presentedRows.set(0)
            presentedRowsAtFirstPost.set(-1)
            chatRows.set(0)
            timelinePages.set(0)
            timelinePagesAtFirstPost.set(-1)
            agentProbes.set(0)
            displayNames.set(0)
            events.clear()
        }
    }
}
