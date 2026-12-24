package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A new tail row rises from beneath its slot together with the rows above sliding up, never popping in. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class ConversationTailEntranceTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Only a single append seen by a tail-following reader of an anchored transcript arms the entrance. */
    @Test
    fun onlyAnAppendSeenFromTheTailArms() {
        assertTrue(arms(latest = "m2", followed = "m1"))
        assertFalse("nothing changed", arms(latest = "m1", followed = "m1"))
        assertFalse(
            "a history reader is not following the tail",
            arms(latest = "m2", followed = "m1", followingTail = false),
        )
        assertFalse(
            "a batch of arrivals, or a trim that dropped the followed row, is not a single append",
            arms(latest = "m3", followed = "m1", previousIsNewestButOne = false),
        )
        assertFalse("the first publication has nothing to enter from", arms(latest = "m1", followed = null))
        assertFalse(
            "an unanchored transcript is still finding its place",
            arms(latest = "m2", followed = "m1", anchored = false),
        )
    }

    /** The frame that lays the new row out draws every row shifted by its height, then all of them ease up together. */
    @Test
    fun newestRowRisesWhileTheRowsAboveSlideUpTogether() {
        val harness = TailHarness()
        setTailContent(harness)
        composeRule.mainClock.autoAdvance = false
        composeRule.waitForIdle()
        val listBottom =
            composeRule
                .onNodeWithTag(LIST_TAG)
                .fetchSemanticsNode()
                .boundsInRoot.bottom
        val startTop = seenTop("m3")
        assertEquals("the newest row rests on the list's bottom edge", listBottom, startTop + rowHeightPx, 1f)
        assertEquals("nothing is shifted while no row enters", 0f, harness.entrance.shiftPx, 0f)

        composeRule.runOnUiThread {
            harness.rows = listOf("m4") + harness.rows
            harness.latestId = "m4"
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        // The screen pins the tail one frame later; do the same here.
        composeRule.runOnIdle {
            harness.followedId = "m4"
            harness.listState.requestScrollToItem(0, 0)
        }
        composeRule.mainClock.advanceTimeByFrame()

        // The list has laid the new row out in its slot, yet the frame draws
        // every row shifted by that row's height: nothing has visibly moved.
        assertEquals(
            "the frame draws every row shifted by the new row's height",
            rowHeightPx,
            harness.entrance.shiftPx,
            1f,
        )
        assertEquals("the row above is still seen where it was", startTop, seenTop("m3"), 1f)
        assertEquals("the new row is seen just beneath its slot", listBottom, seenTop("m4"), 1f)

        assertRowsEaseUpTogether(harness, startTop)

        composeRule.mainClock.advanceTimeBy(1_000)
        composeRule.waitForIdle()
        assertEquals("the shift returns to zero", 0f, harness.entrance.shiftPx, 0f)
        assertEquals("the entering row settles on the bottom edge", listBottom, seenTop("m4") + rowHeightPx, 1f)
        assertEquals("the row above settles one slot up", startTop - rowHeightPx, seenTop("m3"), 1f)
    }

    /** A full list keeps the new row off-screen until the tail is pinned; nothing above it may move before then. */
    @Test
    fun rowsAboveStayPutUntilTheEnteringRowIsPlacedAtTheTail() {
        val harness = TailHarness().apply { rows = rows + (1..6).map { "h$it" } }
        setTailContent(harness, composerPadding = COMPOSER_PADDING)
        composeRule.mainClock.autoAdvance = false
        composeRule.waitForIdle()
        val startTop = seenTop("m3")

        composeRule.runOnUiThread {
            harness.rows = listOf("m4") + harness.rows
            harness.latestId = "m4"
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        // Reading a position first waits for the frame's layout, which is when the shift would start.
        assertEquals("the row above is not drawn below its slot", startTop, seenTop("m3"), 1f)
        assertEquals("no shift starts before the entering row reaches the tail", 0f, harness.entrance.shiftPx, 0f)

        composeRule.runOnIdle {
            harness.followedId = "m4"
            harness.listState.requestScrollToItem(0, 0)
        }
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals("the row above is still seen where it was", startTop, seenTop("m3"), 1f)
        assertEquals("the pinned frame starts the shift", rowHeightPx, harness.entrance.shiftPx, 1f)
    }

    /** A follow that reaches the tail late still gets its whole entrance; the hold outlasts its fixed delay. */
    @Test
    fun aLateTailFollowKeepsTheEnteringRowUntilItsMotionSettles() {
        val harness = TailHarness().apply { rows = rows + (1..6).map { "h$it" } }
        setTailContent(harness, composerPadding = COMPOSER_PADDING)
        composeRule.mainClock.autoAdvance = false
        composeRule.waitForIdle()

        composeRule.runOnUiThread {
            harness.rows = listOf("m4") + harness.rows
            harness.latestId = "m4"
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeBy(LATE_FOLLOW_MILLIS)
        composeRule.runOnIdle {
            harness.followedId = "m4"
            harness.listState.requestScrollToItem(0, 0)
        }
        composeRule.mainClock.advanceTimeByFrame()
        seenTop("m3")
        assertEquals("the late pin still starts the shift", rowHeightPx, harness.entrance.shiftPx, 1f)

        // Past the fixed 260ms hold, but inside the 180ms motion that began at the pin.
        composeRule.mainClock.advanceTimeBy(MID_MOTION_MILLIS)
        seenTop("m3")
        assertEquals("the entering row stays held mid-motion", "m4", harness.entrance.enteringItemId)
        assertTrue("the motion is still running", harness.entrance.shiftPx > 0f)

        composeRule.mainClock.advanceTimeBy(1_000)
        composeRule.waitForIdle()
        assertEquals("the hold ends once the motion settles", null, harness.entrance.enteringItemId)
        assertEquals("the shift returns to zero", 0f, harness.entrance.shiftPx, 0f)
    }

    /**
     * Advances through the entrance and checks both rows rise monotonically, as one, through
     * in-between positions. The fifth frame, well inside the 180ms, is recorded as the baseline.
     */
    private fun assertRowsEaseUpTogether(
        harness: TailHarness,
        startTop: Float,
    ) {
        var lastAboveTop = seenTop("m3")
        var lastEnteringTop = seenTop("m4")
        var sawIntermediate = false
        repeat(20) { frame ->
            composeRule.mainClock.advanceTimeByFrame()
            if (frame == CAPTURED_FRAME) {
                composeRule
                    .onNodeWithTag(LIST_TAG)
                    .captureRoboImage("src/test/snapshots/conversation_tail_entrance_mid_motion.png")
                assertEnteringRowPaintedAt(seenTop("m4"))
                assertTapLandsOnPaintedRow(harness)
            }
            val aboveTop = seenTop("m3")
            val enteringTop = seenTop("m4")
            assertTrue("the row above must only ever move up", aboveTop <= lastAboveTop + 0.5f)
            assertTrue("the entering row must only ever move up", enteringTop <= lastEnteringTop + 0.5f)
            assertEquals("both rows move as one", rowHeightPx, enteringTop - aboveTop, 1f)
            if (aboveTop < startTop - 1f && aboveTop > startTop - rowHeightPx + 1f) sawIntermediate = true
            lastAboveTop = aboveTop
            lastEnteringTop = enteringTop
        }
        assertTrue("the rows must pass through in-between positions", sawIntermediate)
    }

    /** The entering row's paint starts at [top]: the pixel above it belongs to the row before, the one below to it. */
    private fun assertEnteringRowPaintedAt(top: Float) {
        val list = composeRule.onNodeWithTag(LIST_TAG)
        val listTop = list.fetchSemanticsNode().boundsInRoot.top
        val pixels = list.captureToImage().asAndroidBitmap()
        val y = (top - listTop).toInt()
        assertTrue("the entering row is partly in view mid-motion", y in 2 until pixels.height - 2)
        // The right edge stays clear of the row's label.
        val x = pixels.width - 4
        assertEquals("the entering row's paint begins at its seen top", ENTERING.toArgb(), pixels.getPixel(x, y + 2))
        assertEquals("the row above ends at the same line", RESTING.toArgb(), pixels.getPixel(x, y - 2))
    }

    /** A tap on the bottom edge of the row above the entering one, where it is painted mid-slide, opens that row. */
    private fun assertTapLandsOnPaintedRow(harness: TailHarness) {
        val list = composeRule.onNodeWithTag(LIST_TAG)
        val listTop = list.fetchSemanticsNode().boundsInRoot.top
        val y = seenTop("m3") + rowHeightPx - 2f - listTop
        harness.tapped = null
        // Down and up in the same instant: the hit test alone decides, before the row slides on beneath the finger.
        list.performTouchInput {
            down(Offset(centerX, y))
            up()
        }
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals("a tap lands on the row painted under it", "m3", harness.tapped)
    }

    /** Mutable inputs of the reversed-list harness, driven from the test thread. */
    private class TailHarness(
        val sendMotion: ComposerSendMotion? = null,
    ) {
        var motionEnabled by mutableStateOf(true)
        var owner by mutableStateOf("account-a")
        var rows by mutableStateOf(listOf("m3", "m2", "m1"))
        var claimedId by mutableStateOf<String?>(null)
        var measuredComposerPadding by mutableStateOf<Dp?>(null)
        var latestId by mutableStateOf("m3")
        var followedId by mutableStateOf<String?>("m3")
        var tapped: String? = null
        lateinit var listState: LazyListState
        lateinit var entrance: ConversationTailEntrance
        lateinit var textMeasurer: TextMeasurer
    }

    /** Composes a reversed list whose rows carry the entrance motion, resolved from the harness inputs. */
    private fun setTailContent(
        harness: TailHarness,
        composerPadding: Dp = 0.dp,
        showHeader: Boolean = false,
    ) {
        composeRule.setContent {
            harness.listState = rememberLazyListState()
            harness.entrance =
                rememberConversationTailEntrance(
                    latestItemId = harness.latestId,
                    lastFollowedLatestId = harness.followedId,
                    // Rows are newest first here, so the followed row is adjacent at index 1.
                    previousIsNewestButOne = harness.rows.getOrNull(1) == harness.followedId,
                    followingTail = true,
                    initialTimelineAnchored = true,
                    rowSpacingPx = 0f,
                    motionEnabled = harness.motionEnabled,
                    ownerKey = harness.owner,
                    tailReached = { harness.listState.firstVisibleItemIndex == 0 },
                )
            if (harness.sendMotion != null) harness.textMeasurer = rememberTextMeasurer()
            // The production claim path: one remembered claim source shared with every row's modifier.
            val claim: () -> String? = remember(harness) { { harness.claimedId } }
            TailEntranceSendClaim(harness.entrance, claim, harness.sendMotion)
            LazyColumn(
                state = harness.listState,
                reverseLayout = true,
                contentPadding = PaddingValues(bottom = harness.measuredComposerPadding ?: composerPadding),
                modifier = Modifier.fillMaxWidth().height(LIST_HEIGHT).testTag(LIST_TAG),
            ) {
                items(harness.rows, key = { it }) { id ->
                    Box(
                        Modifier
                            .conversationTailEntranceMotion(harness.entrance, id, claim)
                            .fillMaxWidth()
                            .height(ROW_HEIGHT)
                            .background(if (id == "m4") ENTERING else RESTING)
                            .clickable { harness.tapped = id }
                            .testTag(id),
                    ) {
                        Text(id, color = Color.White)
                    }
                }
                if (showHeader) {
                    item(key = HEADER_TAG) {
                        Box(
                            Modifier
                                .conversationTailHeaderMotion(harness.entrance, claim)
                                .fillMaxWidth()
                                .height(8.dp)
                                .testTag(HEADER_TAG),
                        )
                    }
                }
            }
        }
    }

    /** A measured insertion whose destination is rejected before the flight starts keeps its row shift. */
    @Test
    fun rejectedSendDestinationReleasesNeighboursGradually() {
        val motion = ComposerSendMotion().apply { enabled = true }
        val harness = TailHarness(motion)
        setTailContent(harness)
        composeRule.mainClock.autoAdvance = false
        val before = seenTop("m3")
        val accepted = "m4"
        acceptSend(harness, accepted)
        appendTailRow(harness, accepted, claimed = true)
        assertEquals(
            "The inserted row is measured while its neighbour is held",
            rowHeightPx,
            harness.entrance.shiftPx,
            1f,
        )
        assertEquals(before, seenTop("m3"), 1f)
        composeRule.runOnIdle {
            motion.destinationLayout(accepted, harness.textMeasurer.measure("wrong ink"))
            harness.claimedId = null
            assertEquals(null, motion.flight)
            assertEquals(
                "Retiring the copy cannot drop the row shift in one frame",
                rowHeightPx,
                harness.entrance.shiftPx,
                1f,
            )
        }
        var previous = before
        var intermediate = false
        val settled = before - rowHeightPx
        repeat(24) {
            composeRule.mainClock.advanceTimeByFrame()
            val top = seenTop("m3")
            assertTrue("The neighbour moves toward its final slot", top <= previous + 0.5f)
            assertTrue("Visible rows do not overlap during fallback", top + rowHeightPx <= seenTop(accepted) + 1f)
            if (top < before - 1f && top > settled + 1f) intermediate = true
            previous = top
        }
        assertTrue("The neighbour passes through intermediate positions", intermediate)
        assertEquals(settled, previous, 1f)
    }

    /** A cancelled flight must follow the actual native padding while the residual row shift eases out. */
    @Test fun retiredSendUsesTheLatestNativePadding() = assertRetiredSendPaddingHandoff(progress = 0.5f)

    /** A flight deadline can arrive a frame before the list measures its final composer clearance. */
    @Test fun finishedSendKeepsItsShiftUntilTheNativePaddingCommits() = assertRetiredSendPaddingHandoff(progress = 1f)

    private fun assertRetiredSendPaddingHandoff(progress: Float) {
        val motion = ComposerSendMotion().apply { enabled = true }
        val harness = TailHarness(motion)
        val viewport = Rect(0f, 0f, 360f, 300f)
        setTailContent(harness, composerPadding = 40.dp)
        composeRule.mainClock.autoAdvance = false
        val before = seenTop("m3")
        val accepted = "m4"
        motion.readViewport = {
            ComposerSendViewportProjection(
                viewport,
                harness.listState.layoutInfo.beforeContentPadding
                    .toFloat(),
            )
        }
        motion.composerTarget = ComposerSendComposerTarget(1L, 20f)
        acceptSend(harness, accepted, ComposerSendViewportProjection(viewport, 40f))
        appendTailRow(harness, accepted, claimed = true)
        composeRule.runOnIdle {
            runBlocking { checkNotNull(motion.flight).progress.snapTo(progress) }
        }
        val inFlight = seenTop("m3")
        val final = before - rowHeightPx + 20f
        assertEquals(final + (rowHeightPx - 20f) * (1f - progress), inFlight, 1f)
        composeRule.runOnIdle {
            motion.clear("test-retired-flight")
            harness.claimedId = null
        }
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals("Retiring preserves the last painted row position", inFlight, seenTop("m3"), 1f)
        composeRule.runOnIdle {
            harness.measuredComposerPadding = 20.dp
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        val measured = seenTop("m3")
        assertTrue("Applying 20 pixels of padding change cannot move the painted row down", measured <= inFlight + 1f)
        assertTrue("Only the residual displacement may remain after the new measure", measured >= final - 1f)
        repeat(24) { composeRule.mainClock.advanceTimeByFrame() }
        assertEquals(final, seenTop("m3"), 1f)
    }

    /** Creates the same accepted plain-text motion used by the native row claim. */
    private fun acceptSend(
        harness: TailHarness,
        accepted: String,
        viewport: ComposerSendViewportProjection? = null,
    ) {
        composeRule.runOnIdle {
            val layout = harness.textMeasurer.measure("draft")
            val bounds = Rect(0f, 0f, layout.size.width.toFloat(), layout.size.height.toFloat())
            val source =
                ComposerSendSource(
                    "draft",
                    0L,
                    layout,
                    bounds,
                    bounds,
                    Color.White,
                    Color.Transparent,
                    0f,
                    0f,
                    0f,
                    ResolvedTextDirection.Ltr,
                    viewport = viewport,
                )
            assertTrue(checkNotNull(harness.sendMotion).accept(source, accepted, 1L))
        }
    }

    @Test
    fun retiredSendClaimSettlesItsNeighboursWithoutPaintOverlap() {
        val harness = TailHarness()
        setTailContent(harness, showHeader = true)
        composeRule.mainClock.autoAdvance = false
        composeRule.waitForIdle()
        val headerGap = seenTop("m1") - seenTop(HEADER_TAG)
        appendTailRow(harness, "m4", claimed = true)
        val claimedTop = seenTop("m4")
        repeat(2) { composeRule.mainClock.advanceTimeByFrame() }
        assertTrue("claim release must happen during the real tail shift", harness.entrance.shiftPx > 0f)
        assertEquals("the header follows during a claim", headerGap, seenTop("m1") - seenTop(HEADER_TAG), 1f)
        val aboveBeforeRelease = seenTop("m3")
        composeRule.runOnIdle { harness.claimedId = null }
        composeRule.mainClock.advanceTimeByFrame()
        assertTrue("the retirement precedes the natural tail curve end", harness.entrance.shiftPx > 0f)
        assertEquals("the previously claimed row stays in its canonical slot", claimedTop, seenTop("m4"), 1f)
        assertTrue("the row above advances to its final slot", seenTop("m3") < aboveBeforeRelease)
        assertEquals("the header settles with its row", headerGap, seenTop("m1") - seenTop(HEADER_TAG), 1f)
        assertTrue(
            "visible whole rows cannot overlap after the claimed ink retires",
            seenTop("m3") + rowHeightPx <= seenTop("m4") + 1f,
        )
        composeRule.mainClock.advanceTimeBy(1_000)
        assertEquals(null, harness.entrance.claimedEnteringItemId)

        appendTailRow(harness, "m5", claimed = false)
        repeat(2) { composeRule.mainClock.advanceTimeByFrame() }
        assertTrue("the next entrance must still move", harness.entrance.shiftPx > 0f)
        assertTrue("the old claimed row participates in the next entrance", seenTop("m4") > claimedTop - rowHeightPx)
        assertEquals("the next entering and older row move together", rowHeightPx, seenTop("m5") - seenTop("m4"), 1f)
    }

    /** An overlapping tail arrival accumulates the in-flight shift instead of teleporting older rows upward. */
    @Test
    fun overlappingTailArrivalAccumulatesInFlightShiftWithoutTeleportingOlderRows() {
        val harness = TailHarness()
        setTailContent(harness)
        composeRule.mainClock.autoAdvance = false
        composeRule.waitForIdle()
        appendTailRow(harness, "m4", claimed = false)
        repeat(2) { composeRule.mainClock.advanceTimeByFrame() }
        val inFlightShift = harness.entrance.shiftPx
        assertTrue("first entrance must still be shifting: $inFlightShift", inFlightShift > 10f)
        val olderTopBeforeSecond = seenTop("m3")

        appendTailRow(harness, "m5", claimed = false)
        assertTrue(
            "accumulated shift must exceed a single row height: ${harness.entrance.shiftPx}",
            harness.entrance.shiftPx > rowHeightPx,
        )
        assertTrue(
            "older row must not teleport upward by the prior shift on overlap",
            seenTop("m3") >= olderTopBeforeSecond - 25f,
        )
    }

    /** A flight accepted a frame before its row publishes still claims that row, so the row never rises under it. */
    @Test
    fun flightAcceptedBeforeItsRowPublishesStillClaimsTheEnteringRow() {
        val harness = TailHarness()
        setTailContent(harness)
        composeRule.mainClock.autoAdvance = false
        composeRule.waitForIdle()
        val settledTop = seenTop("m3")
        composeRule.runOnUiThread {
            harness.claimedId = "m4"
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        appendTailRow(harness, "m4", claimed = true)
        assertTrue("the entrance must actually be shifting", harness.entrance.shiftPx > 0f)
        assertEquals("m4", harness.entrance.claimedEnteringItemId)
        assertEquals("the claimed row is drawn in its own slot", settledTop, seenTop("m4"), 1f)
    }

    /** While a send claim stays on an older row, an unrelated newer row's entrance shifts the claimed row with it. */
    @Test
    fun anActiveOlderSendClaimSharesAnUnrelatedNewRowShift() {
        val harness = TailHarness()
        setTailContent(harness)
        composeRule.mainClock.autoAdvance = false
        composeRule.waitForIdle()
        appendTailRow(harness, "m4", claimed = true)
        composeRule.runOnUiThread {
            // Keep the actual active claim on m4 while a different row becomes newest.
            harness.rows = listOf("m5") + harness.rows
            harness.latestId = "m5"
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.runOnUiThread {
            harness.followedId = "m5"
            harness.listState.requestScrollToItem(0, 0)
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals("m4", harness.claimedId)
        assertEquals("m5", harness.entrance.enteringItemId)
        assertTrue("the unrelated entrance is actually shifting", harness.entrance.shiftPx > 0f)
        repeat(4) {
            assertEquals("older full-width rows keep their gap", rowHeightPx, seenTop("m4") - seenTop("m3"), 1f)
            assertEquals("active older claim shares incoming shift", rowHeightPx, seenTop("m5") - seenTop("m4"), 1f)
            composeRule.mainClock.advanceTimeByFrame()
        }
    }

    /** Prepends [id] as the newest row, optionally send-claimed, then follows it to the tail over two frames. */
    private fun appendTailRow(
        harness: TailHarness,
        id: String,
        claimed: Boolean,
    ) {
        composeRule.runOnUiThread {
            harness.claimedId = id.takeIf { claimed }
            harness.rows = listOf(id) + harness.rows
            harness.latestId = id
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.runOnIdle {
            harness.followedId = id
            harness.listState.requestScrollToItem(0, 0)
        }
        composeRule.mainClock.advanceTimeByFrame()
    }

    /** Disabling motion settles the entrance; a new owner never resumes it but drives its own next entrance. */
    @Test fun liveMotionDisableSettlesAndOwnerReplacementDropsOldEntrance() {
        val harness = TailHarness()
        setTailContent(harness)
        composeRule.mainClock.autoAdvance = false
        composeRule.waitForIdle()
        appendTailRow(harness, "m4", claimed = true)
        assertTrue("motion disable must interrupt the real tail shift", harness.entrance.shiftPx > 0f)
        assertEquals("m4", harness.entrance.claimedEnteringItemId)
        composeRule.runOnIdle { harness.motionEnabled = false }
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals(0f, harness.entrance.shiftPx, 0f)
        assertEquals(null, harness.entrance.enteringItemId)
        assertEquals(null, harness.entrance.claimedEnteringItemId)
        composeRule.runOnIdle {
            harness.followedId = "m4"
            harness.owner = "account-b"
            harness.motionEnabled = true
        }
        composeRule.mainClock.advanceTimeBy(500)
        assertEquals(0f, harness.entrance.shiftPx, 0f)
        assertEquals(null, harness.entrance.enteringItemId)

        appendTailRow(harness, "m5", claimed = false)
        repeat(2) { composeRule.mainClock.advanceTimeByFrame() }
        assertTrue("the new owner's entrance must actually be shifting", harness.entrance.shiftPx > 0f)
        assertEquals("a kept row moves with the new owner's entrance", rowHeightPx, seenTop("m5") - seenTop("m4"), 1f)
    }

    /**
     * A message sent while its chat still slides in is drawn in its slot at once, because motion is off until the chat
     * has settled. Motion turning on right after that must not take the message away again to let it enter late.
     */
    @Test
    fun aRowShownBeforeMotionIsAllowedNeverEntersLate() {
        val harness = TailHarness().apply { motionEnabled = false }
        setTailContent(harness)
        composeRule.mainClock.autoAdvance = false
        composeRule.waitForIdle()
        val slot = seenTop("m3")
        appendTailRow(harness, "m4", claimed = false)
        assertEquals("the sent row is in its slot", slot, seenTop("m4"), 1f)

        composeRule.runOnIdle { harness.motionEnabled = true }
        repeat(20) { frame ->
            composeRule.mainClock.advanceTimeByFrame()
            assertEquals("the sent row stays in its slot, frame $frame", slot, seenTop("m4"), 1f)
            assertEquals("the sent row stays drawn, frame $frame", null, harness.entrance.waitingForTravelId)
        }
    }

    /** A row that is not entering never starts the motion, so paging and keyboard tracking stay untouched. */
    @Test
    fun rowsThatAreNotEnteringNeverShift() {
        var rows by mutableStateOf(listOf("m3", "m2", "m1"))
        lateinit var entrance: ConversationTailEntrance

        composeRule.setContent {
            entrance =
                rememberConversationTailEntrance(
                    latestItemId = rows.first(),
                    lastFollowedLatestId = rows.first(),
                    previousIsNewestButOne = true,
                    followingTail = true,
                    initialTimelineAnchored = true,
                    rowSpacingPx = 0f,
                )
            LazyColumn(reverseLayout = true, modifier = Modifier.fillMaxWidth().height(LIST_HEIGHT)) {
                items(rows, key = { it }) { id ->
                    Box(
                        Modifier
                            .conversationTailEntranceMotion(entrance, id)
                            .fillMaxWidth()
                            .height(ROW_HEIGHT)
                            .testTag(id),
                    )
                }
            }
        }
        composeRule.mainClock.autoAdvance = false
        composeRule.waitForIdle()

        composeRule.runOnIdle { rows = listOf("m4") + rows }
        repeat(3) { composeRule.mainClock.advanceTimeByFrame() }

        assertEquals("a row the reader did not follow into does not shift anything", 0f, entrance.shiftPx, 0f)
    }

    private fun arms(
        latest: String?,
        followed: String?,
        previousIsNewestButOne: Boolean = true,
        followingTail: Boolean = true,
        anchored: Boolean = true,
    ): Boolean =
        conversationTailEntranceArms(
            latestItemId = latest,
            lastFollowedLatestId = followed,
            previousIsNewestButOne = previousIsNewestButOne,
            followingTail = followingTail,
            initialTimelineAnchored = anchored,
        )

    /** Where the reader sees the row, even when clipped: the entrance moves the row's layer, so this is its paint. */
    private fun seenTop(tag: String): Float =
        composeRule
            .onNodeWithTag(tag)
            .fetchSemanticsNode()
            .positionInRoot.y

    private val rowHeightPx: Float
        get() = with(composeRule.density) { ROW_HEIGHT.toPx() }

    private companion object {
        const val LIST_TAG = "tail-entrance-list"
        const val HEADER_TAG = "tail-entrance-header"
        val ENTERING = Color(0xFF2E7D32)
        val RESTING = Color(0xFF37474F)
        const val CAPTURED_FRAME = 4
        val LIST_HEIGHT = 300.dp
        val ROW_HEIGHT = 72.dp

        /** Bottom padding under the composer, where a reversed list lays out rows it has not scrolled to yet. */
        val COMPOSER_PADDING = 100.dp

        /** A tail follow that lands after the motion's own 180ms would end inside the fixed 260ms hold. */
        const val LATE_FOLLOW_MILLIS = 150L

        /** From the late pin, past the fixed hold's end but before the 180ms motion settles. */
        const val MID_MOTION_MILLIS = 130L
    }
}
