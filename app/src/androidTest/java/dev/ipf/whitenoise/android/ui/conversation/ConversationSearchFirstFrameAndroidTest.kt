package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.content.SharedPreferences
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationJumpOutcome
import dev.ipf.whitenoise.android.state.ConversationWindowUnchangedReason
import dev.ipf.whitenoise.android.state.HEADER_SHORTCUTS_SETTING
import dev.ipf.whitenoise.android.state.HeaderShortcut
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.SettingScope
import dev.ipf.whitenoise.android.state.TimelinePageOutcome
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.isLoadingOlder
import dev.ipf.whitenoise.android.state.notificationChatListRow
import dev.ipf.whitenoise.android.state.saveSetting
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.WindowInsetsSettleTracker
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubbleRowTestTag
import dev.ipf.whitenoise.android.ui.navigation.profileConversationOpenContext
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Observes the viewport on the real Android draw that first exposes a global search result. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class ConversationSearchFirstFrameAndroidTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun olderSearchHitIsVisibleInFirstTranscriptDraw() = assertFirstDrawAtHit(pauseDuringPlacement = false)

    @Test
    fun olderSearchHitSurvivesPauseDuringFirstPlacement() = assertFirstDrawAtHit(pauseDuringPlacement = true)

    /** A plain Profile Message open draws the conversation chrome while the first page is still held. */
    @Test
    fun profileMessageOpenDrawsChromeBeforeHistoryArrives() {
        val firstPageReply = CountDownLatch(1)
        val fixture = composeRule.runOnUiThread { OlderSearchHitFixture(firstPageReply = firstPageReply) }
        val mounted = mutableStateOf(true)
        val open = profileConversationOpenContext(null, previousFocusRequestId = 0L, existingDirectChat = true)
        try {
            composeRule.setContent {
                if (mounted.value) {
                    fixture.RenderConversation(
                        0.dp,
                        routeInMotion = false,
                        focusFromSearch = false,
                        chatListOpen = open.chatListOpen,
                    )
                }
            }
            composeRule.waitUntil(timeoutMillis = DRAW_TIMEOUT_MS) { fixture.firstPageRequested }
            composeRule.mainClock.advanceTimeBy(PROFILE_LOADER_GRACE_MS)
            awaitRootDraw(composeRule.activity, fixture)
            composeRule.onNodeWithTag(CONVERSATION_TOP_BAR_TAG).assertIsDisplayed()
            composeRule.onNode(hasSetTextAction()).assertIsDisplayed()
            composeRule.onNodeWithTag(CONVERSATION_INITIAL_LOADING_TEST_TAG).assertDoesNotExist()
            composeRule.onNodeWithTag(PerformanceTestTags.CONVERSATION_TRANSCRIPT_VISIBLE).assertDoesNotExist()
            composeRule.runOnUiThread { assertFalse(fixture.latestWindowReady) }

            firstPageReply.countDown()
            composeRule.waitUntil(timeoutMillis = DRAW_TIMEOUT_MS) { fixture.latestWindowReady }
            composeRule.waitUntil(timeoutMillis = DRAW_TIMEOUT_MS) {
                val viewport = fixture.viewport.get()
                viewport?.visibleItems?.any { it.key == "msg:${fixture.latestId}" } == true
            }
            composeRule
                .onNodeWithTag(messageBubbleRowTestTag(fixture.latestId), useUnmergedTree = true)
                .assertIsDisplayed()
        } finally {
            firstPageReply.countDown()
            composeRule.runOnUiThread {
                mounted.value = false
                fixture.controller.onCleared()
            }
        }
    }

    /** A roster profile jump shows the older message and consumes Back inside the conversation. */
    @Test
    fun profileJumpLandsOnOlderMessageAndBackReturnsToGroupDetails() {
        val fixture = composeRule.runOnUiThread { OlderSearchHitFixture() }
        val surface = ConversationSurfaceState(returnToGroupDetailsInitially = true)
        val leftConversation = AtomicBoolean()
        try {
            composeRule.waitUntil(timeoutMillis = DRAW_TIMEOUT_MS) { fixture.latestWindowReady }
            composeRule.runOnUiThread { ConversationTranscriptDrawProbe.observer = fixture::recordFirstDraw }
            composeRule.setContent {
                fixture.RenderConversation(0.dp, routeInMotion = false, surfaceState = surface) {
                    leftConversation.set(true)
                }
            }
            composeRule.waitUntil(timeoutMillis = DRAW_TIMEOUT_MS) { fixture.jumpRequested.isCompleted }
            fixture.jumpReply.complete(Unit)
            composeRule.waitUntil(timeoutMillis = DRAW_TIMEOUT_MS) { fixture.firstDraw.get() != null }
            val first = checkNotNull(fixture.firstDraw.get())
            assertTrue("older profile target must be visible", "msg:${fixture.targetId}" in first.visibleItemKeys)

            val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
            // UiDevice.pressBack() reports injection success, not the Back effect: retry only while it
            // reports failure, then wait for the group-details surface the consumed Back must show.
            var backDispatched = false
            composeRule.waitUntil(timeoutMillis = DRAW_TIMEOUT_MS) {
                val shown =
                    runCatching { composeRule.onNodeWithTag("chat_info.list").assertIsDisplayed() }.isSuccess
                if (!shown && !backDispatched) {
                    backDispatched = device.pressBack()
                }
                shown
            }
            composeRule.onNodeWithTag("chat_info.list").assertIsDisplayed()
            composeRule.runOnIdle {
                assertFalse(surface.returnToGroupDetailsOnBack.value)
                assertFalse(leftConversation.get())
            }
        } finally {
            composeRule.runOnUiThread {
                ConversationTranscriptDrawProbe.observer = null
                fixture.controller.onCleared()
                fixture.jumpReply.cancel()
            }
        }
    }

    /** Scrolling to older messages starts exactly one automatic request while the native reply is held. */
    @Test
    fun scrollingToTheOldestLoadedRowsRequestsAnAutomaticPage() {
        val fixture = composeRule.runOnUiThread { OlderSearchHitFixture() }
        val releasePage = CompletableDeferred<Unit>()
        try {
            composeRule.runOnUiThread { fixture.holdOlderReply(releasePage) }
            composeRule.waitUntil(timeoutMillis = DRAW_TIMEOUT_MS) { fixture.latestWindowReady }
            val oldestIndex = composeRule.runOnUiThread { fixture.controller.timeline.lastIndex }
            val prefetchIndex = oldestIndex - OLDER_PAGE_PREFETCH_ROWS
            composeRule.setContent { fixture.RenderConversation(0.dp, routeInMotion = false, focusFromSearch = false) }
            composeRule.waitUntil("the newest viewport to be measured", DRAW_TIMEOUT_MS) {
                fixture.viewport.get()?.let { it.visibleItems.isNotEmpty() && !it.canScrollBackward } == true
            }
            assertTrue(
                "the newest viewport starts outside the older prefetch range",
                fixture.oldestVisibleIndex < prefetchIndex,
            )
            assertEquals(0, fixture.olderPageRequests)

            composeRule
                .onNodeWithTag(PerformanceTestTags.CONVERSATION_TRANSCRIPT_VISIBLE)
                .performScrollToIndex(oldestIndex)

            composeRule.waitUntil("the viewport to reach the prefetch range and request history", DRAW_TIMEOUT_MS) {
                fixture.oldestVisibleIndex >= prefetchIndex && fixture.olderPageBlocked
            }
            assertEquals(1, fixture.olderPageRequests)
        } finally {
            composeRule.runOnUiThread {
                fixture.controller.onCleared()
                releasePage.complete(Unit)
            }
        }
    }

    /** A real Close tap restores the painted bookmark while the older page is still suspended. */
    @Test
    fun closingSearchReturnsToTheLoadedMessageWhileAnOlderPageIsInFlight() {
        val context = composeRule.activity
        val store = "search-return-${System.nanoTime()}"
        val fixture =
            composeRule.runOnUiThread {
                OlderSearchHitFixture(context.getSharedPreferences(store, Context.MODE_PRIVATE))
            }
        val releasePage = CompletableDeferred<Unit>()
        val window = composeRule.runOnUiThread { WindowInsetsSettleTracker.install(context) }
        try {
            runBlocking { withContext(Dispatchers.Main.immediate) { fixture.prepareSearchReturn(releasePage) } }
            composeRule.waitUntil(timeoutMillis = DRAW_TIMEOUT_MS) { fixture.latestWindowReady }
            composeRule.setContent { fixture.RenderConversation(0.dp, routeInMotion = false, focusFromSearch = false) }
            val transcript = composeRule.onNodeWithTag(PerformanceTestTags.CONVERSATION_TRANSCRIPT_VISIBLE)
            transcript.dragTowardOlderMessages()
            val saved = awaitSettledReadingAnchor(fixture)
            composeRule.onNodeWithTag(CONVERSATION_HEADER_SEARCH_TAG).performClick()
            composeRule.onNodeWithTag("conversation.searchField").assertExists()
            hideSearchKeyboard(window)
            // Move away from the bookmark without coupling the Close test to a particular search landing.
            transcript.dragTowardOlderMessages()
            awaitSettledReadingAnchor(fixture, otherThan = saved.messageId)
            composeRule.runOnUiThread { fixture.loadOlderPage() }
            composeRule.waitUntil(timeoutMillis = DRAW_TIMEOUT_MS) { fixture.olderPageBlocked }
            awaitSettledReadingAnchor(fixture, otherThan = saved.messageId)

            val closeDescription = context.getString(R.string.conversation_search_close)
            composeRule.onNodeWithContentDescription(closeDescription).performClick()
            composeRule.waitUntil(
                "the original reading row and offset to return while paging is held",
                DRAW_TIMEOUT_MS,
            ) {
                fixture.viewport
                    .get()
                    ?.settledReadingAnchor()
                    ?.let { it.messageId == saved.messageId && it.pixelOffset == saved.pixelOffset } == true
            }
            assertTrue(fixture.olderPageBlocked)
        } finally {
            composeRule.runOnUiThread {
                window.close()
                fixture.controller.onCleared()
                releasePage.complete(Unit)
            }
            context.deleteSharedPreferences(store)
        }
    }

    /** Moves across the mounted transcript without a fling to the edge of the loaded page. */
    private fun SemanticsNodeInteraction.dragTowardOlderMessages() =
        performTouchInput {
            swipeDown(startY = top + height * 0.25f, endY = top + height * 0.65f, durationMillis = 700L)
        }

    /** Holds Find open while the keyboard leaves and the window finishes resizing. */
    private fun hideSearchKeyboard(window: WindowInsetsSettleTracker) {
        composeRule.runOnUiThread {
            val decor = composeRule.activity.window.decorView
            checkNotNull(ViewCompat.getWindowInsetsController(decor)).hide(WindowInsetsCompat.Type.ime())
        }
        composeRule.waitUntil("the Find viewport to settle with the keyboard hidden", DRAW_TIMEOUT_MS) {
            composeRule.runOnUiThread(window::settled)
        }
    }

    /** Requires a durable reading position instead of a list move the coordinator never observed. */
    private fun awaitSettledReadingAnchor(
        fixture: OlderSearchHitFixture,
        otherThan: String? = null,
    ): ConversationScrollAnchor {
        var settled: ConversationScrollAnchor? = null
        val description =
            if (otherThan == null) "the reading anchor to settle" else "a different reading anchor to settle"
        composeRule.waitUntil(description, DRAW_TIMEOUT_MS) {
            val anchor = fixture.viewport.get()?.settledReadingAnchor()
            settled = anchor?.takeIf { it.messageId != otherThan }
            settled != null
        }
        return checkNotNull(settled)
    }

    /** Reports an anchor only after the coordinator and measured rows agree about it. */
    private fun ConversationViewportEvidence.settledReadingAnchor(): ConversationScrollAnchor? {
        val reading = mode as? ConversationScrollMode.ReadingHistory ?: return null
        return anchor.takeIf {
            it.messageId != null && reading.anchorMessageId == it.messageId && reading.pixelOffset == it.pixelOffset
        }
    }

    private fun assertFirstDrawAtHit(pauseDuringPlacement: Boolean) {
        val activity = composeRule.activity
        val fixture = composeRule.runOnUiThread { OlderSearchHitFixture() }
        val mounted = mutableStateOf(true)
        val routeInMotion = mutableStateOf(false)
        val searchChromeInset = mutableStateOf(240.dp)
        try {
            composeRule.waitUntil(timeoutMillis = DRAW_TIMEOUT_MS) { fixture.latestWindowReady }
            composeRule.runOnUiThread { ConversationTranscriptDrawProbe.observer = fixture::recordFirstDraw }
            composeRule.setContent {
                if (mounted.value) {
                    fixture.RenderConversation(searchChromeInset.value, routeInMotion.value)
                }
            }
            composeRule.waitUntil(timeoutMillis = DRAW_TIMEOUT_MS) { fixture.jumpRequested.isCompleted }
            awaitRootDraw(activity, fixture)
            assertTrue("the pinned target window still hides the transcript", fixture.firstDraw.get() == null)

            composeRule.runOnUiThread {
                routeInMotion.value = true
                fixture.jumpReply.complete(Unit)
            }
            composeRule.waitUntil(timeoutMillis = DRAW_TIMEOUT_MS) { fixture.targetWindowReady }
            awaitRootDraw(activity, fixture)
            assertTrue("the transcript stays hidden while the destination is moving", fixture.firstDraw.get() == null)

            if (pauseDuringPlacement) {
                composeRule.waitUntil(timeoutMillis = DRAW_TIMEOUT_MS) { fixture.placementActive.get() }
                composeRule.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
                composeRule.waitUntil(timeoutMillis = DRAW_TIMEOUT_MS) { !fixture.placementActive.get() }
                composeRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                composeRule.waitUntil(timeoutMillis = DRAW_TIMEOUT_MS) { fixture.placementActive.get() }
                assertTrue("the transcript stays hidden during restoration", fixture.firstDraw.get() == null)
            }

            // Let the measured viewport grow after the older page arrives, as when the search keyboard closes.
            composeRule.runOnUiThread {
                searchChromeInset.value = 0.dp
                routeInMotion.value = false
            }
            composeRule.waitUntil(timeoutMillis = DRAW_TIMEOUT_MS) { fixture.firstDraw.get() != null }
            val first = checkNotNull(fixture.firstDraw.get())
            assertTrue(
                "the first painted viewport must contain the older search hit",
                "msg:${fixture.targetId}" in first.visibleItemKeys,
            )
        } finally {
            composeRule.runOnUiThread {
                mounted.value = false
                ConversationTranscriptDrawProbe.observer = null
                fixture.controller.onCleared()
                fixture.jumpReply.cancel()
            }
        }
    }

    private fun awaitRootDraw(
        activity: ComponentActivity,
        fixture: OlderSearchHitFixture,
    ) {
        val drawsBeforeCheckpoint =
            composeRule.runOnUiThread {
                activity.window.decorView.invalidate()
                fixture.startedRootDraws
            }
        composeRule.waitUntil(timeoutMillis = DRAW_TIMEOUT_MS) {
            fixture.completedRootDraws.get() > drawsBeforeCheckpoint
        }
    }
}

