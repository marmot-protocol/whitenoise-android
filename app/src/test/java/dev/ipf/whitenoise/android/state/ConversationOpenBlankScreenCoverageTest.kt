package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.Looper
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ConversationAnchorKindFfi
import dev.ipf.marmotkit.ConversationAnchorOutcomeFfi
import dev.ipf.marmotkit.ConversationOpenReadStateFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.core.EMPTY_MARKDOWN_DOCUMENT
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.EVENT_ID
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.LOADED
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.NOTE
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.READ_BLOCK_SECONDS
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.describe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Invariant gate for #5641: opening a chat avoids blank-screen stalls by skipping redundant
 * `initializeChatReadState` RW transactions when the opened window already reports initialized read state,
 * keeping uninitialized read-state initialization off the initial publish path, scoping the initial event-card
 * pre-publish hold to viewport-near rows with a tight budget while warming off-screen cards in the background,
 * and isolating `MarmotMaintenanceLifecycle` onto `marmotTransferDispatcher` away from `marmotIoDispatcher`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ConversationOpenBlankScreenCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** An initialized window seeds `visitStartRead` directly and skips `initializeChatReadState` completely. */
    @Test
    fun initializedWindowOpenSkipsInitializeChatReadStateAndSeedsVisitStartRead() {
        val initCalls = AtomicInteger()
        withReadStateController(
            readState = readState(initialized = true, lastReadId = SAVED_READ_ID, lastReadAt = 200uL),
            initialChatListRow = null,
            onInit = {
                initCalls.incrementAndGet()
                null
            },
        ) { controller ->
            awaitMainCondition { controller.window.readySubscription != null && !controller.isLoading }
            assertEquals("initialized window must skip initializeChatReadState RW tx", 0, initCalls.get())
            assertEquals(VisitStartRead(SAVED_READ_ID, 200uL), controller.visitStartRead.value)
        }
    }

    /** A chat-list open with an initialized window skips `initializeChatReadState` and keeps its opening row cursor. */
    @Test
    fun initializedChatListOpenSkipsInitializeChatReadStateAndKeepsOpeningRowCursor() {
        val initCalls = AtomicInteger()
        val openingRow =
            notificationChatListRow().copy(lastReadMessageIdHex = SAVED_READ_ID, lastReadTimelineAt = 200uL)
        withReadStateController(
            readState = readState(initialized = true),
            initialChatListRow = openingRow,
            onInit = {
                initCalls.incrementAndGet()
                null
            },
        ) { controller ->
            awaitMainCondition { controller.window.readySubscription != null && !controller.isLoading }
            assertEquals("initialized window must skip initializeChatReadState RW tx", 0, initCalls.get())
            assertEquals(VisitStartRead(SAVED_READ_ID, 200uL), controller.visitStartRead.value)
        }
    }

    /** An uninitialized window still runs `initializeChatReadState` without blocking publish, readiness, or loading. */
    @Test
    fun uninitializedWindowOpenInitializesReadStateAsynchronouslyWithoutBlockingPublish() {
        assertAsyncReadStateInitialization(readState = readState(initialized = false))
    }

    /** Legacy subscriptions without a window frame still initialize read state off the publish critical path. */
    @Test
    fun legacySubscriptionWithoutWindowFrameInitializesReadStateAsynchronously() {
        assertAsyncReadStateInitialization(readState = null)
    }

    /** An old off-screen `nostr:` link buried in a 50-row page never holds the screen blank, and still warms. */
    @Test
    fun offscreenNostrLinkInFiftyRowPagePublishesImmediatelyAndWarmsInBackground() {
        val readEntered = CountDownLatch(1)
        val blocked = CountDownLatch(1)
        val rows = fiftyRowPageWithCardAt(cardIndex = 2)
        val visibleTailIds =
            rows.takeLast(INITIAL_PRESENTATION_EVENT_CARD_HOLD_WINDOW).mapTo(HashSet()) { it.messageIdHex }
        val fixture =
            EventCardConversationFixture(
                composeRule = composeRule,
                snapshotPage = timelinePage(*rows.toTypedArray()),
                cacheRead = {
                    readEntered.countDown()
                    blocked.await(READ_BLOCK_SECONDS, TimeUnit.SECONDS)
                },
            )
        try {
            // Only compose visible tail rows so the ordinary resolver cannot warm row #2 behind our back.
            fixture.composesRow = { it in visibleTailIds }
            fixture.compose()
            fixture.awaitIdleCondition {
                fixture.controller.hasPublishedAuthoritativeTimeline &&
                    fixture.controller.hasPreparedInitialPresentation
            }
            assertFalse(
                "off-screen card must not hold the initial page blank",
                fixture.controller.isHoldingInitialPageForEventCards,
            )
            assertEquals(FIFTY_ROWS, fixture.controller.timeline.size)
            fixture.awaitIdleCondition { readEntered.count == 0L }
            assertTrue("off-screen row must not have composed yet", fixture.composed.isEmpty())
            blocked.countDown()
            fixture.awaitIdleCondition { fixture.controller.eventCardSnapshots[CARD_STABLE_ID] != null }
            assertTrue("background warm must populate snapshot before composition", fixture.composed.isEmpty())
            fixture.composesRow = { true }
            fixture.awaitIdleCondition { fixture.composed.isNotEmpty() }
            assertEquals(listOf("$LOADED $EVENT_ID"), fixture.composed.map(::describe).distinct())
        } finally {
            blocked.countDown()
            fixture.close()
        }
    }

    /** A card far from the first-unread anchor does not hold the initial page blank. */
    @Test
    fun firstUnreadAnchorDoesNotHoldForFarOffscreenCard() {
        val blocked = CountDownLatch(1)
        val fixture = unreadAnchorFixture(cardIndex = 2, anchorIndex = UNREAD_ANCHOR_INDEX, blocked = blocked)
        try {
            fixture.compose()
            fixture.awaitIdleCondition {
                fixture.controller.hasPublishedAuthoritativeTimeline &&
                    fixture.controller.hasPreparedInitialPresentation
            }
            assertFalse(
                "card 23 rows away from the unread anchor must not hold the page blank",
                fixture.controller.isHoldingInitialPageForEventCards,
            )
        } finally {
            blocked.countDown()
            fixture.close()
        }
    }

    /** A card near the first-unread anchor still warms under the bounded pre-publish hold. */
    @Test
    fun firstUnreadAnchorHoldsForCardNearTheAnchor() {
        val blocked = CountDownLatch(1)
        val fixture = unreadAnchorFixture(cardIndex = 24, anchorIndex = UNREAD_ANCHOR_INDEX, blocked = blocked)
        try {
            fixture.compose()
            fixture.awaitIdleCondition { fixture.controller.isHoldingInitialPageForEventCards }
            assertFalse(fixture.controller.hasPublishedAuthoritativeTimeline)
            blocked.countDown()
            fixture.awaitIdleCondition { fixture.controller.hasPublishedAuthoritativeTimeline }
        } finally {
            blocked.countDown()
            fixture.close()
        }
    }

    /** The initial pre-publish event-card hold stays tightly bounded so cold reads never blank-screen for 1 second. */
    @Test
    fun initialEventCardHoldBudgetIsTightlyBoundedAboveProfileBudget() {
        val profileBudget = INITIAL_PRESENTATION_PROFILE_WARM_BUDGET_MILLIS
        val cardBudget = INITIAL_PRESENTATION_EVENT_CARD_WARM_BUDGET_MILLIS
        assertTrue(
            "initial card hold budget must exceed the profile warm budget ($profileBudget ms)",
            cardBudget > profileBudget,
        )
        assertTrue(
            "initial card hold budget must stay <= 250 ms, was $cardBudget ms",
            cardBudget <= MAX_INITIAL_CARD_HOLD_BUDGET_MILLIS,
        )
    }

    /** Maintenance pause/resume runs on `marmotTransferDispatcher` and never blocks or uses `marmotIoDispatcher`. */
    @Test
    fun maintenanceLifecycleRunsOnTransferDispatcherWhileMarmotIoIsBlocked() =
        runBlocking {
            val ioExecutor = Executors.newSingleThreadExecutor { Thread(it, IO_THREAD) }
            val transferExecutor = Executors.newSingleThreadExecutor { Thread(it, TRANSFER_THREAD) }
            val pauseEntered = CountDownLatch(1)
            val resumeEntered = CountDownLatch(1)
            val ioBlocked = CountDownLatch(1)
            val releaseIo = CountDownLatch(1)
            val recordedThreads = Collections.synchronizedList(mutableListOf<Pair<String, String>>())
            val appState =
                maintenanceIsolationAppState(
                    ioExecutor = ioExecutor,
                    transferExecutor = transferExecutor,
                    pauseEntered = pauseEntered,
                    resumeEntered = resumeEntered,
                    ioBlocked = ioBlocked,
                    releaseIo = releaseIo,
                    recordedThreads = recordedThreads,
                )
            val ioBlocker =
                launch(Dispatchers.Default) {
                    appState.marmotIo { parseMarkdown("block io lane") }
                }
            try {
                assertTrue("marmotIo lane must be occupied", ioBlocked.await(5, TimeUnit.SECONDS))
                withTimeout(5_000) {
                    appState.setAppInForeground(false, dismissRetainedVisibleConversation = false)
                    assertTrue(
                        "pauseMaintenance must not wait for occupied marmotIo",
                        pauseEntered.await(5, TimeUnit.SECONDS),
                    )
                    appState.setAppInForeground(true, dismissRetainedVisibleConversation = false)
                    assertTrue(
                        "resumeMaintenance must not wait for occupied marmotIo",
                        resumeEntered.await(5, TimeUnit.SECONDS),
                    )
                }
                assertEquals(listOf("pause", "resume"), recordedThreads.map { it.first })
                assertTrue(
                    "maintenance calls must execute on transfer thread, got $recordedThreads",
                    recordedThreads.all { (_, thread) -> thread.substringBefore(" @") == TRANSFER_THREAD },
                )
                assertNotNull(appState.maintenanceLifecycle)
            } finally {
                releaseIo.countDown()
                withContext(NonCancellable) {
                    withTimeoutOrNull(5_000) { ioBlocker.join() } ?: ioBlocker.cancel()
                }
                shutdownQuietly(ioExecutor)
                shutdownQuietly(transferExecutor)
            }
        }

    /** A stalled maintenance call on `marmotTransferDispatcher` never blocks foreground `marmotIo` reads. */
    @Test
    fun stalledMaintenanceOnTransferLaneNeverBlocksMarmotIo() =
        runBlocking {
            val ioExecutor = Executors.newSingleThreadExecutor { Thread(it, IO_THREAD) }
            val transferExecutor = Executors.newSingleThreadExecutor { Thread(it, TRANSFER_THREAD) }
            val pauseEntered = CountDownLatch(1)
            val releasePause = CountDownLatch(1)
            val appState =
                maintenanceIsolationAppState(
                    ioExecutor = ioExecutor,
                    transferExecutor = transferExecutor,
                    pauseEntered = pauseEntered,
                    resumeEntered = CountDownLatch(1),
                    ioBlocked = CountDownLatch(1),
                    releaseIo = CountDownLatch(1),
                    recordedThreads = Collections.synchronizedList(mutableListOf()),
                    releasePause = releasePause,
                )
            try {
                appState.setAppInForeground(false, dismissRetainedVisibleConversation = false)
                assertTrue("pauseMaintenance must occupy transfer lane", pauseEntered.await(5, TimeUnit.SECONDS))
                val parsed = withTimeout(2_000) { appState.marmotIo { parseMarkdown("foreground open read") } }
                assertFalse(parsed.truncated)
            } finally {
                releasePause.countDown()
                shutdownQuietly(ioExecutor)
                shutdownQuietly(transferExecutor)
            }
        }

    /** Structural guard keeping read-state reconciliation, viewport hold scoping, and transfer-lane wiring intact. */
    @Test
    fun structuralWiringPreservesNonBlockingOpenInvariants() {
        val subscriptions =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/ConversationControllerSubscriptions.kt")
        val initialSnapshot = subscriptions.functionBody("publishInitialTimelineSnapshot")
        assertTrue(
            "publishInitialTimelineSnapshot must delegate to reconcileInitialReadState",
            "reconcileInitialReadState(account, timelineStream)" in initialSnapshot,
        )
        assertFalse(
            "publishInitialTimelineSnapshot must not await initializeReadState synchronously",
            "initializeReadState(account)" in initialSnapshot,
        )
        val timelinePage =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/ConversationControllerTimelinePage.kt")
        val holdBody = timelinePage.functionBody("markPagePublishedUnlessHeldForEventCards")
        assertTrue(
            "event-card hold must inspect only viewport-near hold candidates",
            "initialPresentationEventCardHoldRecords(" in holdBody,
        )
        assertFalse(
            "event-card hold must not scan the entire 50-row page",
            "records.any(::mayRenderNostrEventCard)" in holdBody,
        )
        val appState = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppState.kt")
        assertTrue(appState.contains("newMaintenanceLifecycle(marmotTransferDispatcher,"))
        assertFalse(appState.contains("newMaintenanceLifecycle(marmotIoDispatcher,"))
    }

    /** Verifies blocked `initializeChatReadState` runs in the background without stalling open readiness. */
    private fun assertAsyncReadStateInitialization(readState: ConversationOpenReadStateFfi?) {
        val initStarted = CountDownLatch(1)
        val releaseInit = CountDownLatch(1)
        val initCalls = AtomicInteger()
        val row = notificationChatListRow().copy(lastReadMessageIdHex = SAVED_READ_ID, lastReadTimelineAt = 200uL)
        withReadStateController(
            readState = readState,
            initialChatListRow = null,
            onInit = {
                initCalls.incrementAndGet()
                initStarted.countDown()
                awaitLatchQuietly(releaseInit)
                row
            },
            onCleanup = releaseInit::countDown,
        ) { controller ->
            awaitMainCondition {
                controller.hasPublishedAuthoritativeTimeline &&
                    controller.window.readySubscription != null &&
                    !controller.isLoading
            }
            assertTrue("background initializeChatReadState must start", initStarted.await(5, TimeUnit.SECONDS))
            assertEquals("read state initialization must still be blocked while ready", 1L, releaseInit.count)
            releaseInit.countDown()
            awaitMainCondition { controller.visitStartRead.value != null }
            assertEquals(1, initCalls.get())
            assertEquals(VisitStartRead(SAVED_READ_ID, 200uL), controller.visitStartRead.value)
        }
    }

    /** Mounts a real controller backed by a scripted window carrying optional [readState] and runs [block]. */
    private fun withReadStateController(
        readState: ConversationOpenReadStateFfi?,
        initialChatListRow: ChatListRowFfi?,
        onInit: () -> ChatListRowFfi?,
        onCleanup: () -> Unit = {},
        block: (ConversationController) -> Unit,
    ) {
        val page = timelinePage(timelineRecord(SAVED_READ_ID, 200uL, plaintext = "hello"))
        val subscription =
            ScriptedConversationTimelineSubscription(page).apply {
                if (readState != null) {
                    val frame =
                        MarmotWindowTestFakes
                            .conversationFrame("Read state test")
                            .copy(readState = readState)
                    installedWindow = InstalledConversationWindow(page = page, frame = frame)
                }
            }
        val scripts = ScriptedConversationLiveSubscriptions(listOf(subscription), conversationTimelineTestGroup())
        val executor = Executors.newFixedThreadPool(4)
        val appState =
            conversationTimelineTestAppState(
                liveSubscriptions = scripts.subscriptions,
                marmotRuntime = AppMarmotRuntime("test-5641-read", readStateRuntime(onInit)),
                marmotIoDispatcher = executor.asCoroutineDispatcher(),
            )
        val controller =
            ConversationController(
                appState = appState,
                initialGroup = conversationTimelineTestGroup(),
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                initialChatListRow = initialChatListRow,
                groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                startOnConstruction = true,
            )
        try {
            block(controller)
        } finally {
            onCleanup()
            controller.onCleared()
            awaitOpenedTimelineSubscriptionsClosed(scripts)
            shutdownQuietly(executor)
        }
    }

    /** Builds a 50-row fixture anchored at `FIRST_UNREAD` ([anchorIndex]) with a single card at [cardIndex]. */
    private fun unreadAnchorFixture(
        cardIndex: Int,
        anchorIndex: Int,
        blocked: CountDownLatch,
    ): EventCardConversationFixture {
        val rows = fiftyRowPageWithCardAt(cardIndex)
        val page = timelinePage(*rows.toTypedArray())
        val frame =
            MarmotWindowTestFakes.conversationFrame("Unread anchor").copy(
                anchor =
                    ConversationAnchorOutcomeFfi(
                        ConversationAnchorKindFfi.FIRST_UNREAD,
                        anchorIndex.toUInt(),
                    ),
                readState =
                    readState(
                        initialized = true,
                        lastReadId = rows[anchorIndex - 1].messageIdHex,
                        lastReadAt = rows[anchorIndex - 1].timelineAt,
                        unreadCount = (FIFTY_ROWS - anchorIndex).toULong(),
                        firstUnreadId = rows[anchorIndex].messageIdHex,
                    ),
            )
        return EventCardConversationFixture(
            composeRule = composeRule,
            snapshotPage = page,
            cacheRead = { blocked.await(READ_BLOCK_SECONDS, TimeUnit.SECONDS) },
            initialWindowFrame = frame,
        )
    }

    /** Builds a `WhiteNoiseAppState` with distinct named IO and transfer executors for maintenance verification. */
    private fun maintenanceIsolationAppState(
        ioExecutor: java.util.concurrent.ExecutorService,
        transferExecutor: java.util.concurrent.ExecutorService,
        pauseEntered: CountDownLatch,
        resumeEntered: CountDownLatch,
        ioBlocked: CountDownLatch,
        releaseIo: CountDownLatch,
        recordedThreads: MutableList<Pair<String, String>>,
        releasePause: CountDownLatch? = null,
    ): WhiteNoiseAppState {
        val context: Context = ApplicationProvider.getApplicationContext()
        val account = stateBAccount(ConversationTimelineTestIds.ACCOUNT_REF, ConversationTimelineTestIds.ACCOUNT_ID)
        val marmot =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, args ->
                when (method.name.substringBefore('-')) {
                    "pauseMaintenance" -> {
                        recordedThreads += "pause" to Thread.currentThread().name
                        pauseEntered.countDown()
                        releasePause?.let(::awaitLatchQuietly)
                        Unit
                    }
                    "resumeMaintenance" -> {
                        recordedThreads += "resume" to Thread.currentThread().name
                        resumeEntered.countDown()
                        Unit
                    }
                    "parseMarkdown" -> {
                        if (releasePause == null) {
                            ioBlocked.countDown()
                            awaitLatchQuietly(releaseIo)
                        }
                        EMPTY_MARKDOWN_DOCUMENT
                    }
                    "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                    "equals" -> proxy === args?.firstOrNull()
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "MaintenanceIsolationMarmot"
                    else -> error("unexpected call: ${method.name}")
                }
            } as MarmotInterface
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(StateBNoDrafts),
            accountIdHexResolver = { account.accountIdHex },
            accounts = listOf(account),
            activeAccountRef = account.label,
            initialMarmotRuntime = AppMarmotRuntime("test-5641-maint", marmot),
            marmotIoDispatcher = ioExecutor.asCoroutineDispatcher(),
            marmotTransferDispatcher = transferExecutor.asCoroutineDispatcher(),
            preferences = context.getSharedPreferences("wn-5641-${UUID.randomUUID()}", Context.MODE_PRIVATE),
        )
    }

    /** Waits for [latch] up to [READ_BLOCK_SECONDS] without leaking [InterruptedException] across a JDK proxy. */
    private fun awaitLatchQuietly(latch: CountDownLatch) {
        try {
            latch.await(READ_BLOCK_SECONDS, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** Gracefully drains [executor] before forcing shutdown so in-flight proxy latches exit cleanly. */
    private fun shutdownQuietly(executor: java.util.concurrent.ExecutorService) {
        executor.shutdown()
        if (!executor.awaitTermination(5, TimeUnit.SECONDS)) executor.shutdownNow()
    }

    /** Builds one [ConversationOpenReadStateFfi] with sensible defaults for read-state tests. */
    private fun readState(
        initialized: Boolean,
        lastReadId: String? = null,
        lastReadAt: ULong? = null,
        unreadCount: ULong = 0uL,
        firstUnreadId: String? = null,
    ) = ConversationOpenReadStateFfi(
        initialized = initialized,
        lastReadMessageIdHex = lastReadId,
        lastReadTimelineAt = lastReadAt,
        manuallyMarkedUnread = false,
        unreadCount = unreadCount,
        unreadMentionCount = 0uL,
        firstUnreadMessageIdHex = firstUnreadId,
    )

    /** Builds a 50-row page where only [cardIndex] contains a public Nostr event link. */
    private fun fiftyRowPageWithCardAt(cardIndex: Int): List<TimelineMessageRecordFfi> =
        (0 until FIFTY_ROWS).map { index ->
            val id = (index + 1).toString(16).padStart(64, 'a')
            val text = if (index == cardIndex) "check nostr:$NOTE" else "plain message $index"
            timelineRecord(id, (index + 1).toULong(), plaintext = text)
        }

    /** Minimal runtime supporting `initializeChatReadState` and `cachedIdentityProjections` for read-state tests. */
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
                "toString" -> "ReadStateTestRuntime"
                else -> throw IllegalStateException("unexpected native call: ${method.name}")
            }
        } as MarmotInterface

    /** Idles Robolectric's main looper until [condition] holds without advancing its virtual clock. */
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
        val SAVED_READ_ID = "d9".repeat(32)
        val CARD_STABLE_ID = "event:$EVENT_ID"
        const val FIFTY_ROWS = 50
        const val UNREAD_ANCHOR_INDEX = 25
        const val MAX_INITIAL_CARD_HOLD_BUDGET_MILLIS = 250L
        const val WAIT_SECONDS = 10L
        const val IO_THREAD = "wn-5641-io"
        const val TRANSFER_THREAD = "wn-5641-transfer"
    }
}
