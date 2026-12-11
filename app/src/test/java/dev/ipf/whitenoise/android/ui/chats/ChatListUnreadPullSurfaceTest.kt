package dev.ipf.whitenoise.android.ui.chats

import android.os.Looper
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ChatListUnreadPullSurfaceTest {
    @get:Rule val rule = createComposeRule()

    @Test fun resistanceNeverOutrunsFingerAtAnyDensityAndRemainsBounded() {
        listOf(72f, 216f).forEach { threshold ->
            listOf(0.01f, 0.1f, 0.5f, 1f, 2f, 100f).forEach { ratio ->
                val displacement = unreadPullDisplacement(ratio, threshold)
                assertTrue(displacement > 0f)
                assertTrue(displacement < ratio * threshold)
                assertTrue(displacement < threshold * 1.5f)
            }
        }
    }

    @Test fun actualRowsFollowBothDownwardTogglesWithOneHapticEach() {
        val unread = mutableStateOf(false)
        var haptics = 0
        var toggles = 0
        rule.setUiOtherContent {
            CompositionLocalProvider(
                LocalHapticFeedback provides
                    object : HapticFeedback {
                        override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                            haptics++
                        }
                    },
            ) {
                Box(Modifier.size(300.dp, 500.dp)) {
                    ChatListUnreadPullSurface(unread.value, true, true, { true }, {
                        unread.value = it
                        toggles++
                    }) { PinnedRows(unread.value) }
                }
            }
        }
        rule.onNodeWithTag("chats.unread_filter").assertDoesNotExist()
        repeat(2) { direction ->
            val before = top("row.0")
            val boundaryAtRest = boundaryBelowFirstRow()
            rule.onNodeWithTag("chats.unread_surface").performTouchInput {
                down(Offset(width / 2f, height * 0.3f))
                moveBy(Offset(0f, 40f))
            }
            val moved = top("row.0")
            assertTrue(moved > before)
            assertTrue(moved - before < 40f)
            assertEquals(direction, toggles)
            val boundaryFrom = boundaryBelowFirstRow()
            assertEquals("the pull must not double-translate the boundary", boundaryAtRest, boundaryFrom, 0.5f)
            val samples = releasePullAndSampleBoundary(boundaryFrom)
            assertEquals(direction + 1, toggles)
            assertEquals(direction + 1, haptics)
            assertEquals(direction == 0, unread.value)
            assertBoundaryTravelled(samples)
            assertSettledPinnedSlot(unread.value)
        }
    }

    /** Completes the pull past the threshold and samples the boundary every frame until the rows settle. */
    private fun releasePullAndSampleBoundary(boundaryFrom: Float): List<Float> {
        rule.mainClock.autoAdvance = false
        rule.onNodeWithTag("chats.unread_surface").performTouchInput {
            moveBy(Offset(0f, height * 0.4f))
            up()
        }
        val samples = mutableListOf(boundaryFrom)
        repeat(BOUNDARY_FRAMES) {
            rule.mainClock.advanceTimeByFrame()
            rule.runOnIdle { }
            samples += boundaryBelowFirstRow()
        }
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        return samples + boundaryBelowFirstRow()
    }

    private fun assertSettledPinnedSlot(unreadOnly: Boolean) {
        if (unreadOnly) {
            assertBoundaryBetween("row.2", "row.4")
            assertTrue(top("row.0") >= bounds("chats.unread_filter").bottom)
        } else {
            assertBoundaryBetween("row.3", "row.4")
            rule.onNodeWithTag("chats.unread_filter").assertDoesNotExist()
            assertEquals(top("chats.unread_surface"), top("row.0"), 0.5f)
        }
    }

    @Test fun belowThresholdPullReturnsRowsAndBoundaryTogether() {
        var toggles = 0
        rule.setUiOtherContent {
            Box(Modifier.size(300.dp, 500.dp)) {
                ChatListUnreadPullSurface(false, true, true, { true }, { toggles++ }) { PinnedRows(unreadOnly = false) }
            }
        }
        val rowStart = top("row.0")
        val boundaryStart = boundaryBelowFirstRow()
        rule.mainClock.autoAdvance = false
        rule.onNodeWithTag("chats.unread_surface").performTouchInput {
            down(Offset(width / 2f, height * 0.3f))
            moveBy(Offset(0f, 40f))
            up()
        }
        repeat(BOUNDARY_FRAMES) { frame ->
            rule.mainClock.advanceTimeByFrame()
            rule.runOnIdle { }
            assertEquals("boundary left its row at frame $frame", boundaryStart, boundaryBelowFirstRow(), 0.5f)
        }
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        assertEquals(0, toggles)
        assertEquals(rowStart, top("row.0"), 0.5f)
        assertBoundaryBetween("row.3", "row.4")
    }

    /** Production keyed rows and boundary: ids 0..3 are pinned, even ids are unread. */
    @Composable
    private fun PinnedRows(unreadOnly: Boolean) {
        val visible = (0 until 20).filter { !unreadOnly || it % 2 == 0 }
        val boundary = pinnedBoundaryIndex(visible.map { it < 4 }, showArchived = false)
        LazyColumn {
            visible.forEachIndexed { targetIndex, id ->
                if (targetIndex == boundary) chatListPinnedBoundaryItem(CHAT_LIST_ROW_PLACEMENT_MILLIS)
                item(key = id) { Text("Chat $id", chatListRowMotion(targetIndex).size(48.dp).testTag("row.$id")) }
            }
        }
    }

    private fun bounds(tag: String): Rect =
        rule
            .onNodeWithTag(tag, useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot

    private fun top(tag: String): Float = bounds(tag).top

    private fun boundaryBelowFirstRow(): Float = top(CHAT_LIST_PINNED_BOUNDARY_TAG) - top("row.0")

    private fun assertBoundaryBetween(
        above: String,
        below: String,
    ) {
        val line = bounds(CHAT_LIST_PINNED_BOUNDARY_TAG)
        assertTrue(line.top >= bounds(above).bottom - 0.5f)
        assertTrue(line.bottom <= top(below) + 0.5f)
    }

    /** The boundary glides with the rows: monotonic, no overshoot, no single-frame jump. */
    private fun assertBoundaryTravelled(samples: List<Float>) {
        val from = samples.first()
        val to = samples.last()
        val direction = Math.signum(to - from)
        assertTrue("boundary must change slot", direction != 0f)
        samples.zipWithNext().forEachIndexed { frame, (previous, next) ->
            assertTrue("boundary reversed at frame $frame", (next - previous) * direction >= -0.5f)
            assertTrue("boundary overshot at frame $frame", (to - next) * direction >= -0.5f)
            assertTrue(
                "boundary jumped at frame $frame: $previous -> $next",
                Math.abs(next - previous) < Math.abs(to - from) / 2f,
            )
        }
    }

    /** While the unread snapshot loads, a scrolled unread list scrolls instead of clearing the filter (#3622). */
    @Test fun scrolledUnreadListPassesDownwardDragToTheList() {
        var toggles = 0
        lateinit var listState: LazyListState
        rule.setUiOtherContent {
            listState = rememberLazyListState(initialFirstVisibleItemIndex = 10)
            Box(Modifier.size(300.dp, 500.dp)) {
                ChatListUnreadPullSurface(true, true, true, {
                    chatListUnreadPullArmed(
                        unreadOnly = true,
                        listEmpty = false,
                        hasEarlierChats = false,
                        scrollInProgress = listState.isScrollInProgress,
                        firstVisibleItemIndex = listState.firstVisibleItemIndex,
                        firstVisibleItemScrollOffset = listState.firstVisibleItemScrollOffset,
                    )
                }, { toggles++ }) {
                    LazyColumn(Modifier.testTag("chats.list"), state = listState) {
                        items(30) { Text("Chat $it", Modifier.size(48.dp).testTag("row.$it")) }
                    }
                }
            }
        }
        rule.onNodeWithTag("chats.list").performTouchInput { swipe(center, Offset(center.x, height - 1f)) }
        rule.waitForIdle()
        assertEquals(0, toggles)
        assertTrue(listState.firstVisibleItemIndex < 10)
    }

    @Test fun accessibleActionAndWholePillClearAnEmptyBodyEvenWithGestureDisabled() {
        val unread = mutableStateOf(false)
        var changes = 0
        rule.setUiOtherContent {
            ChatListUnreadPullSurface(unread.value, true, false, { true }, {
                assertEquals(Looper.getMainLooper(), Looper.myLooper())
                unread.value = it
                changes++
            }) { Text("No chats") }
        }
        rule.onNodeWithTag("chats.unread_surface").performUnreadFilterAction(rule)
        rule.onNodeWithTag("chats.unread_filter").assertHeightIsAtLeast(48.dp).performClick()
        rule.onNodeWithTag("chats.unread_filter").assertDoesNotExist()
        assertEquals(2, changes)
        assertEquals(false, unread.value)
    }

    @Test fun scrolledEmptyStateReturnsToTheTopBeforeTheUnreadPullCanToggle() {
        var toggles = 0
        lateinit var scroll: ScrollState
        rule.setUiOtherContent {
            val density = Density(LocalDensity.current.density, fontScale = 2f)
            CompositionLocalProvider(LocalDensity provides density) {
                scroll = rememberScrollState()
                val listState = rememberLazyListState()
                Box(Modifier.size(300.dp, 200.dp)) {
                    ChatListUnreadPullSurface(
                        unreadOnly = true,
                        actionsAvailable = true,
                        gestureEnabled = true,
                        atTop = {
                            listState.unreadPullArmed(
                                unreadOnly = true,
                                listEmpty = true,
                                hasEarlierChats = false,
                                emptyPageScroll = scroll,
                            )
                        },
                        onUnreadOnlyChange = { toggles++ },
                    ) { WelcomeChats(name = null, onAction = { _, _ -> }, scrollState = scroll) }
                }
            }
        }
        val surface = rule.onNodeWithTag("chats.unread_surface")
        rule.runOnIdle {
            scroll.dispatchRawDelta(24f)
            assertTrue(scroll.value > 0)
        }
        repeat(2) { pull ->
            surface.performTouchInput { swipe(center, Offset(center.x, height - 1f)) }
            rule.runOnIdle {
                assertEquals(0, scroll.value)
                assertEquals(pull, toggles)
            }
        }
    }

    @Test fun dismissingUnreadFilterSpringsRowsBackAndRemovesPillAfterSettle() {
        val unread = mutableStateOf(true)
        rule.setUiOtherContent {
            Box(Modifier.size(300.dp, 500.dp)) {
                ChatListUnreadPullSurface(unread.value, true, true, { true }, { unread.value = it }) {
                    PinnedRows(unread.value)
                }
            }
        }
        rule.waitForIdle()
        val activeTop = top("row.0")
        assertTrue("Active filter pushes rows below pill", activeTop > top("chats.unread_surface"))
        rule.mainClock.autoAdvance = false
        rule.runOnUiThread { unread.value = false }
        rule.mainClock.advanceTimeByFrame()
        rule.mainClock.advanceTimeByFrame()
        assertTrue("Rows are still springing back smoothly", top("row.0") > top("chats.unread_surface"))
        rule.onNodeWithTag("chats.unread_filter_header").assertExists()
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        assertEquals(top("chats.unread_surface"), top("row.0"), 0.5f)
        rule.onNodeWithTag("chats.unread_filter").assertDoesNotExist()
        rule.onNodeWithTag("chats.unread_filter_header").assertDoesNotExist()
    }

    /** Re-grabbing mid-return-spring seeds displacement from the live offset while keeping threshold independent. */
    @Test fun regrabDuringReturnSpringPreservesLiveDisplacementWithoutJumping() {
        listOf(0f, 0.25f, 0.8f, 1.5f, 3f).forEach { progress ->
            val displacement = unreadPullDisplacement(progress, 72f)
            val recovered = inverseUnreadPullDisplacement(displacement, 72f)
            assertEquals("progress=$progress", progress, recovered, 0.01f)
        }
        var toggles = 0
        rule.setUiOtherContent {
            Box(Modifier.size(300.dp, 500.dp)) {
                ChatListUnreadPullSurface(false, true, true, { true }, { toggles++ }) { PinnedRows(unreadOnly = false) }
            }
        }
        val restTop = top("row.0")
        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithTag("chats.unread_surface").performTouchInput {
                down(Offset(width / 2f, height * 0.3f))
                moveBy(Offset(0f, 64f))
                up()
            }
            repeat(4) {
                rule.mainClock.advanceTimeByFrame()
                rule.runOnIdle { }
            }
            val midSpringTop = top("row.0")
            assertTrue(
                "rows should still be mid-return-spring before re-grab: $midSpringTop vs $restTop",
                midSpringTop > restTop + 24f,
            )
            rule.onNodeWithTag("chats.unread_surface").performTouchInput {
                val start = Offset(width / 2f, height * 0.3f)
                down(0, start)
                updatePointerTo(0, start + Offset(0f, 24f))
                move(delayMillis = 0L)
            }
            rule.mainClock.advanceTimeByFrame()
            rule.runOnIdle { }
            val regrabTop = top("row.0")
            assertTrue(
                "re-grab must preserve live spring offset ($midSpringTop) instead of snapping to $regrabTop",
                regrabTop >= midSpringTop - 1f,
            )
            rule.onNodeWithTag("chats.unread_surface").performTouchInput { up(0) }
            assertEquals("short re-grab below threshold must not activate unread toggle", 0, toggles)
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    private companion object {
        const val BOUNDARY_FRAMES = 30
    }
}
