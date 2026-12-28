package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.MouseButton
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AnchoredDragSelectionTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test fun anchoredRangeGrowsShrinksAndTransfersAcrossAnchor() {
        val ids = listOf("a", "b", "c", "d", "e")
        val eligible = ids.toSet()
        assertEquals(setOf("c", "d", "e"), anchoredDragSelection(ids, eligible, "c", "e"))
        assertEquals(setOf("c", "d"), anchoredDragSelection(ids, eligible, "c", "d"))
        assertEquals(setOf("a", "b", "c"), anchoredDragSelection(ids, eligible, "c", "a"))
    }

    @Test fun anchoredRangeSkipsIneligibleRowsWithoutBreakingTheInterval() {
        val ids = listOf("a", "system", "b", "deleted", "c")
        assertEquals(setOf("a", "b", "c"), anchoredDragSelection(ids, setOf("a", "b", "c"), "a", "c"))
        assertTrue(anchoredDragSelection(ids, setOf("a", "b", "c"), "system", "c").isEmpty())
    }

    @Test fun endpointAndAutoScrollStayBoundedAtViewportEdges() {
        val visible = listOf(DragSelectionVisibleItem("a", 0f, 40f), DragSelectionVisibleItem("b", 40f, 90f))
        assertEquals("a", dragSelectionEndpoint(visible, -20f))
        assertEquals("b", dragSelectionEndpoint(visible, 55f))
        assertEquals("b", dragSelectionEndpoint(visible, 120f))
        assertEquals(-12f, dragSelectionAutoScrollDelta(0f, 0f, 100f, 20f, 12f))
        assertEquals(0f, dragSelectionAutoScrollDelta(50f, 0f, 100f, 20f, 12f))
        assertEquals(12f, dragSelectionAutoScrollDelta(100f, 0f, 100f, 20f, 12f))
    }

    /** Native reversed offsets resolve rows at both padded viewport edges after a resize. */
    @Test fun reverseLazyListEndpointFollowsPaddedPhysicalRowsAfterViewportShrinks() {
        val ids = listOf("newest", "middle", "oldest")
        val listState = LazyListState()
        val height = mutableStateOf(300.dp)
        val rowBounds = mutableMapOf<String, Rect>()
        var viewportBounds: Rect? = null
        composeRule.setContent {
            LazyColumn(
                state = listState,
                reverseLayout = true,
                contentPadding = PaddingValues(top = 24.dp, bottom = 32.dp),
                modifier =
                    Modifier
                        .size(width = 240.dp, height = height.value)
                        .onGloballyPositioned { viewportBounds = it.boundsInWindow() },
            ) {
                items(ids, key = { it }) { id ->
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(72.dp)
                            .onGloballyPositioned { rowBounds[id] = it.boundsInWindow() },
                    )
                }
            }
        }

        fun assertPhysicalEndpoints() {
            composeRule.runOnIdle {
                val viewport = checkNotNull(viewportBounds)
                val layout = listState.layoutInfo
                assertTrue(layout.beforeContentPadding > 0)
                val visible =
                    layout.visibleItemsInfo.map {
                        DragSelectionVisibleItem(it.key as String, it.offset.toFloat(), (it.offset + it.size).toFloat())
                    }
                var sampledRows = 0
                visible.forEach { item ->
                    val bounds = checkNotNull(rowBounds[item.key])
                    val visibleTop = maxOf(bounds.top, viewport.top)
                    val visibleBottom = minOf(bounds.bottom, viewport.bottom)
                    if (visibleBottom - visibleTop <= 4f) return@forEach
                    sampledRows++
                    listOf(visibleTop + 2f, visibleBottom - 2f).forEach { pointerY ->
                        assertEquals(
                            item.key,
                            reverseLazyListDragSelectionEndpoint(
                                visibleItems = visible,
                                pointerWindowY = pointerY,
                                viewportWindowTop = viewport.top,
                                viewportHeight = layout.viewportSize.height - layout.beforeContentPadding,
                            ),
                        )
                    }
                }
                assertTrue(sampledRows >= 2)
            }
        }
        assertPhysicalEndpoints()
        composeRule.runOnIdle { height.value = 250.dp }
        composeRule.waitForIdle()
        assertPhysicalEndpoints()
    }

    @Test fun autoScrollBandsDoNotOverlapInShortViewports() {
        assertEquals(-4f, dragSelectionAutoScrollDelta(10f, 0f, 30f, 20f, 12f))
        assertEquals(0f, dragSelectionAutoScrollDelta(15f, 0f, 30f, 20f, 12f))
        assertEquals(4f, dragSelectionAutoScrollDelta(20f, 0f, 30f, 20f, 12f))
    }

    /** A nested clickable retains primary taps, while the message row owns a stationary secondary click. */
    @Test fun secondaryClicksReachTheRowWhilePrimaryClicksReachTheChild() {
        var secondaryClicks = 0
        var primaryClicks = 0
        var holds = 0
        composeRule.setContent {
            Box(
                Modifier.longPressOrVerticalDrag(
                    onLongPressStart = { holds++ },
                    onLongPressRelease = {},
                    onDragStart = {},
                    onDrag = { false },
                    onDragEnd = {},
                    onGestureCancel = {},
                    onSecondaryClick = { secondaryClicks++ },
                ),
            ) {
                Box(
                    Modifier
                        .size(200.dp)
                        .testTag("clickable-child")
                        .clickable { primaryClicks++ },
                )
            }
        }

        val child = composeRule.onNodeWithTag("clickable-child")
        child.performMouseInput { click() }
        child.performMouseInput { rightClick() }
        child.performMouseInput {
            moveTo(center)
            press(MouseButton.Secondary)
            moveTo(centerRight)
            release(MouseButton.Secondary)
        }
        composeRule.runOnIdle {
            assertEquals(1, primaryClicks)
            assertEquals(1, secondaryClicks)
            assertEquals(0, holds)
        }
        listOf(MouseButton.Secondary to MouseButton.Primary, MouseButton.Primary to MouseButton.Secondary)
            .forEach { (first, second) ->
                child.performMouseInput {
                    moveTo(center)
                    press(first)
                    press(second)
                    release(second)
                    release(first)
                }
            }
        val previousPrimaryClicks = composeRule.runOnIdle { primaryClicks }
        child.performMouseInput { click() }
        composeRule.runOnIdle {
            assertEquals(previousPrimaryClicks + 1, primaryClicks)
            assertEquals(1, secondaryClicks)
            assertEquals(0, holds)
        }
    }

    @Test fun completedHoldOpensActionButVerticalDragSuppressesIt() {
        var longPresses = 0
        var dragStarts = 0
        var dragMoves = 0
        var dragEnds = 0
        composeRule.setContent {
            Box(
                Modifier
                    .size(200.dp)
                    .testTag("gesture-target")
                    .longPressOrVerticalDrag(
                        onLongPressRelease = { longPresses++ },
                        onDragStart = { dragStarts++ },
                        onDrag = {
                            dragMoves++
                            true
                        },
                        onDragEnd = { dragEnds++ },
                        onGestureCancel = {},
                    ),
            )
        }
        composeRule.onNodeWithTag("gesture-target").performTouchInput {
            down(center)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            up()
        }
        composeRule.waitForIdle()
        assertEquals(1, longPresses)
        composeRule.onNodeWithTag("gesture-target").performTouchInput {
            down(center)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            moveTo(Offset(center.x, center.y + viewConfiguration.touchSlop + 24f))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(1, longPresses)
        assertEquals(1, dragStarts)
        assertTrue(dragMoves >= 1)
        assertEquals(1, dragEnds)
    }

    @Test fun movingRowUnderStationaryHoldDoesNotStartRangeSelection() {
        verifyHoldAcrossRowMovement(moveFinger = false)
    }

    @Test fun fingerMovementAfterRowMovesStillStartsRangeSelection() {
        verifyHoldAcrossRowMovement(moveFinger = true)
    }

    @Test fun stationarySecondaryClickSurvivesRowMovement() {
        val rowOffset = mutableStateOf(100.dp)
        var secondaryClicks = 0
        composeRule.setContent {
            Box(Modifier.size(400.dp).testTag("stationary-window")) {
                Box(
                    Modifier
                        .offset(y = rowOffset.value)
                        .size(200.dp)
                        .longPressOrVerticalDrag(
                            onLongPressRelease = {},
                            onDragStart = {},
                            onDrag = { false },
                            onDragEnd = {},
                            onGestureCancel = {},
                            onSecondaryClick = { secondaryClicks++ },
                        ),
                )
            }
        }
        val window = composeRule.onNodeWithTag("stationary-window")
        window.performMouseInput {
            moveTo(Offset(width / 4f, height / 2f))
            press(MouseButton.Secondary)
        }
        composeRule.runOnIdle { rowOffset.value = 40.dp }
        window.performMouseInput { release(MouseButton.Secondary) }
        composeRule.runOnIdle { assertEquals(1, secondaryClicks) }
    }

    private fun verifyHoldAcrossRowMovement(moveFinger: Boolean) {
        val rowOffset = mutableStateOf(100.dp)
        var dragStarts = 0
        var releases = 0
        composeRule.setContent {
            Box(Modifier.size(400.dp).testTag("stationary-window")) {
                Box(
                    Modifier
                        .offset(y = rowOffset.value)
                        .size(200.dp)
                        .longPressOrVerticalDrag(
                            onLongPressRelease = { releases++ },
                            onDragStart = { dragStarts++ },
                            onDrag = { true },
                            onDragEnd = {},
                            onGestureCancel = {},
                        ),
                )
            }
        }
        composeRule.onNodeWithTag("stationary-window").performTouchInput {
            down(Offset(width / 4f, height / 2f))
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            moveBy(Offset.Zero)
        }
        composeRule.runOnIdle { rowOffset.value = 40.dp }
        composeRule.onNodeWithTag("stationary-window").performTouchInput { moveBy(Offset.Zero) }
        composeRule.runOnIdle { assertEquals(0, dragStarts) }
        composeRule.onNodeWithTag("stationary-window").performTouchInput {
            if (moveFinger) moveBy(Offset(0f, viewConfiguration.touchSlop + 24f))
            up()
        }
        composeRule.runOnIdle {
            assertEquals(if (moveFinger) 1 else 0, dragStarts)
            assertEquals(if (moveFinger) 0 else 1, releases)
        }
    }

    @Test fun verticalDriftWithinTheAnchorStillResolvesAsAStationaryAction() {
        var longPresses = 0
        var cancels = 0
        composeRule.setContent {
            Box(
                Modifier
                    .size(200.dp)
                    .testTag("anchor-only-target")
                    .longPressOrVerticalDrag(
                        onLongPressRelease = { longPresses++ },
                        onDragStart = {},
                        onDrag = { false },
                        onDragEnd = {},
                        onGestureCancel = { cancels++ },
                    ),
            )
        }
        composeRule.onNodeWithTag("anchor-only-target").performTouchInput {
            down(center)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            moveTo(Offset(center.x, center.y + viewConfiguration.touchSlop + 24f))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(1, longPresses)
        assertEquals(1, cancels)
    }

    @Test fun rangeGestureSurvivesAutoScrollPastItsOriginUntilRelease() {
        var dragEnds = 0
        var cancels = 0
        val ids = (0 until 30).toList()
        composeRule.setContent {
            val listState = rememberLazyListState()
            LazyColumn(
                state = listState,
                modifier = Modifier.size(width = 240.dp, height = 180.dp).testTag("range-list"),
            ) {
                items(ids, key = { it }) { id ->
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(60.dp)
                            .testTag("range-row-$id")
                            .longPressOrVerticalDrag(
                                onLongPressRelease = {},
                                onDragStart = {},
                                onDrag = {
                                    // Model the screen-owned edge auto-scroll loop:
                                    // move the viewport far enough that the gesture's
                                    // originating row would normally be disposed.
                                    listState.requestScrollToItem(20)
                                    true
                                },
                                onDragEnd = { dragEnds++ },
                                onGestureCancel = { cancels++ },
                            ),
                    )
                }
            }
        }
        composeRule.onNodeWithTag("range-row-0").performTouchInput {
            down(center)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            moveTo(Offset(center.x, center.y + viewConfiguration.touchSlop + 24f))
        }
        composeRule.waitForIdle()
        // The viewport moved, but the lazy item remains composed because the
        // active pointer pinned it. Its coroutine can therefore observe release.
        composeRule.onNodeWithTag("range-row-0").assertExists()
        composeRule.onNodeWithTag("range-list").performTouchInput { up() }
        composeRule.waitForIdle()
        assertEquals(1, dragEnds)
        assertEquals(0, cancels)
        composeRule.onNodeWithTag("range-row-0").assertDoesNotExist()
    }

    @Test fun navigationDisposalTerminatesAnActiveRangeWithoutPhantomState() {
        val showList = mutableStateOf(true)
        var dragActive = false
        var dragEnds = 0
        var cancels = 0
        composeRule.setContent {
            Box(Modifier.size(width = 240.dp, height = 180.dp).testTag("range-screen")) {
                if (showList.value) {
                    LazyColumn(Modifier.matchParentSize()) {
                        items((0 until 10).toList(), key = { it }) { id ->
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(60.dp)
                                    .testTag("cancel-row-$id")
                                    .longPressOrVerticalDrag(
                                        onLongPressRelease = {},
                                        onDragStart = { dragActive = true },
                                        onDrag = { true },
                                        onDragEnd = {
                                            dragActive = false
                                            dragEnds++
                                        },
                                        onGestureCancel = {
                                            dragActive = false
                                            cancels++
                                        },
                                    ),
                            )
                        }
                    }
                }
            }
        }
        composeRule.onNodeWithTag("cancel-row-0").performTouchInput {
            down(center)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            moveTo(Offset(center.x, center.y + viewConfiguration.touchSlop + 24f))
        }
        composeRule.runOnIdle {
            assertEquals(0, dragEnds)
            assertEquals(0, cancels)
            assertTrue(dragActive)
            showList.value = false
        }
        composeRule.waitForIdle()
        assertEquals(1, dragEnds + cancels)
        assertEquals(false, dragActive)
        // Finish the test input stream after the detached row has retired its
        // own state; no callback should be delivered a second time.
        composeRule.onNodeWithTag("range-screen").performTouchInput { up() }
        composeRule.waitForIdle()
        assertEquals(1, dragEnds + cancels)
    }
}
