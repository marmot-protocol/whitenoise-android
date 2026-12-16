package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.updateWideGroupMessagesGlobalDefault
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleMaxWidth
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubbleColumnTestTag
import dev.ipf.whitenoise.android.ui.screenshot.ShotsClockRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Long messages in a conversation pane as wide as a tablet's (#3685): bubbles stop at
 * [MessageBubbleMaxWidth] instead of stretching across the pane.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w1280dp-h800dp-mdpi")
class WidePaneBubbleWidthScreenshotTest : WideGroupMessagesTestFixtures() {
    @get:Rule val composeRule = createComposeRule()

    @get:Rule val clock = ShotsClockRule()

    /** Restores the global Wide default and releases the poll fixture's controller. */
    @After
    fun releaseController() {
        pollState.updateWideGroupMessagesGlobalDefault(false)
        pollController.onCleared()
    }

    /** Incoming and outgoing long messages both stop at the cap beside the sender photo column. */
    @Test
    fun standardBubblesStopAtTheCap() = assertCappedBubbles(wide = false)

    /** Wide group messages drops the photo column but keeps the cap. */
    @Test
    fun wideGroupBubblesStopAtTheCap() = assertCappedBubbles(wide = true)

    /** Golden: a group transcript in a tablet-wide pane, light theme. */
    @Test
    fun tabletPaneLight() = capture("wide_pane_bubbles_light", dark = false)

    /** Golden: the same transcript in the dark theme with Wide group messages on. */
    @Test
    fun tabletPaneWideDark() = capture("wide_pane_bubbles_wide_dark", dark = true, wide = true)

    /** Golden: right-to-left at 200% text keeps the cap and mirrors the alignment. */
    @Test
    fun tabletPaneRtlLarge() = capture("wide_pane_bubbles_rtl_large", dark = true, amoled = true, rtl = true)

    /** Asserts both long bubbles, incoming and outgoing, are exactly [MessageBubbleMaxWidth] wide. */
    private fun assertCappedBubbles(wide: Boolean) {
        pollState.updateWideGroupMessagesGlobalDefault(wide)
        nameIncomingSender()
        val controller = threeMemberController()
        val rows = rows()
        composeRule.setContent { Transcript(rows = rows, controller = controller, width = PANE_WIDTH, height = 520.dp) }
        composeRule.waitForIdle()
        listOf(rows[0], rows[2]).forEach { row ->
            val bounds =
                composeRule
                    .onNodeWithTag(messageBubbleColumnTestTag(row.record.messageIdHex), useUnmergedTree = true)
                    .getUnclippedBoundsInRoot()
            assertEquals(MessageBubbleMaxWidth.value, bounds.width.value, 1f)
        }
        controller.onCleared()
    }

    /** Records the [rows] transcript in a tablet-wide pane as the baseline [name]. */
    private fun capture(
        name: String,
        dark: Boolean,
        amoled: Boolean = false,
        rtl: Boolean = false,
        wide: Boolean = false,
    ) {
        pollState.updateWideGroupMessagesGlobalDefault(wide)
        nameIncomingSender()
        val controller = threeMemberController()
        composeRule.setContent {
            Transcript(
                rows = rows(),
                dark = dark,
                amoled = amoled,
                rtl = rtl,
                fontScale = if (rtl) 2f else 1f,
                controller = controller,
                width = PANE_WIDTH,
                height = if (rtl) 720.dp else 520.dp,
            )
        }
        composeRule.onNodeWithTag("compact-transcript").captureRoboImage("src/test/snapshots/$name.png")
        controller.onCleared()
    }

    /** Two incoming and two outgoing messages, one long and one short on each side. */
    private fun rows() =
        listOf(
            message(
                1,
                3600uL,
                text =
                    "On a tablet the conversation pane is far wider than a phone, so a long message used to " +
                        "run across the whole pane and every line took a full turn of the head to read. " +
                        "Bubbles now stop at a comfortable reading width.",
            ),
            message(2, 3650uL, text = "Short replies stay short."),
            message(
                3,
                3700uL,
                mine = true,
                text =
                    "Outgoing messages follow the same limit, so both sides of the conversation keep lines " +
                        "short enough to read and the gap between them shows who said what.",
            ),
            message(4, 3760uL, mine = true, text = "Nice."),
        )

    private companion object {
        /** The conversation pane beside a 420dp list on a 1280dp-wide tablet. */
        val PANE_WIDTH: Dp = 859.dp
    }
}
