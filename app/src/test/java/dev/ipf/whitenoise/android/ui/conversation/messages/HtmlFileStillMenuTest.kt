package dev.ipf.whitenoise.android.ui.conversation.messages

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.ipf.whitenoise.android.state.cacheMediaPlaintext
import dev.ipf.whitenoise.android.state.cacheMediaThumbnail
import dev.ipf.whitenoise.android.state.mediaCacheKey
import dev.ipf.whitenoise.android.ui.conversation.media.HTML_STILL_EDGE_PX
import dev.ipf.whitenoise.android.ui.screenshot.ShotsClockRule
import dev.ipf.whitenoise.android.ui.screenshot.ShotsLook
import dev.ipf.whitenoise.android.ui.screenshot.setScaledContent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The open message menu shows an HTML file with its still, and all of the name and time below it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h720dp-mdpi")
@OptIn(ExperimentalCoroutinesApi::class)
class HtmlFileStillMenuTest : MessageBubbleScreenshotFixtures() {
    @get:Rule val composeRule = createComposeRule(effectContext = UnconfinedTestDispatcher())

    @get:Rule val clock = ShotsClockRule(timeFormat = "12")
    private val appState = fileFooterAppState(ApplicationProvider.getApplicationContext())
    private val controller = fixtureController(appState)

    /** Releases the chat. */
    @After fun releaseController() = controller.onCleared()

    @Test fun received() = check("received", mine = false, ShotsLook.Light)

    @Test fun sent() = check("sent", mine = true, ShotsLook.Light)

    @Test fun receivedLargeText() = check("received_large", mine = false, ShotsLook(fontScale = 2f))

    @Test fun sentLargeText() = check("sent_large", mine = true, ShotsLook.Amoled.copy(fontScale = 2f))

    private fun check(
        name: String,
        mine: Boolean,
        look: ShotsLook,
    ) {
        val message = fileTimelineMessage(index = 1, fileName = "trip-plan.html", mine = mine, mediaType = "text/html")
        val key = mediaCacheKey(ACCOUNT_REF, GROUP_ID, message.record.messageIdHex, 0)
        val page = Bitmap.createBitmap(768, 512, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(70, 130, 220)) }
        appState.cacheMediaPlaintext(key, byteArrayOf(1, 2, 3, 4))
        appState.cacheMediaThumbnail(key, page, HTML_STILL_EDGE_PX)
        composeRule.setScaledContent(look) {
            Box(Modifier.fillMaxSize(), Alignment.Center) {
                InertMessageBubble(message, controller, appState, isActionMenuOpen = true)
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("message-actions-preview", useUnmergedTree = true).assertExists()
        captureScreenRoboImage("src/test/snapshots/html_file_still_menu_$name.png")
    }
}
