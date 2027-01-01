package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inspector.WindowInspector
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.view.children
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.ui.conversation.messages.MESSAGE_ACTION_MENU_TEST_TAG
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.abs

/** An HTML file in chat, opened in the real reader and drawn by the installed browser. */
@RunWith(AndroidJUnit4::class)
class HtmlFileStillDeviceTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()
    private lateinit var chat: HtmlFileChatFixture

    /** Releases the chat and its stored stills. */
    @After
    fun close() = rule.runOnUiThread { if (::chat.isInitialized) chat.close() }

    /**
     * A file stays plain until it is opened, and its card does not change on screen. The next time the chat is opened,
     * it shows the top of the page like a photo, even after the user scrolled the page. Nothing asked the network for
     * the picture the page links to.
     */
    @Test
    fun openingAFileShowsTheTopOfItsPageInChat() {
        val connections = AtomicInteger()
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
            thread(isDaemon = true) {
                runCatching { while (true) server.accept().use { connections.incrementAndGet() } }
            }
            val linked = "<img src='https://127.0.0.1:${server.localPort}/x' width=50 height=50>"
            show(HtmlChatFile(page(TOP, linked), sent = false))
            Thread.sleep(SETTLE_MILLIS)
            assertPlain()

            open()
            rule.waitUntil("a stored still", WAIT_MILLIS) { chat.stored(0) }
            scrollThePageDown()
            Espresso.pressBack()
            rule.waitUntil(WAIT_MILLIS) { browser() == null }
            assertEquals("a card on screen does not change", 0, stills())
            rule.runOnUiThread { chat.reopen() }
            awaitStill()
            assertTrue("the still shows the top of the page", painted(TOP))
            assertFalse("the part the user scrolled to is not in chat", painted(BELOW))
            assertEquals("a linked picture was requested", 0, connections.get())

            rule.onNodeWithTag(HTML_FILE_STILL_TEST_TAG, useUnmergedTree = true).performTouchInput { swipeUp() }
            assertEquals("the still does not scroll or open anything", null, browser())
            rule.onNodeWithTag(HTML_FILE_STILL_TEST_TAG, useUnmergedTree = true).performClick()
            rule.waitUntil(WAIT_MILLIS) { browser() != null }
        }
    }

    /**
     * Pictures that wait for a download are buttons in the reader and leave their place empty in chat, which cannot
     * offer one. A download that starts with the reader, as for a website that is already allowed, changes nothing.
     */
    @Test
    fun theStillHasNoDownloadButtons() {
        AllowedPictureWebsites.ofThisProcess.allow(ConversationTimelineTestIds.ACCOUNT_REF, listOf("pictures.invalid"))
        val picture = "<div style='height:38px'><img src='https://pictures.invalid/1' width=100 height=30></div>"
        val style = "margin:0;color:#fff;background:${css(TOP)};text-align:center"
        // Both headings must fit inside the bounded capture, along with the picture's empty slot.
        val heading = "margin:0;font-size:26px;line-height:36px"
        val html = "<body style='$style'><h1 style='$heading'>Garden</h1>$picture<h1 style='$heading'>End</h1></body>"
        show(HtmlChatFile(html, sent = false))
        open()
        rule.waitUntil("a stored still", WAIT_MILLIS) { chat.stored(0) }
        rule.waitUntil("the reader displays the page", WAIT_MILLIS) { painted(TOP) }
        Espresso.pressBack()
        rule.waitUntil(WAIT_MILLIS) { browser() == null }
        rule.runOnUiThread { chat.reopen() }
        awaitStill()

        val still = rule.onNodeWithTag(HTML_FILE_STILL_TEST_TAG, useUnmergedTree = true).fetchSemanticsNode()
        val place = still.boundsInWindow
        val screen = checkNotNull(screenshot())
        val across = (place.left + 60).toInt()..(place.right - 60).toInt()
        val drawn =
            ((place.top + 4).toInt()..(place.bottom - 4).toInt()).map { y ->
                across.any { x -> !near(screen.getPixel(x, y), TOP) }
            }
        val lines = drawn.zipWithNext().count { (above, here) -> here && !above }
        assertEquals("only the two headings are drawn", 2, lines)
    }

    /** Leave a draw suspended, switch to Source and let the next rendered view complete the real capture. */
    @Test
    fun goingToSourceDuringCaptureLetsTheReplacementSaveTheStill() {
        val attempts = AtomicInteger()
        val cancellations = AtomicInteger()
        val html = page(TOP)
        rule.runOnUiThread { chat = HtmlFileChatFixture(HtmlChatFile(html, sent = false)) }
        rule.setContent {
            val scope = rememberCoroutineScope()
            val actions =
                remember {
                    TextAttachmentNativeActions(sourceIsCurrent = { true }, shareSource = null, saveSource = null)
                }
            val still =
                remember {
                    HtmlFileStill(chat.captureTarget(0), scope) { view ->
                        if (attempts.incrementAndGet() == 1) {
                            try {
                                awaitCancellation()
                            } finally {
                                cancellations.incrementAndGet()
                            }
                        }
                        captureHtmlStill(view)
                    }
                }
            WhiteNoiseTheme {
                DocumentAttachmentViewer(
                    kind = DocumentAttachmentKind.Html,
                    name = "page.html",
                    account = ConversationTimelineTestIds.ACCOUNT_REF,
                    source = "file",
                    actions = actions,
                    withHtmlBytes = { it(readForHtmlReader(AttachmentPlaintext.Bytes(html.toByteArray()))) },
                    retryLoad = { it() },
                    withPdfFile = {},
                    locked = { false },
                    onOpenExternal = null,
                    onDismiss = {},
                    onPageDrawn = still.saver(actions::isCurrent),
                )
            }
        }
        rule.waitUntil("the original copy starts", WAIT_MILLIS) { attempts.get() == 1 }
        rule.onNodeWithText(rule.activity.getString(R.string.document_source)).performClick()
        rule.waitUntil("the original view is detached", WAIT_MILLIS) { browser() == null }
        rule.onNodeWithText(rule.activity.getString(R.string.document_rendered)).performClick()
        rule.waitUntil("the replacement saves a still", WAIT_MILLIS) { chat.stored(0) }
        assertEquals(2, attempts.get())
        assertEquals(1, cancellations.get())
    }

    /** The browser can lay out an untouched right-to-left page wider than its viewport. */
    @Test
    fun anUntouchedWideRtlPageGivesAStill() {
        val html =
            "<html dir='rtl'><body style='margin:0'>" +
                "<div style='width:2000px;height:80px;background:${css(TOP)}'>עברית</div>" +
                "<div style='width:2000px;height:3000px;background:${css(BELOW)}'></div></body></html>"
        show(HtmlChatFile(html, sent = false))

        open()

        rule.waitUntil("the page opens away from its left edge", WAIT_MILLIS) {
            onBrowser { it.scrollX != 0 && it.scrollY == 0 } == true
        }
        rule.waitUntil("both bands are visible", WAIT_MILLIS) { painted(TOP) && painted(BELOW) }
        rule.waitUntil("the untouched page saves a still", WAIT_MILLIS) { chat.stored(0) }
    }

    /**
     * A new text size loads the page again and returns to where the user was reading. What the user reads there never
     * becomes the still.
     */
    @Test
    fun aRestoredReadingPositionNeverBecomesTheStill() {
        val stills = CopyOnWriteArrayList<Bitmap?>()
        var textSize by mutableFloatStateOf(1f)
        read(page(TOP), { textSize }, stills::add)
        rule.waitUntil(WAIT_MILLIS) { stills.size == 1 }
        scrollThePageDown()
        textSize = 1.5f
        rule.waitForIdle()
        rule.waitUntil("the page again", WAIT_MILLIS) { stills.size == 2 && onBrowser { it.scrollY > 0 } == true }
        val first = checkNotNull(stills.first())
        assertTrue(near(first.getPixel(first.width / 2, first.height - 1), TOP))
        stills.filterNotNull().forEach { still -> assertTrue(near(still.getPixel(still.width / 2, 2), TOP)) }
    }

    /**
     * A swipe before the copy can move a part of the page that scrolls by itself, or the page sideways, while the page
     * still counts as at its top. Such a page gives no still, so that chat never shows another part of it.
     */
    @Test
    fun aPageThatWasTouchedGivesNoStill() {
        val stills = CopyOnWriteArrayList<Bitmap?>()
        val tall = "<div style='height:300vh;background:${css(BELOW)}'></div>"
        val part = "<div style='height:100vh;overflow:auto;background:${css(TOP)}'>$tall</div>"
        read("<body style='margin:0'>$part</body>", { 1f }, stills::add, beforeCopy = {
            val at = SystemClock.uptimeMillis()
            val move = MotionEvent.ACTION_MOVE
            val swipe = listOf(MotionEvent.ACTION_DOWN, move, move, move, MotionEvent.ACTION_UP)
            for ((step, action) in swipe.withIndex()) {
                val y = it.height * (0.8f - 0.1f * step)
                val event = MotionEvent.obtain(at, at + 20L * step, action, it.width / 2f, y, 0)
                it.dispatchTouchEvent(event)
                event.recycle()
            }
        })
        rule.waitUntil(WAIT_MILLIS) { stills.size == 1 }
        assertEquals("the page itself did not scroll", 0, onBrowser { it.scrollY })
        assertNull(stills.single())
    }

    /** A key can move the page after the browser is asked for a still, even while it reports its original position. */
    @Test
    fun aPageThatReceivedAnArrowKeyGivesNoStill() {
        val stills = CopyOnWriteArrayList<Bitmap?>()
        read(page(TOP), { 1f }, stills::add, beforeCopy = { browser ->
            assertEquals(0, browser.scrollX)
            assertEquals(0, browser.scrollY)
            browser.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT))
        })
        rule.waitUntil(WAIT_MILLIS) { stills.size == 1 }
        assertNull(stills.single())
    }

    /**
     * A page with margins keeps its shape: the only thing on it is where and as large as its author put it. The
     * window blocks screenshots here, as a chat's may, which must not turn the still black.
     */
    @Test
    fun theStillKeepsThePagesShape() {
        val stills = CopyOnWriteArrayList<Bitmap?>()
        val place = "position:absolute;left:40px;top:50px;width:200px;height:80px"
        val box = "<div style='$place;background:${css(TOP)}'></div>"
        read("<body style='margin:0;background:#fff'>$box</body>", { 1f }, stills::add, SecureFlagPolicy.SecureOn)
        rule.waitUntil(WAIT_MILLIS) { stills.size == 1 }

        val still = checkNotNull(stills.single())
        val scale = still.width / checkNotNull(onBrowser { it.width / it.resources.displayMetrics.density })
        val end = still.copy(Bitmap.Config.ARGB_8888, true).finished().height
        assertEquals("the still ends with the page's content", 130 * scale + still.width / 32, end.toFloat(), 4f)
        val across = (0 until still.width).filter { near(still.getPixel(it, (90 * scale).toInt()), TOP) }
        val down = (0 until still.height).filter { near(still.getPixel((140 * scale).toInt(), it), TOP) }
        val edges = listOf(40 to across.first(), 240 to across.last(), 50 to down.first(), 130 to down.last())
        edges.forEach { (css, pixel) -> assertEquals("the edge at $css", css * scale, pixel.toFloat(), 3f) }
        val last = still.getPixel(still.width - 1, still.height / 4)
        assertTrue("a scroll bar is not part of the page", near(last, Color.WHITE))
    }

    /** Holding the still opens the message's menu, as on every other message, and not the reader. */
    @Test
    fun holdingTheStillOpensTheMessageMenu() {
        showStill()
        rule.onNodeWithTag(HTML_FILE_STILL_TEST_TAG, useUnmergedTree = true).performTouchInput { longClick() }
        rule.waitUntil("the message menu", WAIT_MILLIS) {
            rule.onAllNodesWithTag(MESSAGE_ACTION_MENU_TEST_TAG).fetchSemanticsNodes().size == 1
        }
        assertEquals("the reader stays closed", null, browser())
    }

    /** TalkBack gets one button for the card. It carries the file's name and type, and activating it opens the page. */
    @Test
    fun talkBackGetsOneButtonWithNameAndType() {
        showStill()
        var card: AccessibilityNodeInfo? = null
        rule.waitUntil("the card for TalkBack", WAIT_MILLIS) {
            val root = InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow
            val buttons = root?.let(::nodesIn).orEmpty().filter { it.isClickable }
            card = buttons.singleOrNull { button -> nodesIn(button).any { "${it.text}" == "page.html" } }
            card != null
        }
        val button = checkNotNull(card)
        assertTrue("TalkBack stops at the card", button.isScreenReaderFocusable)
        val type = rule.activity.getString(R.string.attachment_type_text)
        val spoken = nodesIn(button).flatMap { listOfNotNull(it.text, it.contentDescription) }.map { "$it" }
        assertTrue("the name and type are read: $spoken", spoken.containsAll(listOf("page.html", type)))
        assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        rule.waitUntil("the reader opens", WAIT_MILLIS) { browser() != null }
    }

    /** Opening a page that shows nothing leaves its card plain. */
    @Test
    fun aPageThatShowsNothingLeavesItsCardPlain() {
        show(HtmlChatFile("<body style='background:#fff'></body>"))
        open()
        Thread.sleep(SETTLE_MILLIS)
        Espresso.pressBack()
        rule.waitUntil(WAIT_MILLIS) { browser() == null }
        rule.runOnUiThread { chat.reopen() }
        rule.waitForIdle()
        assertPlain()
    }

    /** Opens a file once and comes back to the chat, which then shows its still. */
    private fun showStill() {
        show(HtmlChatFile(page(TOP), sent = false))
        open()
        rule.waitUntil("a stored still", WAIT_MILLIS) { chat.stored(0) }
        Espresso.pressBack()
        rule.waitUntil(WAIT_MILLIS) { browser() == null }
        rule.runOnUiThread { chat.reopen() }
        awaitStill()
    }

    /** What accessibility services get of [root] and everything in it. */
    private fun nodesIn(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> =
        listOf(root) + (0 until root.childCount).mapNotNull(root::getChild).flatMap(::nodesIn)

    /** Shows [files] in the real chat bubbles, on black. */
    private fun show(vararg files: HtmlChatFile) {
        rule.runOnUiThread { chat = HtmlFileChatFixture(*files) }
        rule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                Box(Modifier.safeDrawingPadding()) {
                    Column { files.indices.forEach { chat.Bubble(it) } }
                }
            }
        }
        rule.waitForIdle()
    }

    /** Reads [html] in a window of its own, as the reader does, and hands over what each load gave as a still. */
    private fun read(
        html: String,
        textSize: () -> Float,
        onStill: (Bitmap?) -> Unit,
        screenshots: SecureFlagPolicy = SecureFlagPolicy.SecureOff,
        beforeCopy: (WebView) -> Unit = {},
    ) {
        val page = runBlocking { LocalHtmlPolicy.sanitize(html) }
        rule.setContent {
            val scope = rememberCoroutineScope()
            Dialog({}, DialogProperties(usePlatformDefaultWidth = false, securePolicy = screenshots)) {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, textSize())) {
                    LocalHtmlView(page, Modifier.fillMaxSize(), onLink = {}, onUnavailable = {}) { browser ->
                        beforeCopy(browser)
                        scope.launch { onStill(captureHtmlStill(browser)) }
                    }
                }
            }
        }
    }

    /** Taps the card of file [index] and waits until its page is in the browser. */
    private fun open(index: Int = 0) {
        rule.onNodeWithTag(chat.card(index)).performClick()
        rule.waitUntil("the reader opens", WAIT_MILLIS) { onBrowser { it.contentHeight > 0 } == true }
    }

    /** Scrolls the reader until only the colour below the top of the page is on screen. */
    private fun scrollThePageDown() {
        rule.waitUntil(WAIT_MILLIS) { onBrowser { it.canScrollVertically(1) } == true }
        rule.waitUntil(WAIT_MILLIS) { painted(TOP) }
        rule.waitUntil(WAIT_MILLIS) {
            onBrowser { it.scrollTo(0, 3 * it.height) }
            painted(BELOW)
        }
    }

    /** Waits for the still in chat and checks its place in the bubble. */
    private fun awaitStill() {
        rule.waitUntil("a still in chat", WAIT_MILLIS) { browser() == null && stills() == 1 && painted(TOP) }
        val still = rule.onNodeWithTag(HTML_FILE_STILL_TEST_TAG, useUnmergedTree = true).getBoundsInRoot()
        val card = rule.onNodeWithTag(chat.card(0)).getBoundsInRoot()
        assertEquals("the still goes to the bubble's edges", Triple(card.left, card.top, card.right), still.edges())
        assertTrue("the name is below the still", still.bottom < card.bottom)
    }

    /** The three edges that a still shares with its bubble. */
    private fun DpRect.edges() = Triple(left, top, right)

    /** Checks that the card is plain and nothing was stored. */
    private fun assertPlain() {
        assertEquals(0, stills())
        assertFalse(chat.stored(0))
    }

    /** How many cards show a still. */
    private fun stills(): Int {
        val shown = rule.onAllNodesWithTag(HTML_FILE_STILL_TEST_TAG, useUnmergedTree = true)
        return shown.fetchSemanticsNodes().size
    }

    /** The reader is a dialog, so its browser is in a window of its own. */
    private fun browser(): WebView? = onBrowser { it }

    /** Runs [block] on the open reader's browser on the main thread, or gives null without one. */
    private fun <T> onBrowser(block: (WebView) -> T): T? {
        var result: T? = null
        rule.runOnUiThread {
            result = WindowInspector.getGlobalWindowViews().firstNotNullOfOrNull(::browserIn)?.let(block)
        }
        return result
    }

    /** Finds the browser in [view] or below it. */
    private fun browserIn(view: View): WebView? {
        if (view is WebView) return view
        return (view as? ViewGroup)?.children?.firstNotNullOfOrNull(::browserIn)
    }

    /** True when the screen shows a visible area of about this [color]. */
    private fun painted(color: Int): Boolean {
        val screen = screenshot() ?: return false
        val hits =
            (0 until screen.height step 8).sumOf { y ->
                (0 until screen.width step 8).count { x -> near(screen.getPixel(x, y), color) }
            }
        screen.recycle()
        return hits > 100
    }

    /** The whole screen, with pixels that can be read. */
    private fun screenshot(): Bitmap? {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        return automation.takeScreenshot()?.copy(Bitmap.Config.ARGB_8888, false)
    }

    /** True when [pixel] is [color], apart from small rounding of the screen. */
    private fun near(
        pixel: Int,
        color: Int,
    ) = listOf<(Int) -> Int>(Color::red, Color::green, Color::blue).all { abs(it(pixel) - it(color)) < 24 }

    private companion object {
        const val WAIT_MILLIS = 20_000L
        const val SETTLE_MILLIS = 2_000L
        const val TOP = Color.MAGENTA
        const val BELOW = Color.CYAN

        /** More than a still's height of [top] with a word on it, then many screens of another colour. */
        fun page(
            top: Int,
            extra: String = "",
        ) = "<body style='margin:0'><div style='height:1000px;background:${css(top)}'>Word$extra</div>" +
            "<div style='height:9000px;background:${css(BELOW)}'></div></body>"

        /** Writes [color] as a page does. */
        fun css(color: Int) = "#%06x".format(color and 0xffffff)
    }
}
