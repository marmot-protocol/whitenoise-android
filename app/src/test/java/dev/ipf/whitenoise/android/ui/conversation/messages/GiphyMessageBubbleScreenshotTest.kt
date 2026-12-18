package dev.ipf.whitenoise.android.ui.conversation.messages

import android.app.Application
import android.content.Intent
import androidx.compose.material3.Surface
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performFirstLinkClick
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.MarkdownAutolinkKindFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.whitenoise.android.ui.autolinkFixture
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Renders the real message-bubble route for iOS GIPHY envelopes and checks footer ownership. */
@Config(qualifiers = "en-rUS-w360dp-h730dp-mdpi")
class GiphyMessageBubbleScreenshotTest : MessageBubbleV2ClockedScreenshotTest() {
    /** Direct links and whitespace-wrapped iOS envelopes both render as inline cards. */
    @Test fun realGiphyMessagesKeepAttributionAndMetadataTogether() {
        val incoming = textTimelineMessage(20, "https://media3.giphy.com/media/v1.encoded/200_d.gif")
        val outgoingUrl = "https://media.giphy.com/media/def/giphy.gif"
        val outgoing =
            textTimelineMessage(
                index = 21,
                body = " \r\n$outgoingUrl \t\r\nvia GIPHY · Long creator attribution\r\n",
                mine = true,
            )
        setSurfaceBubbleColumn(incoming, outgoing)
        composeRule.onAllNodesWithTag("giphy.attribution", useUnmergedTree = true).assertCountEquals(2)
        composeRule.onAllNodesWithTag("giphy.message-footer", useUnmergedTree = true).assertCountEquals(2)
        composeRule.onAllNodesWithText("1:00\u202FAM", useUnmergedTree = true).assertCountEquals(2)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/giphy_real_bubbles_light.png")
    }

    /** A rejected rich envelope remains a link rather than an inert compact-preview label. */
    @Test fun rejectedEnvelopeKeepsLink() {
        val url = "https://media3.giphy.com/media/v1.encoded/200_d.gif"
        val body = "$url\nvia GIPHY · Late Night with Seth Meyers\nextra"
        val fixture = textTimelineMessage(22, body)
        val document =
            markdown(body).copy(
                blocks =
                    listOf(
                        MarkdownBlockFfi.Paragraph(
                            listOf(
                                autolinkFixture(
                                    url = url,
                                    kind = MarkdownAutolinkKindFfi.URI,
                                    classification = MarkdownLinkDestinationKindFfi.WEB,
                                ),
                                MarkdownInlineFfi.Text("\nvia GIPHY · Late Night with Seth Meyers\nextra"),
                            ),
                        ),
                    ),
            )
        val item = fixture.copy(record = fixture.record.copy(contentTokens = document))
        composeRule.setContent { WhiteNoiseTheme { Surface { Bubble(item) } } }
        composeRule.onAllNodesWithTag("giphy.attribution", useUnmergedTree = true).assertCountEquals(0)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/giphy_fallback_link_light.png")
        composeRule.onNodeWithText(url, substring = true).performFirstLinkClick()
        val opened = shadowOf(context as Application).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, opened?.action)
        assertEquals(url, opened?.dataString)
    }
}
