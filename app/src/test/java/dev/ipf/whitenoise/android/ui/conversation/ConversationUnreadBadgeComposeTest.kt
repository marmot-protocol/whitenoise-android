package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The jump badge count has one owner and holds across window replacements without flashing (#2726). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ConversationUnreadBadgeComposeTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** The screen's inputs, as Compose state so a test can replace the window like a page would. */
    private class Inputs {
        var timeline by mutableStateOf<List<TimelineMessage>>(emptyList())
        var readAnchor by mutableStateOf<String?>(null)
        var projection by mutableStateOf<Int?>(null)
        var windowReachesTail by mutableStateOf(true)
        var anchored by mutableStateOf(true)

        /** The count the last composition handed to the button, for assertions about a single composition. */
        var lastComposedCount: Int? = null

        /** How many times the harness composed, so a test can wait for exactly the next composition. */
        var compositions = 0

        /** What the owner returned and whether the flag was set, as the last composition saw them. */
        var lastTrace: String = ""
    }

    /** Mounts the real badge owner feeding the real button. */
    private fun mount(inputs: Inputs) {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true) {
                val ui =
                    rememberConversationUnreadBadgeCount(
                        identity = "chat",
                        anchored = inputs.anchored,
                        timeline = inputs.timeline,
                        readAnchorMessageId = inputs.readAnchor,
                        projectionUnread = inputs.projection,
                        windowReachesTail = inputs.windowReachesTail,
                    )
                inputs.lastComposedCount = ui.count
                inputs.lastTrace = "anchored=${inputs.anchored} ui=$ui"
                inputs.compositions += 1
                ConversationJumpToNewestButton(unreadIncomingCount = ui.count, onClick = {})
            }
        }
    }

    /** Steps [frames] frames one at a time. */
    private fun assertBadgeThroughFrames(
        expected: String?,
        previous: String? = expected,
        frames: Int = 3,
    ) {
        repeat(frames) {
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.onNodeWithText("0").assertDoesNotExist()
            // A frame may still show the previous number. When either side is "no badge", an absent
            // badge is one of the two legitimate states, so only the final frame is pinned to [expected].
            if (expected != null && previous != null) {
                val shown = listOf(expected, previous).distinct()
                assertTrue(
                    "badge must read one of $shown on every frame",
                    shown.any { composeRule.onAllNodesWithText(it).fetchSemanticsNodes().isNotEmpty() },
                )
            }
        }
        if (expected != null) composeRule.onNodeWithText(expected).assertExists()
    }

    /** The jump control announces the actual unread count once, even when the badge shows `999+`. */
    @Test
    fun jumpControlAnnouncesTheActualUnreadCountBeyondTheVisualCap() {
        var count by mutableIntStateOf(1030)
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true) {
                ConversationJumpToNewestButton(unreadIncomingCount = count, onClick = {})
            }
        }
        // The badge shows `999+` but is hidden from accessibility services, so the control speaks its count once.
        composeRule
            .onNodeWithText("999+")
            .assertExists()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.HideFromAccessibility))
        composeRule
            .onNodeWithContentDescription("Jump to newest, 1030 unread messages")
            .assertExists()
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Text))
        composeRule.runOnIdle { count = 1 }
        composeRule.onNodeWithContentDescription("Jump to newest, 1 unread message").assertExists()
        composeRule.runOnIdle { count = 0 }
        composeRule.onNodeWithContentDescription("Jump to newest").assertExists()
    }

    /** Three backward pages, the second evicting the anchor itself, leave the number where it was on every frame. */
    @Test
    fun badgeHoldsAcrossBackwardPagesAndNeverShowsZero() {
        val inputs =
            Inputs().apply {
                timeline = rows(0, 200)
                readAnchor = "r194"
                projection = 5
            }
        mount(inputs)
        composeRule.onNodeWithText("5").assertExists()
        composeRule.mainClock.autoAdvance = false

        inputs.timeline = rows(0, 150)
        inputs.windowReachesTail = false
        assertBadgeThroughFrames("5")
        inputs.timeline = rows(0, 100)
        assertBadgeThroughFrames("5")
        inputs.timeline = rows(0, 50)
        assertBadgeThroughFrames("5")
        inputs.timeline = rows(0, 200)
        inputs.windowReachesTail = true
        assertBadgeThroughFrames("5")
    }

    /** With nothing unread the button carries no badge through every page, and the first arrival shows as 1. */
    @Test
    fun noUnreadShowsNoBadgeThroughPagesUntilAnArrival() {
        val inputs =
            Inputs().apply {
                timeline = rows(0, 200)
                readAnchor = "r199"
                projection = 0
            }
        mount(inputs)
        composeRule.onNodeWithText("0").assertDoesNotExist()
        composeRule.mainClock.autoAdvance = false

        inputs.timeline = rows(0, 150)
        inputs.windowReachesTail = false
        assertBadgeThroughFrames(null)
        inputs.timeline = rows(0, 100)
        assertBadgeThroughFrames(null)
        composeRule.onNodeWithText("50").assertDoesNotExist()
        composeRule.onNodeWithText("100").assertDoesNotExist()

        inputs.projection = 1
        assertBadgeThroughFrames("1", previous = null)
    }

    /** The `999+` cap (#2970) holds across a page, steps to an exact count in a partial window, recounts at tail. */
    @Test
    fun nineHundredNinetyNinePlusHoldsAcrossPagesAndStepsDownAsRowsAreRead() {
        val inputs =
            Inputs().apply {
                timeline = rows(0, 1100)
                readAnchor = "r79"
                projection = 1020
            }
        mount(inputs)
        composeRule.onNodeWithText("999+").assertExists()
        composeRule.onNodeWithText("99+").assertDoesNotExist()
        composeRule.mainClock.autoAdvance = false

        inputs.timeline = rows(0, 150)
        inputs.windowReachesTail = false
        assertBadgeThroughFrames("999+")
        inputs.readAnchor = "r109"
        assertBadgeThroughFrames("990", previous = "999+")
        inputs.timeline = rows(0, 1100)
        inputs.windowReachesTail = true
        assertBadgeThroughFrames("990")
    }

    @Test
    fun midHistoryOpenShowsTheProjectionAcrossForwardPages() {
        val inputs =
            Inputs().apply {
                timeline = rows(0, 50)
                readAnchor = "r10"
                projection = 300
                windowReachesTail = false
            }
        mount(inputs)
        composeRule.onNodeWithText("300").assertExists()
        composeRule.mainClock.autoAdvance = false

        inputs.timeline = rows(0, 100)
        assertBadgeThroughFrames("300")
        composeRule.onNodeWithText("39").assertDoesNotExist()
        composeRule.onNodeWithText("89").assertDoesNotExist()
        inputs.timeline = rows(0, 150)
        assertBadgeThroughFrames("300")
    }

    /** Mounted already anchored, the very first frame carries the number rather than gaining it a frame later. */
    @Test
    fun firstFrameCarriesTheCountWhenAlreadyAnchored() {
        val inputs =
            Inputs().apply {
                timeline = rows(0, 200)
                readAnchor = "r194"
                projection = 5
            }
        composeRule.mainClock.autoAdvance = false
        mount(inputs)

        composeRule.onNodeWithText("5").assertExists()
        composeRule.onNodeWithText("0").assertDoesNotExist()
    }

    /** A chat that anchors after mounting carries its number on the first anchored frame, not one frame later. */
    @Test
    fun anchoringAfterMountSeedsTheCountOnTheFirstAnchoredFrame() {
        val inputs =
            Inputs().apply {
                timeline = rows(0, 200)
                readAnchor = "r194"
                projection = 5
                anchored = false
            }
        mount(inputs)
        composeRule.onNodeWithText("5").assertDoesNotExist()
        composeRule.mainClock.autoAdvance = false

        val before = inputs.compositions
        inputs.anchored = true
        // A write from the test thread reaches the recomposer only once its snapshot is applied; the
        // recomposition then lands on the next frame the clock hands out. Wait for exactly that one.
        Snapshot.sendApplyNotifications()
        var frames = 0
        while (inputs.compositions == before && frames < 5) {
            composeRule.mainClock.advanceTimeByFrame()
            frames++
        }

        // The very first anchored composition already hands the button its number.
        assertEquals(
            "frames=$frames compositions=${inputs.compositions - before} ${inputs.lastTrace}",
            5,
            inputs.lastComposedCount,
        )
        composeRule.onNodeWithText("0").assertDoesNotExist()
        assertBadgeThroughFrames("5", previous = null, frames = 2)
    }

    /** Received rows `r<from>`..`r<until - 1>`. */
    private fun rows(
        from: Int,
        until: Int,
    ): List<TimelineMessage> = (from until until).map { received("r$it") }

    private fun received(id: String): TimelineMessage =
        ConversationCoreRecords.receivedRow(
            id,
            "text-$id",
            sender = "peer",
        )
}
