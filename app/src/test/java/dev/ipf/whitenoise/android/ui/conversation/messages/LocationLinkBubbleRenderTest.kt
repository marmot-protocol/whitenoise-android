package dev.ipf.whitenoise.android.ui.conversation.messages

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.ui.screenshot.ShotsClockRule
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Verifies real MessageBubble rendering for Apple Maps and OpenStreetMap coordinate links with remote media
 * auto-downloads disabled: cards render locally, surrounding prose and unrelated links stay visible, bare links
 * replace raw text, and tapping opens maps with the parsed coordinates.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h730dp-mdpi")
@OptIn(ExperimentalCoroutinesApi::class)
class LocationLinkBubbleRenderTest : MessageBubbleFileAttachmentFixtures() {
    @get:Rule val composeRule = createComposeRule(effectContext = UnconfinedTestDispatcher())

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val appState = fileFooterAppState(context)
    private val controller = fixtureController(appState)

    @get:Rule val clock = ShotsClockRule(timeFormat = "12")

    @After fun releaseController() = controller.onCleared()

    @Test
    fun thirdPartyMapLinksRenderCardWithoutRemotePreviewsAndOpenOnTap() {
        for (type in MediaAutoDownloadType.entries) {
            for (network in MediaAutoDownloadNetwork.entries) {
                appState.setMediaAutoDownload(type, network, false)
            }
        }
        val appleInProse =
            fileTimelineMessage(
                index = 40,
                fileName = "",
                caption =
                    "Meet at the park (https://maps.apple.com/place?coordinate=37.3346%2C-122.009). " +
                        "Menu: https://example.org/menu",
                attachments = emptyList(),
            )
        val bareOsm =
            fileTimelineMessage(
                index = 41,
                fileName = "",
                mine = true,
                caption = "https://www.openstreetmap.org/?mlat=48.8566&mlon=2.3522#map=15/48.80/2.30",
                attachments = emptyList(),
            )
        composeRule.setContent {
            WhiteNoiseTheme {
                Surface {
                    Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        InertMessageBubble(appleInProse, controller, appState)
                        InertMessageBubble(bareOsm, controller, appState)
                    }
                }
            }
        }
        val cardTitle = context.getString(R.string.share_location_title)
        composeRule.onAllNodesWithText(cardTitle, useUnmergedTree = true).assertCountEquals(2)
        composeRule
            .onAllNodesWithText("Meet at the park", substring = true, useUnmergedTree = true)
            .assertCountEquals(1)
        composeRule
            .onAllNodesWithText("example.org/menu", substring = true, useUnmergedTree = true)
            .assertCountEquals(1)
        composeRule
            .onAllNodesWithText("openstreetmap.org", substring = true, useUnmergedTree = true)
            .assertCountEquals(0)

        composeRule.onNodeWithText("37.334600, -122.009000", useUnmergedTree = true).performClick()
        val intent = requireNotNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("https://maps.google.com/maps?q=37.334600,-122.009000", intent.dataString)
    }
}