private const val DRAW_TIMEOUT_MS = 10_000L
private const val PROFILE_LOADER_GRACE_MS = 1_500L

/** The recent page excludes the hit and the exact jump returns enough newer rows to require scrolling. */
private class OlderSearchHitFixture(
    preferences: SharedPreferences? = null,
    firstPageReply: CountDownLatch? = null,
) : ConversationScrollEvidenceSink {
    private val group = conversationTimelineTestGroup()
    private val members = conversationTimelineMemberSnapshot()
    private val rows =
        (1..53).map { index ->
            timelineRecord(index.toString(16).padStart(64, '0'), index.toULong(), "Fixture message $index")
        }
    val targetId = rows.first().messageIdHex
    val latestId = rows.last().messageIdHex
    val jumpRequested = CompletableDeferred<Unit>()
    val jumpReply = CompletableDeferred<Unit>()
    private val olderPage = TimelinePageOutcome.Advanced(timelinePage(*rows.toTypedArray()))
    private val window =
        ScriptedConversationTimelineSubscription(
            snapshotPage = timelinePage(*rows.takeLast(50).toTypedArray()).copy(hasMoreBefore = true),
            backwardsOutcomes =
                mutableListOf(TimelinePageOutcome.Unchanged(ConversationWindowUnchangedReason.NOT_READY, null)),
            jumpOutcomes = mutableListOf(ConversationJumpOutcome.Window(olderPage)),
        ).apply {
            beforeSnapshotReply = { firstPageReply?.await(2 * DRAW_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
            beforeJumpReply = {
                jumpRequested.complete(Unit)
                jumpReply.await()
            }
        }
    private val liveSubscriptions = ScriptedConversationLiveSubscriptions(listOf(window), group).subscriptions
    private val appState =
        conversationTimelineTestAppState(liveSubscriptions, preferences = preferences).also {
            WhiteNoiseAppState::class.java
                .getDeclaredMethod("setPhase", AppPhase::class.java)
                .apply { isAccessible = true }
                .invoke(it, AppPhase.Ready)
        }
    private val chatRow =
        notificationChatListRow().copy(
            lastMessage = null,
            unreadCount = 0uL,
            hasUnread = false,
            firstUnreadMessageIdHex = null,
        )
    private val chat = ChatListItem(group, null, null, 1, members, projection = chatRow)
    val controller =
        ConversationController(
            appState,
            group,
            initialMemberSnapshot = members,
            initialChatListRow = chatRow,
            groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
            startOnConstruction = true,
        )
    val latestWindowReady: Boolean
        get() =
            controller.hasPublishedAuthoritativeTimeline && !controller.isLoading && controller.timeline.isNotEmpty()
    val targetWindowReady: Boolean
        get() = controller.timeline.any { it.record.messageIdHex == targetId }
    val firstPageRequested: Boolean
        get() = window.snapshotCallCount > 0

    var startedRootDraws = 0
        private set
    val completedRootDraws = AtomicInteger()
    val firstDraw = AtomicReference<ConversationTranscriptDraw?>()
    val placementActive = AtomicBoolean()
    val viewport = AtomicReference<ConversationViewportEvidence>()
    val oldestVisibleIndex: Int
        get() =
            viewport
                .get()
                ?.visibleItems
                ?.lastOrNull { conversationAnchorMessageId(it.key) != null }
                ?.index ?: -1
    val olderPageRequests: Int get() = window.backwardsCallCount
    val olderPageBlocked: Boolean get() = controller.isLoadingOlder && olderPageRequests > 0

    /** Keeps an older-page request observable until the test releases the native reply. */
    fun holdOlderReply(release: CompletableDeferred<Unit>) {
        window.beforeBackwardsReply = { release.await() }
    }

    /** Holds the fixture's older-page response and exposes the real search shortcut in the header. */
    suspend fun prepareSearchReturn(release: CompletableDeferred<Unit>) {
        holdOlderReply(release)
        appState
            .saveSetting(HEADER_SHORTCUTS_SETTING, SettingScope.Device, listOf(HeaderShortcut.Search))
            .getOrThrow()
    }

    /** Starts a real controller page using the fixture's held native reply. */
    fun loadOlderPage() {
        CoroutineScope(Dispatchers.Main.immediate).launch { controller.loadOlderTimelinePage() }
    }

    /** Records the actual viewport and observes when the search-hit placement starts. */
    override fun onViewport(snapshot: ConversationViewportEvidence) {
        viewport.set(snapshot)
        val jump = snapshot.mode as? ConversationScrollMode.ProgrammaticJump
        placementActive.set(jump?.reason == ConversationScrollReason.FocusMessage && jump.targetMessageId == targetId)
    }

    override fun onWrite(write: ConversationScrollWriteEvidence) = Unit

    fun recordFirstDraw(frame: ConversationTranscriptDraw) {
        if (frame.controller === controller) firstDraw.compareAndSet(null, frame)
    }

    /** Mounts the real conversation surface with an optional search target and group-details return. */
    @Composable
    fun RenderConversation(
        searchChromeInset: Dp,
        routeInMotion: Boolean,
        surfaceState: ConversationSurfaceState? = null,
        focusFromSearch: Boolean = true,
        chatListOpen: Boolean = true,
        onBack: () -> Unit = {},
    ) {
        ObserveRootDraws()
        CompositionLocalProvider(LocalConversationScrollEvidenceSink provides this) {
            WhiteNoiseTheme {
                Box(Modifier.fillMaxSize().padding(bottom = searchChromeInset)) {
                    ConversationScreen(
                        appState = appState,
                        chat = chat,
                        controller = controller,
                        onBack = onBack,
                        surfaceState = surfaceState,
                        focusMessageId = targetId.takeIf { focusFromSearch },
                        focusFromSearch = focusFromSearch,
                        chatListOpen = chatListOpen,
                        routeTransitionInProgress = routeInMotion,
                    )
                }
            }
        }
    }

    @Composable
    private fun ObserveRootDraws() {
        val view = LocalView.current
        DisposableEffect(view) {
            val observer = view.viewTreeObserver
            val listener =
                ViewTreeObserver.OnDrawListener {
                    val drawNumber = ++startedRootDraws
                    val completed = ConversationTranscriptDrawProbe.beginRootDraw()
                    view.post {
                        completed?.invoke()
                        completedRootDraws.set(drawNumber)
                    }
                }
            observer.addOnDrawListener(listener)
            onDispose { if (observer.isAlive) observer.removeOnDrawListener(listener) }
        }
    }
}
