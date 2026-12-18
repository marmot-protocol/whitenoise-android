package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.conversation.messages.SWIPE_TEST_HOST_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.SWIPE_TEST_MESSAGE_ID
import dev.ipf.whitenoise.android.ui.conversation.messages.SwipeTestBubbleHost
import dev.ipf.whitenoise.android.ui.conversation.messages.messageReplySwipeGlyphTestTag
import dev.ipf.whitenoise.android.ui.conversation.messages.swipeTestSurface
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * Deterministic mid-swipe captures for a reacted message: the held drag must
 * render the bubble and its reaction chip translated together. The settled
 * state is covered by the existing bubble baselines, which this change leaves
 * pixel-identical at rest.
 */
@Config(qualifiers = "w400dp-h800dp-mdpi")
class MessageBubbleSwipeScreenshotTest : ShotsComposeV2Test() {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    @get:Rule val clock = ShotsClockRule()

    /** Incoming reacted text held mid-swipe in the dark theme. */
    @Test fun midSwipeReactedIncomingDark() {
        captureMidSwipe(mine = false, rtl = false, amoled = false, path = "message_swipe_reaction_dark.png")
    }

    /** RTL keeps the chip attached to the translated bubble mid-swipe. */
    @Test fun midSwipeReactedIncomingRtl() {
        captureMidSwipe(mine = false, rtl = true, amoled = false, path = "message_swipe_reaction_rtl.png")
    }

    private fun captureMidSwipe(
        mine: Boolean,
        rtl: Boolean,
        amoled: Boolean,
        path: String,
    ) {
        val surface = swipeTestSurface(context, reacted = true, mine = mine, media = false)
        composeRule.setContent {
            SwipeTestBubbleHost(surface = surface, rtl = rtl, amoled = amoled)
        }
        val host = composeRule.onNodeWithTag(SWIPE_TEST_HOST_TAG)
        host.performTouchInput {
            down(if (rtl) centerRight else centerLeft)
            moveBy(Offset(if (rtl) -DRAG_PX else DRAG_PX, 0f))
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(messageReplySwipeGlyphTestTag(SWIPE_TEST_MESSAGE_ID), true).assertExists()
        host.captureRoboImage("src/test/snapshots/$path")
        host.performTouchInput { cancel() }
        composeRule.waitForIdle()
    }

    private companion object {
        const val DRAG_PX = 90f
    }
}
