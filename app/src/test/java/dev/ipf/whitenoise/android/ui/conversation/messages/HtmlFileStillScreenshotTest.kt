@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.messages

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.cacheMediaPlaintext
import dev.ipf.whitenoise.android.state.cacheMediaThumbnail
import dev.ipf.whitenoise.android.state.mediaCacheKey
import dev.ipf.whitenoise.android.ui.conversation.media.HTML_FILE_STILL_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.media.HTML_STILL_EDGE_PX
import dev.ipf.whitenoise.android.ui.conversation.media.SINGLE_MEDIA_MAX_EXTENT_DP
import dev.ipf.whitenoise.android.ui.conversation.media.fileAttachmentCardTestTag
import dev.ipf.whitenoise.android.ui.conversation.media.finished
import dev.ipf.whitenoise.android.ui.screenshot.ShotsClockRule
import dev.ipf.whitenoise.android.ui.screenshot.ShotsLook
import dev.ipf.whitenoise.android.ui.screenshot.setScaledContent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** HTML files in chat: one nobody opened, one with a dark page, and a sent one with a long name and a short page. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h720dp-mdpi")
@OptIn(ExperimentalCoroutinesApi::class)
class HtmlFileStillScreenshotTest : MessageBubbleScreenshotFixtures() {
    @get:Rule val composeRule = createComposeRule(effectContext = UnconfinedTestDispatcher())

    @get:Rule val clock = ShotsClockRule(timeFormat = "12")
    private val appState = fileFooterAppState(ApplicationProvider.getApplicationContext())
    private val controller = fixtureController(appState)
    private val unopened = htmlMessage(index = 1, fileName = "packing-list.html", mine = false)
    private val darkPage = htmlMessage(index = 2, fileName = "trip-plan.html", mine = false)
    private val lightPage = htmlMessage(index = 3, fileName = "invoice-for-the-garden-house-march.html", mine = true)

    /** Releases the chat. */
    @After fun releaseController() = controller.onCleared()

    /** Light theme. */
    @Test fun light() = capture("light", ShotsLook.Light)

    /** Dark theme. */
    @Test fun dark() = capture("dark", ShotsLook.Dark)

    /** Black theme: the card is black and only the pages have colours of their own. */
    @Test fun amoled() = capture("amoled", ShotsLook.Amoled)

    /** The largest text, right to left. */
    @Test
    @Config(qualifiers = "en-rUS-w360dp-h1000dp-mdpi")
    fun amoledLargeRtl() = capture("amoled_large_rtl", ShotsLook.AmoledLargeRtl)

    /** Long Hebrew and Arabic names keep their extension below the still, in a chat of either direction. */
    @Test
    fun rightToLeftNames() {
        val hebrew = "\u05EA\u05D5\u05DB\u05E0\u05D9\u05EA \u05D4\u05D2\u05D9\u05E0\u05D4 ".repeat(4).trim()
        val arabic = "\u062A\u0642\u0631\u064A\u0631 ".repeat(8).trim()
        val named =
            listOf(hebrew, arabic).mapIndexed { index, name -> htmlMessage(index + 5, "$name.html", mine = index == 1) }
        named.forEach {
            appState.cacheMediaPlaintext(key(it), byteArrayOf(1, 2, 3, 4))
            appState.cacheMediaThumbnail(key(it), page(Color.WHITE, Color.BLACK, lines = 0), HTML_STILL_EDGE_PX)
        }
        composeRule.setScaledContent(ShotsLook.Light) {
            Column {
                for ((direction, message) in LayoutDirection.entries.zip(named)) {
                    CompositionLocalProvider(LocalLayoutDirection provides direction) {
                        InertMessageBubble(message, controller, appState)
                    }
                }
            }
        }
        composeRule.awaitFileCardActionsReady(expectedCards = named.size)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/html_file_still_right_to_left_names.png")
    }

