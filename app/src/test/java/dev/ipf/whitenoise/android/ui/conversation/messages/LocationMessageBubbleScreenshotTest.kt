@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.ui.screenshot.ShotsClockRule
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Renders the real message-bubble route for maps links, bare and inside prose. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h730dp-mdpi")
@OptIn(ExperimentalCoroutinesApi::class)
class LocationMessageBubbleScreenshotTest : MessageBubbleFileAttachmentFixtures() {
    @get:Rule val composeRule = createComposeRule(effectContext = UnconfinedTestDispatcher())

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val appState = fileFooterAppState(context)
    private val controller = fixtureController(appState)

    @get:Rule val clock = ShotsClockRule(timeFormat = "12")

    @After fun releaseController() = controller.onCleared()

    /**
     * Both messages draw the card. The prose message keeps its text under the
     * card; the bare share lets the card replace its text.
     */
    @Test fun mapsLinkDrawsCardAndKeepsSurroundingProse() {
        val inProse =
            fileTimelineMessage(
                index = 30,
                fileName = "",
                caption = "Meet me at the north gate\nhttps://maps.google.com/maps?q=52.520008,13.404954",
                attachments = emptyList(),
            )
        val bare =
            fileTimelineMessage(
                index = 31,
                fileName = "",
                mine = true,
                caption = "Location: https://maps.google.com/maps?q=52.520008,13.404954",
                attachments = emptyList(),
            )
        composeRule.setContent {
            WhiteNoiseTheme {
                Surface {
                    Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        LocationMessage(inProse)
                        LocationMessage(bare)
                    }
                }
            }
        }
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

    @Composable
    private fun LocationMessage(item: TimelineMessage) = InertMessageBubble(item, controller, appState)
}
