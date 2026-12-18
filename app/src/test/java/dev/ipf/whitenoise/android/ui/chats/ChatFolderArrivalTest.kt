package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.state.SystemFolderKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Directional horizontal folder transitions, reversals, RTL mirroring, and privacy-boundary clearing. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w200dp-h200dp-mdpi")
class ChatFolderArrivalTest {
    @get:Rule val rule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private var oldScale: String? = null

    /** Robolectric reports animations as off by default; transitions only run with system motion on. */
    @Before fun enableMotion() {
        oldScale = Settings.Global.getString(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE)
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
    }

    /** Restores the animator scale the test found. */
    @After fun restoreMotion() {
        Settings.Global.putString(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, oldScale)
    }

    /** Switching forward slides the destination in from the right edge while pushing the departing folder left. */
    @Test fun forwardSwitchGlidesDestinationInFromRightEdge() {
        var folder by mutableStateOf<String?>(FOLDER_A)
        mount(LayoutDirection.Ltr) { folder }
        assertEquals("settled source fills frame", SOURCE, samplePixel(10, 100))
        assertEquals("settled source fills right edge", SOURCE, samplePixel(190, 100))

        rule.mainClock.autoAdvance = false
        try {
            rule.runOnIdle { folder = FOLDER_B }
            repeat(MID_GLIDE_FRAMES) {
                rule.mainClock.advanceTimeByFrame()
                rule.waitForIdle()
            }
            val midLeft = samplePixel(10, 100)
            val midRight = samplePixel(190, 100)
            assertEquals("departing folder still occupies left edge mid-glide", SOURCE, midLeft)
            assertEquals("incoming folder enters from right edge mid-glide", DESTINATION, midRight)
            repeat(SETTLE_FRAMES) {
                rule.mainClock.advanceTimeByFrame()
                rule.waitForIdle()
            }
            assertEquals("settled destination fills left edge", DESTINATION, samplePixel(10, 100))
            assertEquals("settled destination fills right edge", DESTINATION, samplePixel(190, 100))
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    /** A query that republishes the destination mid-slide cannot visually replace that page until it lands. */
    @Test fun destinationRetainsItsFirstDrawUntilTheSlideSettles() {
        var folder by mutableStateOf<String?>(FOLDER_A)
        var incomingColor by mutableStateOf(DESTINATION)
        mount(LayoutDirection.Ltr, destinationColor = { incomingColor }) { folder }
        assertEquals(SOURCE, samplePixel(190, 100))
        rule.mainClock.autoAdvance = false
        try {
            rule.runOnIdle {
                folder = FOLDER_B
                Snapshot.sendApplyNotifications()
            }
            repeat(MID_GLIDE_FRAMES) {
                rule.mainClock.advanceTimeByFrame()
                rule.waitForIdle()
            }
            assertEquals(DESTINATION, samplePixel(190, 100))
            rule.runOnIdle {
                incomingColor = THIRD
                Snapshot.sendApplyNotifications()
            }
            repeat(RETARGET_SAMPLE_FRAMES) {
                rule.mainClock.advanceTimeByFrame()
                rule.waitForIdle()
            }
            assertEquals(
                "The visible page retains its original content during travel",
                DESTINATION,
                samplePixel(190, 100),
            )
            repeat(SETTLE_FRAMES) {
                rule.mainClock.advanceTimeByFrame()
                rule.waitForIdle()
            }
            assertEquals("The live destination is restored at rest", THIRD, samplePixel(190, 100))
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    /** Two same-direction retargets before the next tween frame preserve position and starting speed. */
    @Test fun repeatedPillRetargetKeepsTheSpeedOfTheLastVisibleFrame() {
        var selected by mutableStateOf(FOLDER_A)
        lateinit var glide: ChatFolderPillGlideState
        val keys = listOf(FOLDER_A, FOLDER_B, FOLDER_C, "folder-d")
        val stride = 40
        rule.setContent {
            val state = rememberChatFolderPillGlide(selected, animationsEnabled = true)
            glide = state
            Row(horizontalArrangement = Arrangement.spacedBy((stride - 24).dp)) {
                keys.forEach { key ->
                    Box(Modifier.size(24.dp).trackChatFolderPill(state, key))
                }
            }
        }
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        try {
            rule.runOnIdle {
                selected = FOLDER_B
                Snapshot.sendApplyNotifications()
            }
            repeat(MID_GLIDE_FRAMES) {
                rule.mainClock.advanceTimeByFrame()
                rule.waitForIdle()
            }
            rule.runOnIdle {
                val visible = checkNotNull(glide.currentRenderedRect())
                val liveSpeed = glide.progress.velocity * stride
                assertTrue("The selected pill is already moving right", liveSpeed > 0f)
                glide.onSelectionChanged(FOLDER_C, animationsEnabled = true)
                glide.onSelectionChanged(keys.last(), animationsEnabled = true)
                assertEquals(visible, glide.currentRenderedRect())
                val targetTravel = stride * keys.lastIndex - visible.left
                assertEquals(chatFolderRetargetSlope(liveSpeed, targetTravel), glide.pendingSlope, TOLERANCE)
            }
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    /** Switching backward slides the destination in from the left edge; RTL mirrors forward direction. */
    @Test fun backwardAndRtlSwitchesMirrorHorizontalDirection() {
        assertEquals(1, chatFolderSwitchDirection(0, 2, LayoutDirection.Ltr))
        assertEquals(-1, chatFolderSwitchDirection(2, 0, LayoutDirection.Ltr))
        assertEquals(-1, chatFolderSwitchDirection(0, 2, LayoutDirection.Rtl))
        assertEquals(1, chatFolderSwitchDirection(2, 0, LayoutDirection.Rtl))

        var folder by mutableStateOf<String?>(FOLDER_B)
        mount(LayoutDirection.Ltr) { folder }
        assertEquals("settled start fills frame", DESTINATION, samplePixel(190, 100))
        rule.mainClock.autoAdvance = false
        try {
            rule.runOnIdle { folder = FOLDER_A }
            repeat(MID_GLIDE_FRAMES) {
                rule.mainClock.advanceTimeByFrame()
                rule.waitForIdle()
            }
            assertEquals("backward switch enters from left edge", SOURCE, samplePixel(10, 100))
            assertEquals("backward switch pushes departing folder right", DESTINATION, samplePixel(190, 100))
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    /** Reversing mid-flight continues smoothly from 1 - progress without snapping back to 0. */
    @Test fun midFlightReversalContinuesFromComplementProgress() {
        val state = ChatFolderTransitionState(FOLDER_A, 0)
        state.ownerDrawn = true
        state.hasRecordedActive = true
        state.syncFolder(FOLDER_B, 1, animationsEnabled = true, allowed = true)
        assertEquals(0f, state.currentProgress(), TOLERANCE)
        assertEquals(1, state.logicalDirection)
        assertEquals(0, state.departingSlot)
        assertEquals(1, state.activeSlot)

        // Simulate mid-flight progress = 0.4, then immediate reversal back to FOLDER_A.
        state.hasRecordedActive = true
        state.pendingStartProgress = null
        kotlinx.coroutines.runBlocking { state.progress.snapTo(0.4f) }
        state.syncFolder(FOLDER_A, 0, animationsEnabled = true, allowed = true)
        assertEquals(-1, state.logicalDirection)
        assertEquals(1, state.departingSlot)
        assertEquals(0, state.activeSlot)
        assertEquals(0.6f, state.currentProgress(), TOLERANCE)
    }

    /** A third selection must not recenter the previous target or expose its replacement to taps. */
    @Test fun rapidThirdSelectionPreservesBothVisiblePagesAndBlocksDisplacedRows() {
        var folder by mutableStateOf<String?>(FOLDER_A)
        val clicks = mutableListOf<String?>()
        mount(LayoutDirection.Ltr, onClick = { clicks.add(it) }) { folder }
        // The departing layer exists only after a draw. An idle composition alone can still have no snapshot.
        assertEquals("first folder is drawn before switching", SOURCE, samplePixel(10, 100))
        rule.mainClock.autoAdvance = false
        try {
            rule.runOnIdle {
                folder = FOLDER_B
                Snapshot.sendApplyNotifications()
            }
            repeat(MID_GLIDE_FRAMES) {
                rule.mainClock.advanceTimeByFrame()
                rule.waitForIdle()
            }
            assertEquals(SOURCE, samplePixel(10, 100))
            assertEquals(DESTINATION, samplePixel(190, 100))
            rule.runOnIdle {
                folder = FOLDER_C
                Snapshot.sendApplyNotifications()
            }
            rule.mainClock.advanceTimeByFrame()
            rule.waitForIdle()
            assertEquals("first page still leaving", SOURCE, samplePixel(10, 100))
            assertEquals("second page still entering", DESTINATION, samplePixel(190, 100))
            rule.onNodeWithTag(FOLDER_C).assertExists()
            rule.onNodeWithTag(FOLDER_B).assertDoesNotExist()
            rule.onNodeWithTag(FRAME_TAG).performTouchInput { click() }
            rule.runOnIdle { assertEquals(emptyList<String?>(), clicks) }
            rule.mainClock.advanceTimeBy(2L * CHAT_FOLDER_TRANSITION_MILLIS)
            assertEquals(THIRD, samplePixel(10, 100))
            assertEquals(THIRD, samplePixel(190, 100))
            rule.onNodeWithTag(FRAME_TAG).performTouchInput { click() }
            rule.runOnIdle { assertEquals(listOf(FOLDER_C), clicks) }
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    /** Repeated retargeting can recycle only a page outside the viewport, including in RTL. */
    @Test fun repeatedRetargetPreservesPositionsInEitherDirectionAndRecyclesOffscreenSlot() {
        val state = ChatFolderTransitionState(FOLDER_A, 1)
        state.ownerDrawn = true
        state.hasRecordedActive = true
        state.syncFolder(FOLDER_B, 2, animationsEnabled = true, allowed = true)
        state.hasRecordedActive = true
        state.pendingStartProgress = null
        kotlinx.coroutines.runBlocking { state.progress.snapTo(0.4f) }
        state.syncFolder(FOLDER_C, 3, animationsEnabled = true, allowed = true)
        assertEquals(0, state.trailingSlot)
        assertEquals(1, state.departingSlot)
        assertEquals(2, state.activeSlot)
        for (direction in listOf(1, -1)) {
            val offsets =
                chatFolderSlideOffsets(
                    state.currentProgress(),
                    400f,
                    direction,
                    true,
                    gutterPx = 16f,
                    travelPages = state.travelPages,
                )
            assertEquals(249.6f * direction, offsets.outgoingX, TOLERANCE)
            assertEquals(665.6f * direction, offsets.incomingX, TOLERANCE)
        }
        // C is not visible yet. A fourth selection from the opposite side can reuse C's slot.
        state.syncFolder("earlier", 0, animationsEnabled = true, allowed = true)
        assertEquals(1, state.trailingSlot)
        assertEquals(0, state.departingSlot)
        assertEquals(2, state.activeSlot)
        assertEquals(-1, state.logicalDirection)
        assertEquals(0.3f, state.currentProgress(), TOLERANCE)
        state.syncFolder(FOLDER_A, 1, animationsEnabled = true, allowed = true)
        assertEquals(0, state.activeSlot)
        assertEquals(1, state.departingSlot)
        assertNull(state.trailingSlot)
        assertEquals(0.6f, state.currentProgress(), TOLERANCE)
        state.syncFolder(FOLDER_C, 3, animationsEnabled = false, allowed = true)
        assertNull(state.departingSlot)
        assertNull(state.trailingSlot)
        assertEquals(false, state.switching)
    }

    /** Returning to a drawn page and then choosing a third folder before the next draw keeps both pages in place. */
    @Test fun returnedPageStaysOnScreenWhenAThirdFolderFollowsBeforeADraw() {
        val state = ChatFolderTransitionState(FOLDER_A, 1)
        state.ownerDrawn = true
        state.hasRecordedActive = true
        state.syncFolder(FOLDER_B, 2, animationsEnabled = true, allowed = true)
        state.hasRecordedActive = true
        state.pendingStartProgress = null
        kotlinx.coroutines.runBlocking { state.progress.snapTo(0.4f) }
        state.syncFolder(FOLDER_A, 1, animationsEnabled = true, allowed = true)
        state.syncFolder(FOLDER_C, 3, animationsEnabled = true, allowed = true)
        assertEquals("A keeps its slot behind B", 0, state.trailingSlot)
        assertEquals(1, state.departingSlot)
        val offsets =
            chatFolderSlideOffsets(
                state.currentProgress(),
                400f,
                1,
                true,
                gutterPx = 16f,
                travelPages = state.travelPages,
            )
        assertEquals("B stays where it was drawn", 249.6f, offsets.outgoingX, TOLERANCE)
        assertEquals("A stays where it was drawn", -166.4f, offsets.outgoingX - 416f, TOLERANCE)
    }

    /** A tap on a farther folder mid-slide keeps the pages moving at their current speed instead of restarting. */
    @Test fun retargetMidSlideKeepsTheCurrentSpeed() {
        var folder by mutableStateOf<String?>(FOLDER_A)
        var state: ChatFolderTransitionState? = null
        rule.setContent {
            val transition = rememberChatFolderTransitionState(OWNER, folder, FOLDER_CHIPS, allowed = true)
            state = transition
            Box(Modifier.size(200.dp).then(rememberChatFolderTransitionModifier(transition)).background(SOURCE))
        }
        rule.waitForIdle()

        // How far folder B still is from rest, in pages along the slide.
        fun departingDistance(): Float {
            val current = checkNotNull(state)
            return (1f - current.currentProgress()) * current.travelPages - (current.travelPages - 1)
        }
        val positions = mutableListOf<Float>()
        rule.mainClock.autoAdvance = false
        try {
            rule.runOnIdle {
                folder = FOLDER_B
                Snapshot.sendApplyNotifications()
            }
            repeat(MID_GLIDE_FRAMES) {
                rule.mainClock.advanceTimeByFrame()
                rule.waitForIdle()
                positions += rule.runOnIdle { departingDistance() }
            }
            rule.runOnIdle {
                folder = FOLDER_C
                Snapshot.sendApplyNotifications()
            }
            repeat(RETARGET_SAMPLE_FRAMES) {
                rule.mainClock.advanceTimeByFrame()
                rule.waitForIdle()
                positions += rule.runOnIdle { departingDistance() }
            }
        } finally {
            rule.mainClock.autoAdvance = true
        }
        val before = positions[MID_GLIDE_FRAMES - 1 - RETARGET_SAMPLE_FRAMES] - positions[MID_GLIDE_FRAMES - 1]
        val after = positions[MID_GLIDE_FRAMES - 1] - positions.last()
        assertTrue("B must keep moving after C is chosen: $positions", after >= 0.6f * before)
    }

    /** The retarget curve starts at the requested multiple of the average speed and still lands exactly. */
    @Test fun retargetEasingStartsAtTheRequestedSlope() {
        val easing = chatFolderRetargetEasing(1.5f)
        assertEquals(1.5f, easing.transform(0.001f) / 0.001f, 0.05f)
        assertEquals(1f, easing.transform(1f), TOLERANCE)
        assertEquals(ChatFolderTransitionEasing, chatFolderRetargetEasing(-1f))
        assertEquals(0f, chatFolderRetargetSlope(5f, 0f), TOLERANCE)
    }

    /** Disabling motion or revoking [allowed] clears the departing layer immediately without painting old data. */
    @Test fun lockOrDisabledMotionClearsDepartingSnapshotImmediately() {
        val state = ChatFolderTransitionState(FOLDER_A, 0)
        state.ownerDrawn = true
        state.hasRecordedActive = true
        state.syncFolder(FOLDER_B, 1, animationsEnabled = true, allowed = true)
        assertEquals(0, state.departingSlot)

        state.syncFolder(FOLDER_B, 1, animationsEnabled = true, allowed = false)
        assertNull("app lock or wipe must immediately drop departing layer", state.departingSlot)
        assertNull(state.departingFolderKey)
        assertEquals(false, state.switching)
    }

    /** A new owner's first pass can carry the old account's folder. Its reset must not slide or close input. */
    @Test fun folderChangeBeforeTheOwnersFirstDrawSettlesAtOnce() {
        val state = ChatFolderTransitionState(FOLDER_A, 1)
        state.syncFolder(null, 0, animationsEnabled = true, allowed = true)
        assertEquals(false, state.switching)
        assertNull(state.departingSlot)
        assertNull(state.pendingStartProgress)
        assertEquals(1f, state.currentProgress(), TOLERANCE)

        state.ownerDrawn = true
        state.syncFolder(FOLDER_A, 1, animationsEnabled = true, allowed = true)
        assertEquals("a drawn owner still slides between folders", true, state.switching)
    }

    /** Explicit unfiltered home chip normalizes with null so switching null <-> home does not slide. */
    @Test fun unfilteredHomeAndNullResolveToOneKeyAndIndex() {
        val homeChips =
            listOf(
                ChatFolderChipModel("home", SystemFolderKind.CHATS, "", 0, unfilteredHome = true),
                ChatFolderChipModel("work", null, "Work", 2),
            )
        assertNull(chatFolderTransitionKey(homeChips, null))
        assertNull(chatFolderTransitionKey(homeChips, "home"))
        assertNull(chatFolderTransitionKey(emptyList(), null))
        assertEquals("work", chatFolderTransitionKey(homeChips, "work"))
        assertEquals(0, chatFolderSelectedIndex(homeChips, null))
        assertEquals(0, chatFolderSelectedIndex(homeChips, "home"))
        assertEquals(1, chatFolderSelectedIndex(homeChips, "work"))
    }

    /**
     * Chips that load for an unchanged unfiltered selection, as after an account switch, keep the page still and
     * tappable.
     */
    @Test fun lateHomeChipKeepsTheUnfilteredPageStillAndTappable() {
        var chips by mutableStateOf(emptyList<ChatFolderChipModel>())
        val clicks = mutableListOf<String?>()
        mount(LayoutDirection.Ltr, onClick = { clicks.add(it) }, chips = { chips }) { null }
        rule.mainClock.autoAdvance = false
        try {
            rule.runOnIdle {
                chips = FOLDER_CHIPS
                Snapshot.sendApplyNotifications()
            }
            rule.mainClock.advanceTimeByFrame()
            assertEquals("the unchanged page does not glide", SOURCE, samplePixel(10, 100))
            rule.onNodeWithTag(FRAME_TAG).performTouchInput { click() }
            rule.runOnIdle { assertEquals(listOf<String?>(null), clicks) }
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    /** Edge-to-edge slide offsets preserve the page gutter and pill glide interpolates bounds linearly. */
    @Test fun slideOffsetsAndPillGlideInterpolateCleanly() {
        val midForward =
            chatFolderSlideOffsets(0.25f, 400f, physicalDirection = 1, hasDepartingSnapshot = true, gutterPx = 16f)
        assertEquals(-104f, midForward.outgoingX, TOLERANCE)
        assertEquals(312f, midForward.incomingX, TOLERANCE)

        val fallback =
            chatFolderSlideOffsets(
                progress = 0f,
                widthPx = 400f,
                physicalDirection = -1,
                hasDepartingSnapshot = false,
                fallbackSlidePx = 36f,
            )
        assertEquals(0f, fallback.outgoingX, TOLERANCE)
        assertEquals(-36f, fallback.incomingX, TOLERANCE)

        val midRect = chatFolderPillGlideRect(Rect(0f, 8f, 80f, 40f), Rect(100f, 8f, 220f, 40f), 0.5f)
        assertEquals(Rect(50f, 8f, 150f, 40f), midRect)
    }

    /**
     * Mounts a 200dp frame whose content is one solid colour per [folder], under the production folder transition.
     * Each page is tagged with its folder ID and reports taps to [onClick].
     */
    private fun mount(
        layoutDirection: LayoutDirection,
        onClick: (String?) -> Unit = {},
        chips: () -> List<ChatFolderChipModel> = { FOLDER_CHIPS },
        destinationColor: () -> Color = { DESTINATION },
        folder: () -> String?,
    ) {
        rule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides layoutDirection) {
                val current = folder()
                val color =
                    when (current) {
                        FOLDER_B -> destinationColor()
                        FOLDER_C -> THIRD
                        else -> SOURCE
                    }
                val transition = rememberChatFolderTransition(OWNER, current, chips(), allowed = true)
                Box(Modifier.size(200.dp).testTag(FRAME_TAG)) {
                    Box(Modifier.fillMaxSize().then(transition)) {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .background(color)
                                .testTag(current.orEmpty())
                                .clickable { onClick(current) },
                        )
                    }
                }
            }
        }
        rule.waitForIdle()
    }

    private fun samplePixel(
        x: Int,
        y: Int,
    ): Color = rule.onNodeWithTag(FRAME_TAG).captureToImage().toPixelMap()[x, y]

    private companion object {
        const val FRAME_TAG = "folder-transition-frame"
        val SOURCE = Color.Blue
        val DESTINATION = Color.Red
        val THIRD = Color.Green
        const val OWNER = "account"
        const val FOLDER_A = "folder-a"
        const val FOLDER_B = "folder-b"
        const val FOLDER_C = "folder-c"
        const val MID_GLIDE_FRAMES = 7
        const val RETARGET_SAMPLE_FRAMES = 3
        const val SETTLE_FRAMES = 24
        const val TOLERANCE = 0.001f
        val FOLDER_CHIPS =
            listOf(
                ChatFolderChipModel(FOLDER_A, SystemFolderKind.CHATS, "", 0, unfilteredHome = true),
                ChatFolderChipModel(FOLDER_B, null, "Work", 0),
                ChatFolderChipModel(FOLDER_C, null, "Friends", 0),
            )
    }
}