    private fun capture(
        name: String,
        look: ShotsLook,
    ) {
        val messages = listOf(unopened, darkPage, lightPage)
        messages.forEach { appState.cacheMediaPlaintext(key(it), byteArrayOf(1, 2, 3, 4)) }
        val long = page(Color.rgb(16, 24, 40), Color.WHITE, lines = 2)
        val short = page(Color.WHITE, Color.rgb(30, 30, 30), lines = 0)
        appState.cacheMediaThumbnail(key(darkPage), long, HTML_STILL_EDGE_PX)
        appState.cacheMediaThumbnail(key(lightPage), short, HTML_STILL_EDGE_PX)
        composeRule.setScaledContent(look) { Chat(messages) }
        composeRule.awaitFileCardActionsReady(expectedCards = messages.size)
        composeRule.onAllNodesWithTag(HTML_FILE_STILL_TEST_TAG, useUnmergedTree = true).assertCountEquals(2)
        assertFillsTheBubble()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/html_file_still_$name.png")
    }

    /** On a wide screen the still fills its bubble too, but is no taller than a photo. */
    @Test
    @Config(qualifiers = "en-rUS-w900dp-h720dp-mdpi")
    fun aWideScreenHasNoTallerStill() {
        appState.cacheMediaPlaintext(key(lightPage), byteArrayOf(1, 2, 3, 4))
        appState.cacheMediaThumbnail(key(lightPage), page(Color.WHITE, Color.BLACK, lines = 2), HTML_STILL_EDGE_PX)
        composeRule.setScaledContent(ShotsLook.Light) { Chat(listOf(lightPage)) }
        composeRule.awaitFileCardActionsReady(expectedCards = 1)
        val still = composeRule.onNodeWithTag(HTML_FILE_STILL_TEST_TAG, useUnmergedTree = true).getBoundsInRoot()

        assertEquals(MessageBubbleMaxWidth, still.right - still.left)
        assertEquals(SINGLE_MEDIA_MAX_EXTENT_DP, (still.bottom - still.top).value, 1f)
    }

    /** Where the still is higher than a photo, a wide screen shows no line that its lower edge would cut through. */
    @Test
    @Config(qualifiers = "en-rUS-w900dp-h720dp-mdpi")
    fun aWideScreenCutsNoLine() = assertNoCutLine("wide", lightPage, darkPage)

    /** The same on a phone that lies on its side, which has the height for one card. */
    @Test
    @Config(qualifiers = "en-rUS-w891dp-h411dp-land-420dpi")
    fun aPhoneOnItsSideCutsNoLine() = assertNoCutLine("landscape", darkPage)

