package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MESSAGE_EDIT_EVENT_KIND
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.TimelinePageOutcome
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

@PullRequestDeviceSmoke
class ConversationBoundedScrollTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Forward pages containing only edits must not consume the next request while the list stands still. */
    @Test
    fun manualScrollContinuesThroughHiddenNewerPages() {
        val records = forwardPagingRecords()
        val forwardPages: List<TimelinePageOutcome> =
            (2 * FORWARD_PAGE_SIZE..records.size step FORWARD_PAGE_SIZE).map { end ->
                val start = (end - FORWARD_WINDOW_SIZE).coerceAtLeast(0)
                val page = timelinePage(*records.subList(start, end).toTypedArray())
                TimelinePageOutcome.Advanced(page.copy(hasMoreBefore = start > 0, hasMoreAfter = end < records.size))
            }
        val window =
            ScriptedConversationTimelineSubscription(
                snapshotPage = timelinePage(*records.take(FORWARD_PAGE_SIZE).toTypedArray()).copy(hasMoreAfter = true),
                forwardsOutcomes = forwardPages.toMutableList(),
            )
        val releaseFinalPage = CompletableDeferred<Unit>()
        window.beforeForwardsReply = {
            if (window.forwardsCallCount == forwardPages.size) releaseFinalPage.await()
        }
        val group = conversationTimelineTestGroup()
        val live = ScriptedConversationLiveSubscriptions(listOf(window), group)
        val appState = conversationTimelineTestAppState(live.subscriptions)
        val controller =
            composeRule.runOnUiThread {
                ConversationController(
                    appState,
                    group,
                    initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                    groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                    startOnConstruction = true,
                )
            }
        val anchored = ConversationSeededTailState(initialTimelineAnchored = false, initialCommitted = true)
        try {
            composeRule.setContent { ForwardPagingFixtureList(controller, anchored) }
            composeRule.waitUntil(10_000) {
                composeRule.runOnUiThread { controller.hasMoreAfterTimeline }
            }
            val list = composeRule.onNodeWithTag("forward-list")
            list.performScrollToIndex(35)
            composeRule.runOnIdle { anchored.initialTimelineAnchored.value = true }
            composeRule.waitForIdle()
            assertEquals(0, window.forwardsCallCount)
            list.performScrollToIndex(0)
            composeRule.waitUntil(10_000) { window.forwardsCallCount >= forwardPages.size }
            composeRule.onNodeWithTag("msg:${records[FORWARD_PAGE_SIZE - 1].messageIdHex}").assertIsDisplayed()
            releaseFinalPage.complete(Unit)
            composeRule.waitUntil(10_000) {
                composeRule.runOnUiThread { !controller.hasMoreAfterTimeline }
            }
            list.performScrollToIndex(0)
            composeRule.onNodeWithTag("msg:${records.last().messageIdHex}").assertIsDisplayed()
            assertEquals(forwardPages.size, window.forwardsCallCount)
            assertEquals(0, window.jumpCallCount)
        } finally {
            composeRule.runOnUiThread { controller.onCleared() }
            releaseFinalPage.complete(Unit)
        }
    }

    /** A tap with an unread count reaches the bottom of an oversized latest row on the next frame. */
    @Test
    fun newestTapReachesPhysicalEdgeOnTheNextFrame() {
        lateinit var listState: LazyListState
        composeRule.setContent {
            WhiteNoiseTheme {
                listState = rememberLazyListState(initialFirstVisibleItemIndex = 5)
                val coordinator =
                    remember(listState) { ConversationScrollCoordinator(LazyListConversationScrollWriter(listState)) }
                val scope = rememberCoroutineScope()
                Column {
                    ConversationJumpToNewestButton(
                        unreadIncomingCount = 127,
                        onClick = {
                            scope.launch {
                                coordinator.jumpToNewestEdge(
                                    placeTail = { place ->
                                        place()
                                        true
                                    },
                                    resolveTailIndex = { 0 },
                                )
                            }
                        },
                    )
                    LazyColumn(state = listState, reverseLayout = true, modifier = Modifier.height(240.dp)) {
                        items(ITEM_COUNT, key = { it }) { index ->
                            val height = if (index % 9 == 0) 320 else 40
                            Text(
                                "Message $index",
                                Modifier.fillMaxWidth().height(height.dp).testTag("newest-row-$index"),
                            )
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val label = context.getString(R.string.jump_to_newest)
        composeRule.onNode(hasContentDescription(label, substring = true)).performClick()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithTag("newest-row-0").assertIsDisplayed()
        composeRule.runOnIdle {
            assertEquals(0, listState.firstVisibleItemIndex)
            assertEquals(0, listState.firstVisibleItemScrollOffset)
            assertFalse(listState.canScrollBackward)
        }
    }

    /** A distant mention is shown on the next frame without composing the intervening mixed-height rows. */
    @Test
    @Suppress("LongMethod") // The real tap and the bounded composition checks use the same mounted list.
    fun unreadEndMentionReachesTheTargetOnTheNextFrameWithoutComposingHistory() {
        val composed = Collections.synchronizedSet(mutableSetOf<Int>())
        val reached = AtomicBoolean(false)
        val target = 8
        val clearancePx = 36
        lateinit var listState: LazyListState
        composeRule.setContent {
            WhiteNoiseTheme {
                listState = rememberLazyListState(initialFirstVisibleItemIndex = 90)
                val viewport = remember(listState) { ConversationTimelineViewport(listState) }
                val coordinator =
                    remember(listState) { ConversationScrollCoordinator(LazyListConversationScrollWriter(listState)) }
                val scope = rememberCoroutineScope()
                Column {
                    ConversationJumpToMentionButton(count = 1, onClick = {
                        scope.launch {
                            reached.set(
                                coordinator.jumpToMentionReadingStart(
                                    targetMessageId = "message-$target",
                                    resolveTargetIndex = { target },
                                    readLayout = { index ->
                                        viewport.readingStartLayout(index).copy(topClearancePx = clearancePx)
                                    },
                                ),
                            )
                        }
                    })
                    LazyColumn(state = listState, reverseLayout = true, modifier = Modifier.height(240.dp)) {
                        items(ITEM_COUNT, key = { it }) { index ->
                            SideEffect { composed += index }
                            val height = if (index % 9 == 0) 320 else 40
                            Text(
                                "Message $index",
                                Modifier.fillMaxWidth().height(height.dp).testTag("mention-row-$index"),
                            )
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
        val initial = synchronized(composed) { composed.toSet() }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val label = context.getString(R.string.conversation_jump_to_mention)
        composeRule.onNode(hasContentDescription(label, substring = true)).performTouchInput { click() }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithTag("mention-row-$target").assertIsDisplayed()
        composeRule.runOnIdle {
            val layout = listState.layoutInfo
            val row = layout.visibleItemsInfo.first { it.index == target }
            val clearance = layout.viewportEndOffset - row.offset - row.size
            assertTrue("first-frame reading clearance was $clearance", clearance in clearancePx - 1..clearancePx + 1)
        }
        composeRule.mainClock.autoAdvance = true
        composeRule.waitUntil(5_000) { reached.get() }
        composeRule.runOnIdle {
            val newRows = synchronized(composed) { composed.toSet() - initial }
            assertTrue("only the bounded target region is composed: $newRows", newRows.all { it in 0..30 })
            assertTrue(newRows.size < 40)
        }
    }

    /**
     * A notification for an older retained message lands on its beginning in one hidden write, composing
     * only the target region instead of the history between the tail and that message.
     */
    @Test
    @Suppress("LongMethod") // One real-list setup shares its composition tracking with the bounded-region assertions.
    fun notificationLandingOnAnOlderTargetKeepsCompositionBoundedAndStartsAtTheTop() {
        val composed = Collections.synchronizedSet(mutableSetOf<Int>())
        val finished = AtomicBoolean(false)
        val placed = AtomicBoolean(false)
        lateinit var coordinator: ConversationScrollCoordinator
        lateinit var listState: LazyListState
        lateinit var scope: CoroutineScope
        composeRule.setContent {
            listState = rememberLazyListState()
            coordinator =
                remember(listState) { ConversationScrollCoordinator(LazyListConversationScrollWriter(listState)) }
            scope = rememberCoroutineScope()
            LazyColumn(
                state = listState,
                reverseLayout = true,
                modifier = Modifier.height(240.dp).testTag("landing-list"),
            ) {
                items((0 until ITEM_COUNT).toList(), key = { it }) { index ->
                    SideEffect { composed += index }
                    val height = if (index == TARGET_INDEX) 480 else 40
                    Text("Message $index", Modifier.fillMaxWidth().height(height.dp).testTag("landing-row-$index"))
                }
            }
        }
        composeRule.waitForIdle()
        val initial = synchronized(composed) { composed.toSet() }
        composeRule.runOnIdle {
            scope.launch {
                val result =
                    coordinator.commitInitialReadingStartAnchor(
                        targetMessageId = "message-$TARGET_INDEX",
                        resultingMode = ConversationScrollMode.ReadingHistory("message-$TARGET_INDEX", 0),
                        probe =
                            ConversationReadingStartProbe(
                                resolveTargetIndex = { TARGET_INDEX },
                                readLayout = { index ->
                                    val layout = listState.layoutInfo
                                    ConversationMentionJumpLayout(
                                        layout.viewportEndOffset,
                                        layout.visibleItemsInfo.firstOrNull { it.index == index }?.size,
                                    )
                                },
                                traceSections = false,
                            ),
                    )
                placed.set(result.reached)
                finished.set(true)
            }
        }
        composeRule.waitUntil(5_000) { finished.get() }
        composeRule.waitForIdle()
        val listTop =
            composeRule
                .onNodeWithTag("landing-list")
                .getUnclippedBoundsInRoot()
                .top.value
        val rowTop =
            composeRule
                .onNodeWithTag("landing-row-$TARGET_INDEX")
                .getUnclippedBoundsInRoot()
                .top.value
        assertEquals(listTop, rowTop, 1f)
        composeRule.runOnIdle {
            val newRows = synchronized(composed) { composed.toSet() - initial }
            assertTrue(placed.get())
            val boundedTargetWindow = (TARGET_INDEX - 20)..(TARGET_INDEX + 20)
            assertTrue(
                "only the bounded target region is composed: $newRows",
                newRows.all { it in boundedTargetWindow },
            )
            assertTrue(newRows.size < 40)
        }
    }

    /** Accepted sends from far history compose only the destination viewport, never intervening rows. */
    @Test
    fun acceptedSendFromFarHistorySnapsWithoutComposingInterveningRows() {
        val composed = Collections.synchronizedSet(mutableSetOf<Int>())
        val finished = AtomicBoolean(false)
        lateinit var coordinator: ConversationScrollCoordinator
        lateinit var listState: LazyListState
        lateinit var scope: CoroutineScope
        composeRule.setContent {
            listState = rememberLazyListState(initialFirstVisibleItemIndex = TARGET_INDEX)
            coordinator =
                remember(listState) {
                    ConversationScrollCoordinator(
                        LazyListConversationScrollWriter(listState),
                        ConversationScrollMode.ReadingHistory("message-$TARGET_INDEX", 0),
                    )
                }
            scope = rememberCoroutineScope()
            LazyColumn(state = listState, reverseLayout = true, modifier = Modifier.height(240.dp)) {
                items((0 until ITEM_COUNT).toList(), key = { it }) { index ->
                    SideEffect { composed += index }
                    Text("Message $index", Modifier.fillMaxWidth().height(40.dp).testTag("send-row-$index"))
                }
            }
        }
        composeRule.waitForIdle()
        val initial = synchronized(composed) { composed.toSet() }
        composeRule.runOnIdle {
            scope.launch {
                assertTrue(coordinator.revealSentAtLiveTail(resolveTailIndex = { 0 }))
                finished.set(true)
            }
        }
        composeRule.waitUntil(5_000) { finished.get() }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("send-row-0").assertIsDisplayed()
        composeRule.runOnIdle {
            val newRows = synchronized(composed) { composed.toSet() - initial }
            assertEquals(0, listState.firstVisibleItemIndex)
            assertFalse(listState.canScrollBackward)
            assertTrue(coordinator.isFollowingTail)
            assertTrue(newRows.isNotEmpty())
            assertTrue("only the newest viewport is composed: $newRows", newRows.all { it in 0..20 })
            assertTrue(newRows.size < 40)
        }
    }

    @Test
    fun farJumpDoesNotComposeTheInterveningHistoryAndSettlesAtTheTarget() {
        val composedIndices = Collections.synchronizedSet(mutableSetOf<Int>())
        val jumpFinished = AtomicBoolean(false)
        val jumpCompleted = AtomicBoolean(false)
        lateinit var coordinator: ConversationScrollCoordinator
        lateinit var listState: LazyListState
        lateinit var scope: CoroutineScope

        composeRule.setContent {
            listState = rememberLazyListState()
            coordinator =
                remember(listState) {
                    ConversationScrollCoordinator(LazyListConversationScrollWriter(listState))
                }
            scope = rememberCoroutineScope()
            LazyColumn(
                state = listState,
                modifier = Modifier.height(240.dp),
            ) {
                items((0 until ITEM_COUNT).toList(), key = { it }) { index ->
                    SideEffect { composedIndices += index }
                    Text(
                        text = "Message $index",
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .height(40.dp)
                                .testTag("row-$index"),
                    )
                }
            }
        }
        composeRule.waitForIdle()
        val initiallyComposed = synchronized(composedIndices) { composedIndices.toSet() }

        composeRule.runOnIdle {
            scope.launch {
                jumpCompleted.set(
                    coordinator.programmaticJump(
                        targetMessageId = "message-$TARGET_INDEX",
                        reason = ConversationScrollReason.Search,
                    ) {
                        animateScrollToItem(TARGET_INDEX)
                    },
                )
                jumpFinished.set(true)
            }
        }
        composeRule.waitUntil(timeoutMillis = 5_000) { jumpFinished.get() }
        composeRule.waitForIdle()

        assertBoundedJumpResult(
            listState = listState,
            jumpCompleted = jumpCompleted,
            initiallyComposed = initiallyComposed,
            composedIndices = composedIndices,
        )
    }

    private fun assertBoundedJumpResult(
        listState: LazyListState,
        jumpCompleted: AtomicBoolean,
        initiallyComposed: Set<Int>,
        composedIndices: Set<Int>,
    ) {
        composeRule.onNodeWithTag("row-$TARGET_INDEX").assertIsDisplayed()
        composeRule.runOnIdle {
            val newlyComposed = synchronized(composedIndices) { composedIndices.toSet() - initiallyComposed }
            val boundedTargetWindow = (TARGET_INDEX - 20)..(TARGET_INDEX + 20)
            assertTrue("the coordinator command was cancelled", jumpCompleted.get())
            assertEquals(TARGET_INDEX, listState.firstVisibleItemIndex)
            assertEquals(0, listState.firstVisibleItemScrollOffset)
            assertFalse("no rows were composed for the jump", newlyComposed.isEmpty())
            assertTrue(
                "bounded jump composed rows outside $boundedTargetWindow: $newlyComposed",
                newlyComposed.all { it in boundedTargetWindow },
            )
            assertTrue("bounded jump composed ${newlyComposed.size} new rows", newlyComposed.size < 40)
        }
    }

    /** Mounts the conversation paging effect on a reversed list that measures each publication. */
    @Composable
    private fun ForwardPagingFixtureList(
        controller: ConversationController,
        anchored: ConversationSeededTailState,
    ) {
        val listState = rememberLazyListState()
        val viewport = remember(listState) { ConversationTimelineViewport(listState) }
        val coordinator =
            remember(listState) { ConversationScrollCoordinator(LazyListConversationScrollWriter(listState)) }
        val publication = controller.timeline
        val rows = publication.filter(::conversationTimelineRowVisible)
        LaunchedEffect(controller, viewport) {
            collectNewerPagingRequests(viewport, controller, anchored, coordinator)
        }
        LazyColumn(
            state = listState,
            reverseLayout = true,
            modifier =
                Modifier
                    .height(240.dp)
                    .testTag("forward-list")
                    .measureConversationTimelinePadding(viewport, 0.dp, 0.dp, publication),
        ) {
            items(rows.size, key = { rows[rows.lastIndex - it].presentationId }) { index ->
                val row = rows[rows.lastIndex - index]
                Text(
                    row.record.plaintext.orEmpty(),
                    Modifier
                        .height(40.dp)
                        .testTag(row.presentationId),
                )
            }
        }
    }

    /** Only the first page and the final record contribute visible rows. */
    private fun forwardPagingRecords(): List<TimelineMessageRecordFfi> =
        (1..FORWARD_FIXTURE_SIZE).map { number ->
            val row = timelineRecord(number.toString(16).padStart(64, '0'), number.toULong(), "Message $number")
            if (number in (FORWARD_PAGE_SIZE + 1) until FORWARD_FIXTURE_SIZE) {
                row.copy(kind = MESSAGE_EDIT_EVENT_KIND)
            } else {
                row
            }
        }

    private companion object {
        const val FORWARD_FIXTURE_SIZE = 300
        const val FORWARD_PAGE_SIZE = 50
        const val FORWARD_WINDOW_SIZE = 200
        const val ITEM_COUNT = 2_000
        const val TARGET_INDEX = 1_900
    }
}
