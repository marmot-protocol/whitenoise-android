package dev.ipf.whitenoise.android.state

import android.os.Looper
import android.os.SystemClock
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ConversationAnchorKindFfi
import dev.ipf.marmotkit.ConversationAnchorOutcomeFfi
import dev.ipf.marmotkit.ConversationOpenReadStateFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.EVENT_ID
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.LOADED
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.NOTE
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.READ_BLOCK_SECONDS
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.describe
import dev.ipf.whitenoise.android.ui.conversation.nostr.noteBech32
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Edge-case regressions for #5641: visible-read ordering behind pending initialization, canonical MDK anchor order
 * with timestamp inversions, mixed visible/off-screen card pages, pre-ready hold recalculation, window-to-legacy
 * reconnect, and live-only uninitialized first windows after a null snapshot.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ConversationOpenReadAndCardEdgeCasesTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** Cancels any coroutine launched on [mainScope] when a test finishes. */
    @After
    fun cancelScope() {
        mainScope.cancel()
    }

    /** Visible reads wait for pending `initializeChatReadState` even when a chat-list row seeded `visitStartRead`. */
    @Test
    fun visibleReadWaitsForPendingUninitializedReadStateEvenWithChatListRow() {
        val initEntered = CountDownLatch(1)
        val releaseInit = CountDownLatch(1)
        val events = Collections.synchronizedList(mutableListOf<String>())
        val openingRow = notificationChatListRow().copy(lastReadMessageIdHex = null, lastReadTimelineAt = null)
        val page =
            timelinePage(
                timelineRecord(OLDER_ID, 100uL, plaintext = "older"),
                timelineRecord(NEWER_ID, 200uL, plaintext = "newer"),
            )
        val subscription = scriptedWindowSubscription(page, "Uninit with row", uninitializedReadState())
        val scripts = ScriptedConversationLiveSubscriptions(listOf(subscription), conversationTimelineTestGroup())
        val executor = Executors.newFixedThreadPool(4)
        val runtime =
            orderCheckingReadRuntime(openingRow, events, initEntered, releaseInit)
        val appState =
            conversationTimelineTestAppState(
                liveSubscriptions = scripts.subscriptions,
                marmotRuntime = AppMarmotRuntime("test-5641-read-order", runtime),
                marmotIoDispatcher = executor.asCoroutineDispatcher(),
            )
        appState.setAppInForeground(true, dismissRetainedVisibleConversation = false)
        appState.setActiveConversationFromUi(
            ConversationTimelineTestIds.ACCOUNT_REF,
            ConversationTimelineTestIds.GROUP_ID,
        )
        val controller = openTestController(appState, initialChatListRow = openingRow)
        try {
            awaitMainCondition { controller.hasPublishedAuthoritativeTimeline && !controller.isLoading }
            assertTrue("background init must be running", initEntered.await(5, TimeUnit.SECONDS))
            var readFinished = false
            mainScope.launch {
                controller.markReadUpTo(OLDER_ID)
                readFinished = true
            }
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(PAST_VISIT_START_WAIT_MILLIS))
            assertFalse("markReadUpTo must remain gated past 5s while initialization is pending", readFinished)
            assertFalse(
                "markTimelineMessageRead must not overtake pending init past 5s",
                events.any { it.startsWith("mark-read:") },
            )
            releaseInit.countDown()
            awaitMainCondition { readFinished }
            assertEquals(listOf("init-start", "init-done", "mark-read:$OLDER_ID"), events)
        } finally {
            releaseInit.countDown()
            controller.onCleared()
            awaitOpenedTimelineSubscriptionsClosed(scripts)
            executor.shutdownNow()
        }
    }

    /** Visible reads still wait for a canceled native init after a terminal reconnect timeout exits `runReadScope`. */
    @Test
    fun visibleReadWaitsForCanceledInitDuringTerminalReconnectShutdown() {
        val initEntered = CountDownLatch(1)
        val releaseInit = CountDownLatch(1)
        val events = Collections.synchronizedList(mutableListOf<String>())
        val openingRow = notificationChatListRow().copy(lastReadMessageIdHex = null, lastReadTimelineAt = null)
        val page =
            timelinePage(
                timelineRecord(OLDER_ID, 100uL, plaintext = "older"),
                timelineRecord(NEWER_ID, 200uL, plaintext = "newer"),
            )
        val subscription = scriptedWindowSubscription(page, "Uninit reconnect", uninitializedReadState())
        val scripts = ScriptedConversationLiveSubscriptions(listOf(subscription), conversationTimelineTestGroup())
        val executor = Executors.newFixedThreadPool(4)
        val controller =
            openForegroundReadOrderController(
                liveSubscriptions = failSecondTimelineOpen(scripts),
                runtimeId = "test-5641-shutdown-read",
                openingRow = openingRow,
                events = events,
                initEntered = initEntered,
                releaseInit = releaseInit,
                executor = executor,
            )
        try {
            awaitMainCondition { controller.hasPublishedAuthoritativeTimeline && !controller.isLoading }
            assertTrue("background init must be running", initEntered.await(5, TimeUnit.SECONDS))
            subscription.endWindows()
            awaitMainCondition {
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(250L))
                controller.terminalLoadFailure
            }
            var readFinished = false
            mainScope.launch {
                controller.markReadUpTo(OLDER_ID)
                readFinished = true
            }
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(PAST_VISIT_START_WAIT_MILLIS))
            assertFalse("markReadUpTo must remain gated after canceled init shutdown", readFinished)
            assertFalse("markTimelineMessageRead must not overtake canceled init", events.any { it.startsWith("mark") })
            releaseInit.countDown()
            awaitMainCondition { readFinished }
            assertEquals(listOf("init-start", "init-done", "mark-read:$OLDER_ID"), events)
        } finally {
            releaseInit.countDown()
            controller.onCleared()
            awaitOpenedTimelineSubscriptionsClosed(scripts)
            executor.shutdownNow()
        }
    }

    /** Wraps [scripts] so the first timeline open succeeds and a reconnect attempt throws a terminal load timeout. */
    private fun failSecondTimelineOpen(scripts: ScriptedConversationLiveSubscriptions): ConversationLiveSubscriptions {
        val opens = AtomicInteger()
        return ConversationLiveSubscriptions(
            openTimeline = { acc, grp, lim ->
                if (opens.incrementAndGet() == 1) {
                    scripts.subscriptions.openTimeline(acc, grp, lim)
                } else {
                    throw ConversationInitialLoadTimeoutException()
                }
            },
            openGroupState = scripts.subscriptions.openGroupState,
        )
    }

    /** Opens a foreground controller wired to [orderCheckingReadRuntime] on [executor]. */
    @Suppress("LongParameterList")
    private fun openForegroundReadOrderController(
        liveSubscriptions: ConversationLiveSubscriptions,
        runtimeId: String,
        openingRow: ChatListRowFfi,
        events: MutableList<String>,
        initEntered: CountDownLatch,
        releaseInit: CountDownLatch,
        executor: java.util.concurrent.ExecutorService,
    ): ConversationController {
        val runtime = orderCheckingReadRuntime(openingRow, events, initEntered, releaseInit)
        val appState =
            conversationTimelineTestAppState(
                liveSubscriptions = liveSubscriptions,
                marmotRuntime = AppMarmotRuntime(runtimeId, runtime),
                marmotIoDispatcher = executor.asCoroutineDispatcher(),
            )
        appState.setAppInForeground(true, dismissRetainedVisibleConversation = false)
        appState.setActiveConversationFromUi(
            ConversationTimelineTestIds.ACCOUNT_REF,
            ConversationTimelineTestIds.GROUP_ID,
        )
        return openTestController(appState, initialChatListRow = openingRow)
    }

    /** Canonical MDK order is preserved under timestamp inversions for both `LATEST` tail and `MESSAGE` anchors. */
    @Test
    fun canonicalOrderWithTimestampInversionPreservesMdkTailAndAnchor() {
        // Canonical rows 0..48 have high timestamps 1_000..1_048; row 49 (canonical tail!) has inverted timestamp 10.
        val invertedTailId = "ff".repeat(32)
        val invertedAnchorId = "ee".repeat(32)
        val rows =
            (0 until FIFTY_ROWS).map { index ->
                when (index) {
                    25 -> timelineRecord(invertedAnchorId, 5uL, plaintext = "nostr:$NOTE")
                    49 -> timelineRecord(invertedTailId, 10uL, plaintext = "nostr:$NOTE")
                    else ->
                        timelineRecord(
                            (index + 1).toString(16).padStart(64, 'a'),
                            (1_000 + index).toULong(),
                            plaintext = "plain $index",
                        )
                }
            }
        val latestFrame =
            MarmotWindowTestFakes.conversationFrame("Inverted tail").copy(
                anchor = ConversationAnchorOutcomeFfi(ConversationAnchorKindFfi.LATEST, 49u),
            )
        val tailHold = initialPresentationEventCardHoldRecords(rows, latestFrame, chatListRow = null)
        assertTrue(
            "canonical tail row with inverted timestamp must stay in hold window",
            tailHold.any { it.messageIdHex == invertedTailId },
        )
        assertFalse("row 25 must stay outside tail hold window", tailHold.any { it.messageIdHex == invertedAnchorId })

        val messageFrame =
            MarmotWindowTestFakes.conversationFrame("Inverted anchor").copy(
                anchor = ConversationAnchorOutcomeFfi(ConversationAnchorKindFfi.MESSAGE, 25u),
            )
        val anchorHold = initialPresentationEventCardHoldRecords(rows, messageFrame, chatListRow = null)
        assertTrue(
            "canonical MESSAGE anchor at index 25 must stay in hold window",
            anchorHold.any { it.messageIdHex == invertedAnchorId },
        )
        val priorityOrder = initialPresentationEventCardOrder(rows, messageFrame, chatListRow = null)
        assertEquals(invertedAnchorId, rows.sortedWith(priorityOrder).first().messageIdHex)
    }

    /** A mixed page publishes its viewport card even while off-screen Markdown parsing and cache batches stall. */
    @Test
    fun mixedPagePublishesWhenViewportCardSettlesEvenWhileOffscreenBatchStalls() {
        val offscreenParseBlocked = CountDownLatch(1)
        val offscreenEntered = CountDownLatch(1)
        val offscreenBlocked = CountDownLatch(1)
        val reads = AtomicInteger()
        val offscreenCards =
            (1..20).map { index ->
                val eventId = index.toString(16).padStart(64, '1')
                timelineRecord(index.toString(16).padStart(64, 'b'), index.toULong(), "nostr:${noteBech32(eventId)}")
            }
        val plainMiddle =
            (21..49).map { index ->
                timelineRecord(index.toString(16).padStart(64, 'c'), index.toULong(), "plain $index")
            }
        val viewportCard = timelineRecord(NEWER_ID, 50uL, "nostr:$NOTE")
        val allRows = offscreenCards + plainMiddle + viewportCard
        val viewportIds =
            allRows.takeLast(INITIAL_PRESENTATION_EVENT_CARD_HOLD_WINDOW).mapTo(HashSet()) { it.messageIdHex }
        val fixture =
            EventCardConversationFixture(
                composeRule = composeRule,
                snapshotPage = timelinePage(*allRows.toTypedArray()),
                parseMarkdownHook = { text ->
                    if (text == offscreenCards.first().plaintext) {
                        offscreenParseBlocked.await(READ_BLOCK_SECONDS, TimeUnit.SECONDS)
                    }
                },
                cacheRead = {
                    if (reads.incrementAndGet() >= 2) {
                        offscreenEntered.countDown()
                        offscreenBlocked.await(READ_BLOCK_SECONDS, TimeUnit.SECONDS)
                    }
                },
            )
        try {
            fixture.composesRow = { it in viewportIds }
            fixture.compose()
            fixture.awaitIdleCondition { fixture.openedWithACard() }
            assertFalse(fixture.controller.isHoldingInitialPageForEventCards)
            assertEquals(listOf("$LOADED $EVENT_ID"), fixture.composed.map(::describe).distinct())
            assertEquals("off-screen Markdown parse must still be stalled at publish", 1L, offscreenParseBlocked.count)
            offscreenParseBlocked.countDown()
            fixture.awaitIdleCondition { offscreenEntered.count == 0L }
            assertEquals("off-screen batch must still be blocked after publish", 1L, offscreenBlocked.count)
        } finally {
            offscreenParseBlocked.countDown()
            offscreenBlocked.countDown()
            fixture.close()
        }
    }

    /** A pre-ready replacement without viewport-near cards clears an earlier page's event-card hold immediately. */
    @Test
    fun preReadyReplacementWithoutNearCardsReleasesEarlierHoldImmediately() {
        val blocked = CountDownLatch(1)
        val initialCard = timelineRecord(NEWER_ID, 50uL, plaintext = "nostr:$NOTE")
        val replacementRows =
            (0 until FIFTY_ROWS).map { index ->
                val id = (index + 1).toString(16).padStart(64, 'd')
                val text = if (index == 1) "nostr:$NOTE" else "plain replacement $index"
                timelineRecord(id, (index + 1).toULong(), plaintext = text)
            }
        val fixture =
            EventCardConversationFixture(
                composeRule = composeRule,
                snapshotPage = timelinePage(initialCard),
                cacheRead = { blocked.await(READ_BLOCK_SECONDS, TimeUnit.SECONDS) },
            )
        try {
            fixture.composesRow = { it == replacementRows.last().messageIdHex }
            fixture.compose()
            fixture.awaitIdleCondition { fixture.controller.isHoldingInitialPageForEventCards }
            assertFalse(fixture.controller.hasPublishedAuthoritativeTimeline)
            val heldAtMs = SystemClock.uptimeMillis()
            fixture.timelineScript.emitWindow(timelinePage(*replacementRows.toTypedArray()))
            fixture.awaitIdleCondition {
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(8L))
                fixture.controller.hasPublishedAuthoritativeTimeline &&
                    !fixture.controller.isHoldingInitialPageForEventCards
            }
            val elapsedMs = SystemClock.uptimeMillis() - heldAtMs
            assertTrue(
                "replacement must release the hold well before the card budget (took ${elapsedMs}ms)",
                elapsedMs < INITIAL_PRESENTATION_EVENT_CARD_WARM_BUDGET_MILLIS,
            )
            assertEquals(FIFTY_ROWS, fixture.controller.timeline.size)
        } finally {
            blocked.countDown()
            fixture.close()
        }
    }

    /** Reconnecting from an initialized window to a legacy subscription without a frame still runs initialization. */
    @Test
    fun windowToLegacyReconnectDoesNotReusePreviousHandleInitializedFrame() {
        val initCalls = AtomicInteger()
        val page = timelinePage(timelineRecord(NEWER_ID, 200uL, plaintext = "hello"))
        val first = scriptedWindowSubscription(page, "Initialized", initializedReadState())
        val legacyReplacement = ScriptedConversationTimelineSubscription(page)
        val scripts =
            ScriptedConversationLiveSubscriptions(listOf(first, legacyReplacement), conversationTimelineTestGroup())
        val executor = Executors.newFixedThreadPool(2)
        val appState =
            conversationTimelineTestAppState(
                liveSubscriptions = scripts.subscriptions,
                marmotRuntime =
                    AppMarmotRuntime(
                        "test-5641-reconnect",
                        readStateRuntime {
                            initCalls.incrementAndGet()
                            null
                        },
                    ),
                marmotIoDispatcher = executor.asCoroutineDispatcher(),
            )
        val controller = openTestController(appState)
        try {
            awaitMainCondition { controller.window.readySubscription === first }
            assertEquals("initialized window must skip init", 0, initCalls.get())
            first.endWindows()
            awaitMainCondition {
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(250L))
                controller.window.readySubscription === legacyReplacement && initCalls.get() >= 1
            }
            assertEquals("legacy fallback after window disconnect must run init", 1, initCalls.get())
        } finally {
            controller.onCleared()
            awaitOpenedTimelineSubscriptionsClosed(scripts)
            executor.shutdownNow()
        }
    }

    /** A live-only uninitialized first window after a null snapshot schedules read-state initialization. */
    @Test
    fun liveOnlyUninitializedFirstWindowAfterNullSnapshotSchedulesInitialization() {
        val initCalls = AtomicInteger()
        val page = timelinePage(timelineRecord(NEWER_ID, 200uL, plaintext = "live first"))
        val subscription = ScriptedConversationTimelineSubscription(snapshotPage = null)
        val scripts = ScriptedConversationLiveSubscriptions(listOf(subscription), conversationTimelineTestGroup())
        val executor = Executors.newFixedThreadPool(2)
        val appState =
            conversationTimelineTestAppState(
                liveSubscriptions = scripts.subscriptions,
                marmotRuntime =
                    AppMarmotRuntime(
                        "test-5641-null-snapshot",
                        readStateRuntime {
                            initCalls.incrementAndGet()
                            notificationChatListRow().copy(lastReadMessageIdHex = NEWER_ID, lastReadTimelineAt = 200uL)
                        },
                    ),
                marmotIoDispatcher = executor.asCoroutineDispatcher(),
            )
        val controller =
            ConversationController(
                appState = appState,
                initialGroup = conversationTimelineTestGroup(),
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                startOnConstruction = true,
            )
        try {
            awaitMainCondition { subscription.nextWindowCallCount >= 1 }
            subscription.installedWindow =
                InstalledConversationWindow(
                    page = page,
                    frame =
                        MarmotWindowTestFakes.conversationFrame("Live uninit").copy(
                            readState = uninitializedReadState(),
                        ),
                )
            subscription.emitWindow(page)
            awaitMainCondition {
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(8L))
                controller.window.readySubscription === subscription &&
                    initCalls.get() == 1 &&
                    controller.visitStartRead.value == VisitStartRead(NEWER_ID, 200uL)
            }
        } finally {
            controller.onCleared()
            awaitOpenedTimelineSubscriptionsClosed(scripts)
            executor.shutdownNow()
        }
    }

    /** Builds an initialized [ConversationOpenReadStateFfi] pointing at [NEWER_ID]. */
    private fun initializedReadState() =
        ConversationOpenReadStateFfi(
            initialized = true,
            lastReadMessageIdHex = NEWER_ID,
            lastReadTimelineAt = 200uL,
            manuallyMarkedUnread = false,
            unreadCount = 0uL,
            unreadMentionCount = 0uL,
            firstUnreadMessageIdHex = null,
        )

    /** Builds a scripted timeline subscription with an installed window frame carrying [readState]. */
    private fun scriptedWindowSubscription(
        page: dev.ipf.marmotkit.TimelinePageFfi,
        title: String,
        readState: ConversationOpenReadStateFfi,
    ) = ScriptedConversationTimelineSubscription(page).apply {
        installedWindow =
            InstalledConversationWindow(
                page = page,
                frame = MarmotWindowTestFakes.conversationFrame(title).copy(readState = readState),
            )
    }

    /** Starts a [ConversationController] against [appState] for read-state edge-case tests. */
    private fun openTestController(
        appState: WhiteNoiseAppState,
        initialChatListRow: ChatListRowFfi? = null,
    ) = ConversationController(
        appState = appState,
        initialGroup = conversationTimelineTestGroup(),
        initialMemberSnapshot = conversationTimelineMemberSnapshot(),
        initialChatListRow = initialChatListRow,
        groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
        startOnConstruction = true,
    )

    /** Runtime recording exact call order between `initializeChatReadState` and `markTimelineMessageRead`. */
    private fun orderCheckingReadRuntime(
        openingRow: ChatListRowFfi,
        events: MutableList<String>,
        initEntered: CountDownLatch,
        releaseInit: CountDownLatch,
    ): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, args ->
            when (method.name.substringBefore('-')) {
                "initializeChatReadState" -> {
                    events += "init-start"
                    initEntered.countDown()
                    try {
                        releaseInit.await(READ_BLOCK_SECONDS, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                    events += "init-done"
                    openingRow.copy(lastReadMessageIdHex = NEWER_ID, lastReadTimelineAt = 200uL)
                }
                "markTimelineMessageRead" -> {
                    events += "mark-read:${args!![2]}"
                    openingRow.copy(lastReadMessageIdHex = NEWER_ID, lastReadTimelineAt = 200uL)
                }
                "cachedIdentityProjections" -> emptyList<Any>()
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "OrderCheckingReadRuntime"
                else -> throw IllegalStateException("unexpected call: ${method.name}")
            }
        } as MarmotInterface

    /** Builds an uninitialized [ConversationOpenReadStateFfi] for read-state tests. */
    private fun uninitializedReadState() =
        ConversationOpenReadStateFfi(
            initialized = false,
            lastReadMessageIdHex = null,
            lastReadTimelineAt = null,
            manuallyMarkedUnread = false,
            unreadCount = 0uL,
            unreadMentionCount = 0uL,
            firstUnreadMessageIdHex = null,
        )

    /** Minimal runtime answering `initializeChatReadState` for read-state edge-case tests. */
    private fun readStateRuntime(onInit: () -> ChatListRowFfi?): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, args ->
            when (method.name.substringBefore('-')) {
                "initializeChatReadState" -> onInit()
                "cachedIdentityProjections" -> emptyList<Any>()
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "ReadStateEdgeRuntime"
                else -> throw IllegalStateException("unexpected call: ${method.name}")
            }
        } as MarmotInterface

    /** Idles Robolectric's main looper until [condition] holds without advancing virtual time. */
    private fun awaitMainCondition(condition: () -> Boolean) {
        val looper = shadowOf(Looper.getMainLooper())
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (!condition()) {
            looper.idle()
            if (System.nanoTime() > deadline) throw AssertionError("Condition timed out")
            Thread.sleep(1)
        }
        looper.idle()
    }

    private companion object {
        val OLDER_ID = "11".repeat(32)
        val NEWER_ID = "22".repeat(32)
        const val FIFTY_ROWS = 50
        const val PAST_VISIT_START_WAIT_MILLIS = 6_000L
        const val WAIT_SECONDS = 10L
    }
}