    /** Shows [pages] of text, dark ones with a sidebar, and finds only the background at each still's lower edge. */
    private fun assertNoCutLine(
        name: String,
        vararg pages: TimelineMessage,
    ) {
        val backgrounds = pages.map { if (it === darkPage) Color.rgb(16, 24, 40) else Color.WHITE }
        pages.zip(backgrounds).forEach { (message, background) ->
            appState.cacheMediaPlaintext(key(message), byteArrayOf(1, 2, 3, 4))
            val still = textPage(background, sidebar = message === darkPage)
            appState.cacheMediaThumbnail(key(message), still, HTML_STILL_EDGE_PX)
        }
        composeRule.setScaledContent(ShotsLook.Light) { Chat(pages.toList()) }
        composeRule.awaitFileCardActionsReady(expectedCards = pages.size)
        val stills = composeRule.onAllNodesWithTag(HTML_FILE_STILL_TEST_TAG, useUnmergedTree = true)
        backgrounds.forEachIndexed { index, background ->
            val plain =
                androidx.compose.ui.graphics
                    .Color(background)
            composeRule.waitUntil("no cut line in still $index", 10_000) {
                val shown = stills[index].captureToImage().toPixelMap()
                (shown.width / 4 until shown.width * 3 / 4).all { shown[it, shown.height - 2] == plain }
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/html_file_still_$name.png")
    }

    /** The still of a page full of text lines, one of which every wide card's lower edge cuts through. */
    private fun textPage(
        background: Int,
        sidebar: Boolean,
    ): Bitmap {
        val still = Bitmap.createBitmap(1080, 720, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(still).apply { drawColor(background) }
        val paint = Paint().apply { color = if (background == Color.WHITE) Color.BLACK else Color.WHITE }
        for (y in 52 until 720 step 48) canvas.drawRect(260f, y.toFloat(), 1000f - y % 7 * 30f, y + 30f, paint)
        paint.color = Color.rgb(70, 130, 220)
        if (sidebar) canvas.drawRect(0f, 0f, 180f, 720f, paint)
        return still.finished()
    }

    @Composable
    private fun Chat(messages: List<TimelineMessage>) =
        Column(
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            messages.forEach { InertMessageBubble(it, controller, appState) }
        }

    private fun htmlMessage(
        index: Int,
        fileName: String,
        mine: Boolean,
    ) = fileTimelineMessage(index = index, fileName = fileName, mine = mine, mediaType = "text/html")

    private fun key(message: TimelineMessage) = mediaCacheKey(ACCOUNT_REF, GROUP_ID, message.record.messageIdHex, 0)

    /** A name that fits on the plain card is not shortened below the still, beside the time and delivery state. */
    @Test
    @Config(qualifiers = "en-rUS-w411dp-h720dp-mdpi")
    fun aNameThatFitsTheCardFitsBelowTheStill() {
        val name = "invoice-1042-bicycle-workshop.html"
        val sent = htmlMessage(index = 4, fileName = name, mine = true)
        appState.cacheMediaPlaintext(key(sent), byteArrayOf(1, 2, 3, 4))
        appState.cacheMediaThumbnail(key(sent), page(Color.WHITE, Color.BLACK, lines = 0), HTML_STILL_EDGE_PX)
        composeRule.setScaledContent(ShotsLook.Light) { Chat(listOf(sent)) }
        composeRule.awaitFileCardActionsReady(expectedCards = 1)
        val layouts = mutableListOf<TextLayoutResult>()
        composeRule
            .onNodeWithText(name, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }

        assertFalse(layouts.single().isLineEllipsized(0))
    }

    /** A still is as wide as the bubble of a plain card, goes up to its edges, and ends with what is on its page. */
    private fun assertFillsTheBubble() {
        val stills = composeRule.onAllNodesWithTag(HTML_FILE_STILL_TEST_TAG, useUnmergedTree = true)
        val cards = listOf(darkPage, lightPage).map { fileAttachmentCardTestTag(it.record.messageIdHex, 0) }
        val plain = composeRule.onNodeWithTag(fileAttachmentCardTestTag(unopened.record.messageIdHex, 0))
        val bubble = plain.getBoundsInRoot().run { right - left } + ConversationMessageMetrics.RichOuterInset * 2
        val senderPhoto = MessageBubbleSenderAvatarSlotWidth // Which a sent message leaves to its bubble.
        cards.zip(listOf(175f, 168.2f)).forEachIndexed { index, (tag, height) ->
            val still = stills[index].getBoundsInRoot()
            val card = composeRule.onNodeWithTag(tag).getBoundsInRoot()
            assertEquals("a plain card's bubble", bubble + senderPhoto * index, still.right - still.left)
            assertEquals("no empty band", height, (still.bottom - still.top).value, 1f)
            assertEquals(Triple(card.left, card.top, card.right), Triple(still.left, still.top, still.right))
        }
    }

    /** The still of a page with a heading, a bar chart and [lines] of text. */
    private fun page(
        background: Int,
        text: Int,
        lines: Int,
    ): Bitmap {
        val still = Bitmap.createBitmap(768, 512, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(still).apply { drawColor(background) }
        val paint = Paint().apply { color = text }
        canvas.drawRect(40f, 40f, 480f, 90f, paint)
        repeat(lines) { canvas.drawRect(40f, 420f + it * 34f, 700f - it * 60f, 436f + it * 34f, paint) }
        paint.color = Color.rgb(70, 130, 220)
        listOf(90f, 150f, 120f, 210f, 180f, 240f).forEachIndexed { bar, height ->
            canvas.drawRect(40f + bar * 118f, 390f - height, 130f + bar * 118f, 390f, paint)
        }
        return still.finished()
    }
}
