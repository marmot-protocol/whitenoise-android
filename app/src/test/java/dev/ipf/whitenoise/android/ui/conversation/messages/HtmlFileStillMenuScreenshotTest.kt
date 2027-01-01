package dev.ipf.whitenoise.android.ui.conversation.messages

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.roundToIntRect
import androidx.compose.ui.unit.toRect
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/** The open message menu shows an HTML file with its still, and all of the name and time below it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h720dp-mdpi")
@OptIn(ExperimentalCoroutinesApi::class)
class HtmlFileStillMenuScreenshotTest : MessageBubbleScreenshotFixtures() {
    @get:Rule val composeRule = createComposeRule(effectContext = UnconfinedTestDispatcher())

    @get:Rule val clock = ShotsClockRule(timeFormat = "12")
    private val appState = fileFooterAppState(ApplicationProvider.getApplicationContext())
    private val controller = fixtureController(appState)

    /** Releases the chat. */
    @After fun releaseController() = controller.onCleared()

    /** A message from someone else. */
    @Test fun received() = check("received", mine = false, ShotsLook.Light)

    /** The user's own message, whose last line also has the delivery state. */
    @Test fun sent() = check("sent", mine = true, ShotsLook.Light)

    /** Large text, where the time has a line of its own. */
    @Test fun receivedLargeText() = check("received_large", mine = false, ShotsLook(fontScale = 2f))

    /** The user's own message in large text and the black theme. */
    @Test fun sentLargeText() = check("sent_large", mine = true, ShotsLook.Amoled.copy(fontScale = 2f))

    /** Opens the menu of a message and compares the text below the still with the same text in the chat. */
    private fun check(
        name: String,
        mine: Boolean,
        look: ShotsLook,
    ) {
        val message = fileTimelineMessage(index = 1, fileName = "trip-plan.html", mine = mine, mediaType = "text/html")
        val key = mediaCacheKey(ACCOUNT_REF, GROUP_ID, message.record.messageIdHex, 0)
        val page = Bitmap.createBitmap(768, 512, Bitmap.Config.ARGB_8888).apply { eraseColor(PAGE) }
        appState.cacheMediaPlaintext(key, byteArrayOf(1, 2, 3, 4))
        appState.cacheMediaThumbnail(key, page, HTML_STILL_EDGE_PX)
        val heights = mutableSetOf<Int>()
        var menuOpen by mutableStateOf(false)
        composeRule.setScaledContent(look) {
            Box(Modifier.fillMaxSize(), Alignment.Center) {
                Box(Modifier.onSizeChanged { heights += it.height }) {
                    InertMessageBubble(message, controller, appState, isActionMenuOpen = menuOpen)
                }
            }
        }
        composeRule.awaitFileCardActionsReady(expectedCards = 1)
        val inChat = lastLines(composeRule.onRoot())
        val texts =
            mapOf("name" to hasText("trip-plan.html"), "time" to hasTime()).mapValues { (_, matcher) ->
                inChat.letters(composeRule.onNode(matcher, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot)
            }
        composeRule.runOnIdle { menuOpen = true }
        val menu = composeRule.onAllNodesWithTag(MESSAGE_ACTION_MENU_TEST_TAG, useUnmergedTree = true)
        composeRule.waitUntil(MENU_TIMEOUT_MS) {
            composeRule.onAllNodes(isRoot())[0].captureToImage()
            menu.fetchSemanticsNodes().any { SemanticsProperties.PaneTitle in it.config }
        }
        // The row in the chat gives way once the menu has drawn the message, which only a picture makes it do here.
        repeat(3) {
            composeRule.waitForIdle()
            composeRule.onAllNodes(isRoot()).run { fetchSemanticsNodes().indices.forEach { get(it).captureToImage() } }
        }

        val preview = composeRule.onNodeWithTag("message-actions-preview", useUnmergedTree = true)
        captureScreenRoboImage("src/test/snapshots/html_file_still_menu_$name.png")
        val inMenu = lastLines(preview)
        assertEquals("height of the text below the still", inChat.height.toFloat(), inMenu.height.toFloat(), 2f)
        texts.forEach { (text, place) ->
            val ink = inChat.ink(place)
            assertTrue("the $text is in the chat", ink > 1f)
            val same = inMenu.ink(place.translate(inMenu.corner - inChat.corner))
            assertEquals("the whole $text is in the menu", ink, same, ink * 0.05f)
        }
        assertEquals("the bubble's colour behind the text", inChat.background, inMenu.background)
        assertEquals("heights of the row in the chat", 1, heights.size)
    }

    /** The time of a message, such as 9:41. */
    private fun hasTime() =
        SemanticsMatcher("shows a time") { node ->
            val texts = node.config.getOrNull(SemanticsProperties.Text).orEmpty()
            texts.any { Regex("\\d{1,2}:\\d{2}.*").matches(it.text) }
        }

    /**
     * The text below a still: its [height] from the top of the highest letter to the bottom of the lowest one, and its
     * upper left [corner]. The menu's edge lies closer to the text than the still's edge in the chat.
     */
    private class LastLines(
        val height: Int,
        val background: Color,
        val corner: Offset,
        private val pixels: PixelMap,
    ) {
        /** The part of [place] that the letters in it take up. */
        fun letters(place: Rect): Rect {
            val area = place.roundToIntRect()
            val rows = (area.top until area.bottom).filter { y -> (area.left until area.right).any { isInk(it, y) } }
            val columns = (area.left until area.right).filter { x -> rows.any { isInk(x, it) } }
            return IntRect(columns.first(), rows.first(), columns.last() + 1, rows.last() + 1).toRect()
        }

        private fun isInk(
            x: Int,
            y: Int,
        ) = pixels[x, y] != background

        /** How much text is in [place]. Soft edges count in part, so a fraction of a pixel's shift changes little. */
        fun ink(place: Rect): Float {
            val area = place.roundToIntRect().intersect(IntRect(0, 0, pixels.width, pixels.height))
            return (area.top until area.bottom)
                .flatMap { y -> (area.left until area.right).map { x -> pixels[x, y] } }
                .fold(0f) { sum, color -> sum + abs(color.green - background.green) }
        }
    }

    /** Finds the text below the still in the picture of [node]. */
    private fun lastLines(node: SemanticsNodeInteraction): LastLines {
        val pixels = node.captureToImage().toPixelMap()
        val page = Color(PAGE)
        val center = pixels.width / 2
        val end = (0 until pixels.height).last { pixels[center, it] == page }
        val columns = (0 until pixels.width).filter { pixels[it, end] == page }.let { it.first() + 3..it.last() - 3 }
        val background = pixels[columns.first, end + 2]
        val text =
            (end + 2 until pixels.height)
                .takeWhile { pixels[columns.first, it] == background }
                .filter { y -> columns.any { pixels[it, y] != background } }
        val left = columns.first { x -> text.any { pixels[x, it] != background } }
        val corner = Offset(left.toFloat(), text.first().toFloat())
        return LastLines(text.last() - text.first() + 1, background, corner, pixels)
    }

    private companion object {
        const val MENU_TIMEOUT_MS = 15_000L
        val PAGE = android.graphics.Color.rgb(70, 130, 220)
    }
}
