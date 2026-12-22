package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.cacheThumbnail
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.appString
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.enableAutomaticImages
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.IOException

/**
 * An album tile showing a cached image opens the viewer on tap after its sharper load fails, as the single-image
 * bubble does. A tile showing nothing keeps Retry.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GridTileSharperLoadFailureTest {
    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var controller: ConversationController
    private var opens = 0

    @Before
    fun setUp() {
        fixture = MediaDownloadIntegrationFixture()
        controller = fixture.groupController()
        fixture.enableAutomaticImages()
    }

    @After
    fun tearDown() {
        fixture.close()
    }

    @Test
    fun aTileShowingACachedThumbnailOpensTheViewerAfterTheSharperLoadFails() {
        val thumbnail = Bitmap.createBitmap(SMALL_EDGE, SMALL_EDGE, Bitmap.Config.ARGB_8888)
        controller.cacheThumbnail(request(0).messageIdHex, 0, thumbnail, SMALL_EDGE)
        composeRule.setContent { WhiteNoiseTheme { GridTile() } }
        awaitTransfers(1)
        composeRule.runOnIdle { fixture.calls.single().fail(IOException("download failed")) }
        composeRule.waitForIdle()
        composeRule.onAllNodesWithContentDescription(appString(R.string.media_tap_to_retry)).assertCountEquals(0)
        composeRule.onNodeWithTag(TILE_TAG).performClick()
        composeRule.runOnIdle { assertEquals("a tap on the visible image did not open the viewer", 1, opens) }
        assertEquals("a tap on the visible image retried the transfer", 0, fixture.retryDemands.get())
        assertEquals("a tap on the visible image started a transfer", 1, fixture.calls.size)
    }

    @Test
    fun aTileShowingNothingStillRetriesAfterAFailedLoad() {
        composeRule.setContent { WhiteNoiseTheme { GridTile() } }
        awaitTransfers(1)
        composeRule.runOnIdle { fixture.calls.single().fail(IOException("download failed")) }
        val retry = appString(R.string.media_tap_to_retry)
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            composeRule.onAllNodesWithContentDescription(retry).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(TILE_TAG).performClick()
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            fixture.retryDemands.get() > 0 || fixture.calls.size > 1
        }
        composeRule.runOnIdle { assertEquals("a tap on Retry opened the viewer", 0, opens) }
    }

    private fun awaitTransfers(count: Int) {
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            fixture.calls.size == count
        }
    }

    @Composable
    private fun GridTile() {
        MediaImageGridTile(
            messageIdHex = request(0).messageIdHex,
            attachmentIndex = 0,
            reference = reference(0),
            controller = controller,
            appState = fixture.state,
            mine = false,
            onTap = { opens++ },
            overflowCount = 0,
            modifier = Modifier.size(TILE_SIZE).testTag(TILE_TAG),
        )
    }

    private companion object {
        const val TILE_TAG = "sharper-load-tile"
        const val WAIT_MILLIS = 20_000L
        const val SMALL_EDGE = 16
        val TILE_SIZE = 240.dp
    }
}
