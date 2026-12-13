package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.AppThemeMode
import dev.ipf.whitenoise.android.ui.conversation.share.SHARED_USER_FOOTER_ACTION_TAG
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * Pins the real [MessageBubble] for a message whose whole body is one npub: the bubble hugs the profile card
 * and "View profile" shares the footer row with the time and delivery state.
 */
@Config(qualifiers = "en-rUS-w360dp-h640dp-mdpi")
class MessageBubbleSharedUserScreenshotTest : MessageBubbleV2ClockedScreenshotTest() {
    /** Received and sent npub-only bubbles in the light theme. */
    @Test fun sharedUserRowsLight() = capture("light", AppThemeMode.Light)

    /** Dark theme keeps the card inside the bubble with the footer below it. */
    @Test fun sharedUserRowsDark() = capture("dark", AppThemeMode.Dark)

    /** Mirrored rows at 200% text wrap the footer row instead of clipping the action or the time. */
    @Test fun sharedUserRowsRtlLarge() = capture("rtl_large", AppThemeMode.Light, rtlLarge = true)

    /** Renders one received and one sent npub-only row, records [name], and checks one footer action per row. */
    private fun capture(
        name: String,
        mode: AppThemeMode,
        rtlLarge: Boolean = false,
    ) {
        val rows =
            listOf(
                textTimelineMessage(240, "nostr:$SHARED_NPUB", mine = false),
                textTimelineMessage(241, SHARED_NPUB, mine = true),
            )
        setThemedBubbleRows(rows, mode, rtlLarge)
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/message_bubble_shared_user_rows_$name.png")
        // One action per card, and it lives in the footer row rather than under the identity.
        composeRule.onAllNodesWithText("View profile", useUnmergedTree = true).assertCountEquals(rows.size)
        composeRule
            .onAllNodesWithTag(SHARED_USER_FOOTER_ACTION_TAG, useUnmergedTree = true)
            .assertCountEquals(rows.size)
    }

    private companion object {
        const val SHARED_NPUB = "npub180cvv07tjdrrgpa0j7j7tmnyl2yr6yr7l8j4s3evf6u64th6gkwsyjh6w6"
    }
}
