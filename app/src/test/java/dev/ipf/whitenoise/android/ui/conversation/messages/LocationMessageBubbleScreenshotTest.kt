package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import org.junit.Test
import org.robolectric.annotation.Config

/** Renders the real message-bubble route for maps links, bare and inside prose. */
@Config(qualifiers = "en-rUS-w360dp-h730dp-mdpi")
class LocationMessageBubbleScreenshotTest : MessageBubbleV2ClockedScreenshotTest() {
    /**
     * Both messages draw the card. The prose message keeps its text under the
     * card; the bare share lets the card replace its text.
     */
    @Test fun mapsLinkDrawsCardAndKeepsSurroundingProse() {
        val inProse =
            textTimelineMessage(
                index = 30,
                body = "Meet me at the north gate\nhttps://maps.google.com/maps?q=52.520008,13.404954",
            )
        val bare =
            textTimelineMessage(
                index = 31,
                body = "Location: https://maps.google.com/maps?q=52.520008,13.404954",
                mine = true,
            )
        setSurfaceBubbleColumn(inProse, bare)
        val cardTitle = context.getString(R.string.share_location_title)
        composeRule.onAllNodesWithText(cardTitle, useUnmergedTree = true).assertCountEquals(2)
        composeRule
            .onAllNodesWithText("Meet me at the north gate", substring = true, useUnmergedTree = true)
            .assertCountEquals(1)
        composeRule
            .onAllNodesWithText("maps.google.com", substring = true, useUnmergedTree = true)
            .assertCountEquals(1)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/location_bubbles_bare_and_in_prose_light.png")
    }
}
