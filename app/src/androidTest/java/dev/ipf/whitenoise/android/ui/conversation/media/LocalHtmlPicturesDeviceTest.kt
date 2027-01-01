package dev.ipf.whitenoise.android.ui.conversation.media

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.view.children
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.abs

/** The installed browser: it paints this app's pictures and reaches no network, whatever the page asks for. */
@RunWith(AndroidJUnit4::class)
class LocalHtmlPicturesDeviceTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val confirm =
        InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.document_pictures_allow)

    /** Every accepted format goes through the received-file viewer and the real isolated decoder, and is painted. */
    @Test
    fun embeddedPicturesPaint() {
        val html = pictures.values.joinToString("") { "<img src='$it' width=100%>" }
        rule.setContent { WhiteNoiseTheme { Viewer(html) } }
        awaitPainted(*pictures.keys.toIntArray())
    }

    /** A linked picture is a button until it is tapped and its website confirmed, then it is painted. */
    @Test
    fun linkedPicturePaintsOnlyAfterTheTap() {
        val requested = AtomicInteger()
        val page = "<body style='margin:0'><img src='https://pictures.example/x' width=100% height=300 alt=Garden>"
        open(page) {
            requested.incrementAndGet()
            pictureBytes
        }
        Thread.sleep(SETTLE_MILLIS)
        assertEquals("nothing may be requested before the tap", 0, requested.get())
        assertFalse(painted(Color.MAGENTA))
        tapPicture()
        assertEquals("the list of websites is not consent yet", 0, requested.get())
        rule.onNodeWithText(confirm).performClick()
        awaitPainted(Color.MAGENTA)
        assertEquals(1, requested.get())
    }

    /** An already allowed picture paints in the reader only after the clean opening pixels have been copied. */
    @Test
    fun anAllowedPicturePaintsAfterTheStillIsCopied() {
        val still = AtomicReference<Bitmap?>()
        val fetches = AtomicInteger()
        val page =
            "<body style='margin:0;background:#fff'><h1>Garden</h1>" +
                "<img src='https://pictures.example/x' width=100% height=150 alt=Garden>"
        open(
            page,
            allowedHost = "pictures.example",
            onStill = still::set,
        ) {
            checkNotNull(still.get()) { "the fetch began before the copy" }
            fetches.incrementAndGet()
            pictureBytes
        }
        awaitPainted(Color.MAGENTA)
        val captured = checkNotNull(still.get())
        assertEquals(1, fetches.get())
        assertFalse(
            "the downloaded picture is missing from the still",
            (0 until captured.height step 4).any { row ->
                (0 until captured.width step 4).any { col -> captured.getPixel(col, row) == Color.MAGENTA }
            },
        )
    }

    /** The page is loaded again to show its pictures, scrolled as far down as before. */
    @Test
    fun aDownloadKeepsTheScrollOffset() {
        val filler = "<p>" + "Tomatoes and beans. ".repeat(2_000) + "</p>"
        val state = open("<body style='margin:0'><img src='https://a.example/x' width=100%>$filler") { pictureBytes }
        rule.waitUntil(WAIT_MILLIS) { onBrowser { it?.canScrollVertically(1) } == true }
        Thread.sleep(SETTLE_MILLIS)
        tapPicture()
        val (first, offset) =
            checkNotNull(
                onBrowser { browser ->
                    browser?.scrollTo(0, browser.height)
                    browser?.let { it to it.scrollY }
                },
            )
        assertTrue(offset > 0)
        rule.onNodeWithText(confirm).performClick()
        rule.waitUntil(WAIT_MILLIS) { state.waiting.isEmpty() }
        rule.waitUntil("a new page near $offset", WAIT_MILLIS) {
            onBrowser { it != null && it !== first && abs(it.scrollY - offset) < 50 } == true
        }
    }

    /** Scrolling during capture starts and ends on the same interactive page, even inside a scrollable panel. */
    @Test
    fun scrollingDuringTheCopyIsKept() {
        val panel =
            "<div style='height:240px;overflow:auto'><div style='height:240px;background:blue'></div>" +
                "<div style='height:300px;background:magenta'></div></div>"
        var copied: (() -> Unit)? = null
        open("<body style='margin:0'>$panel<img src='https://a.example/x' width=100%>", { _, done -> copied = done })
        rule.waitUntil("the page as it opened", WAIT_MILLIS) {
            copied != null && onBrowsers { it.size == 2 && it.all { page -> page.contentHeight > 0 } } == true
        }
        val primary = checkNotNull(onBrowsers { it.first() })
        swipePanel(primary)
        rule.runOnUiThread { checkNotNull(copied)() }

        rule.waitUntil("only the interactive page remains", WAIT_MILLIS) { onBrowsers { it.size } == 1 }
        awaitPainted(Color.MAGENTA)
        assertSame(primary, onBrowser { it })
        assertEquals(0, onBrowser { it?.scrollY })
    }

    /** Scrolls within the page's panel, using screen coordinates just like a finger. */
    private fun swipePanel(browser: WebView) {
        val (x, y, density) =
            checkNotNull(
                onBrowser {
                    val origin = IntArray(2).also(browser::getLocationOnScreen)
                    Triple(
                        origin[0] + browser.width / 2f,
                        origin[1].toFloat(),
                        browser.resources.displayMetrics.density,
                    )
                },
            )
        val start = SystemClock.uptimeMillis()
        for (step in 0..10) {
            val action =
                when (step) {
                    0 -> MotionEvent.ACTION_DOWN
                    10 -> MotionEvent.ACTION_UP
                    else -> MotionEvent.ACTION_MOVE
                }
            val position = y + (200 - 17 * step) * density
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, position, 0)
            InstrumentationRegistry.getInstrumentation().sendPointerSync(event)
            event.recycle()
            SystemClock.sleep(24)
        }
    }

    /** A picture whose size the sender gave takes exactly the space its button held. */
    @Test
    fun aPictureOfKnownSizeMovesNothing() {
        val filler = "<p>" + "Tomatoes and beans. ".repeat(2_000) + "</p>"
        open("<body style='margin:0'><img src='https://a.example/x' width=400 height=100>$filler") { pictureBytes }
        rule.waitUntil(WAIT_MILLIS) { onBrowser { it?.canScrollVertically(1) } == true }
        Thread.sleep(SETTLE_MILLIS)
        val height = onBrowser { it?.contentHeight }
        tapPicture()
        rule.onNodeWithText(confirm).performClick()
        awaitPainted(Color.MAGENTA)
        assertEquals(height, onBrowser { it?.contentHeight })
    }

    /** Taps the picture's button, which stands in the top corner of the page, until the websites are listed. */
    private fun tapPicture() {
        val (x, y) =
            checkNotNull(
                onBrowser { browser ->
                    browser?.let {
                        val corner = IntArray(2).also(it::getLocationOnScreen)
                        val inside = 30 * it.resources.displayMetrics.density
                        corner[0] + inside to corner[1] + inside
                    }
                },
            )
        val began = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(began, SystemClock.uptimeMillis(), action, x, y, 0)
            InstrumentationRegistry.getInstrumentation().sendPointerSync(event)
        }
        rule.waitUntil(WAIT_MILLIS) { rule.onAllNodesWithText(confirm).fetchSemanticsNodes().isNotEmpty() }
    }

    /** Runs [block] with the reader's browser, or with null when there is none. */
    private fun <T> onBrowser(block: (WebView?) -> T): T? {
        var result: T? = null
        rule.runOnUiThread { result = block(browserIn(rule.activity.window.decorView)) }
        return result
    }

    /** Runs [block] with every page of the reader, the one on top last. */
    private fun <T> onBrowsers(block: (List<WebView>) -> T): T? {
        var result: T? = null
        rule.runOnUiThread { result = block(browsersIn(rule.activity.window.decorView)) }
        return result
    }

    private fun browsersIn(view: View): List<WebView> =
        if (view is WebView) {
            listOf(view)
        } else {
            (view as? ViewGroup)
                ?.children
                ?.flatMap(::browsersIn)
                ?.toList()
                .orEmpty()
        }

    /** The browser in [view]. */
    private fun browserIn(view: View): WebView? {
        if (view is WebView) return view
        return (view as? ViewGroup)?.children?.firstNotNullOfOrNull(::browserIn)
    }

    /**
     * Loads markup that never went through the policy, so only the browser's own containment stands between it and a
     * server on this device. A plain WebView with the same markup proves that the server would have noticed.
     */
    @Test
    fun theBrowserNeverReachesTheNetwork() =
        withServer { address, connections ->
            val markup = requestsTo(address)
            val page = runBlocking { LocalHtmlPolicy.sanitize("<p>x</p>") }.copy(html = markup)
            rule.setContent { LocalHtmlView(page, onLink = {}, onUnavailable = {}) }
            rule.waitForIdle()
            Thread.sleep(SETTLE_MILLIS)
            assertEquals("the reader's browser reached the network", 0, connections.get())
            showPlainBrowser(markup)
            rule.waitUntil(WAIT_MILLIS) { connections.get() > 0 }
        }

    /**
     * A browser follows connection hints past every one of its own limits, so the whole viewer opens a file full of
     * them. The plain WebView holds nothing but the hints, which proves that they do connect.
     */
    @Test
    fun openingAFileMakesNoConnection() =
        withServer { address, connections ->
            val hints = "<link rel=preconnect href='$address'><LINK rel='dns-prefetch preconnect' href='$address'>"
            val picture = "<img src='${pictures.values.first()}' width=100%>"
            val html = "$hints$picture<svg>$hints</svg><x-y>$hints</x-y>${requestsTo(address)}"
            rule.setContent { WhiteNoiseTheme { Viewer(html) } }
            awaitPainted(pictures.keys.first())
            Thread.sleep(SETTLE_MILLIS)
            assertEquals("opening the file reached the network", 0, connections.get())
            showPlainBrowser(hints)
            rule.waitUntil(WAIT_MILLIS) { connections.get() > 0 }
        }

    /** Markup that asks [address] for something in every way a page can, other than a connection hint. */
    private fun requestsTo(address: String) =
        "<style>@import '$address/import';@font-face{font-family:x;src:url($address/font)}" +
            "p{font-family:x;background:url($address/css)}</style><p>Text</p><img src='$address/img'>" +
            "<img srcset='$address/srcset 1x'><svg><image href='$address/svg' width=9 height=9 /></svg>" +
            "<link rel=stylesheet href='$address/sheet'><iframe src='$address/frame'></iframe>" +
            "<video src='$address/video' poster='$address/poster'></video>"

    /** Runs [block] with the address of a server on this device and the number of connections it has had. */
    private fun withServer(block: (address: String, connections: AtomicInteger) -> Unit) {
        val connections = AtomicInteger()
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
            thread(isDaemon = true) {
                runCatching {
                    while (true) server.accept().use { connections.incrementAndGet() }
                }
            }
            block("https://127.0.0.1:${server.localPort}", connections)
        }
    }

    /** The viewer a received HTML file opens in, dialog included. */
    @Composable
    private fun Viewer(html: String) =
        DocumentAttachmentViewer(
            kind = DocumentAttachmentKind.Html,
            name = "page.html",
            account = "account",
            source = "file",
            actions =
                remember {
                    TextAttachmentNativeActions(sourceIsCurrent = { true }, shareSource = null, saveSource = null)
                },
            withHtmlBytes = { it(readForHtmlReader(AttachmentPlaintext.Bytes(html.toByteArray()))) },
            retryLoad = { it() },
            withPdfFile = {},
            locked = { false },
            onOpenExternal = null,
            onDismiss = {},
        )

    /** Shows the same page in a browser without the reader's limits, as proof that the test would notice a request. */
    @SuppressLint("SetTextI18n")
    private fun showPlainBrowser(markup: String) =
        rule.runOnUiThread {
            val browser = WebView(rule.activity)
            val size = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            rule.activity.addContentView(browser, size)
            browser.loadDataWithBaseURL(null, markup, "text/html", "UTF-8", null)
        }

    /** Opens [html] in the production reader body with the app's real picture decoder. */
    private fun open(
        html: String,
        onPageDrawn: HtmlPageDrawn? = null,
        allowedHost: String? = null,
        onStill: ((Bitmap?) -> Unit)? = null,
        fetch: HtmlPictureFetch = { error("no request expected") },
    ): HtmlDocumentState {
        val actions = TextAttachmentNativeActions(sourceIsCurrent = { true }, shareSource = null, saveSource = null)
        val allowed = AllowedPictureWebsites()
        allowedHost?.let { allowed.allow("account", listOf(it)) }
        val state =
            HtmlDocumentState(
                account = "account",
                file = "file",
                labels = HtmlPictureLabels("Download picture", "Retry"),
                isCurrent = actions::isCurrent,
                sourcePicture = { "" },
                allowed = allowed,
                fetch = fetch,
            )
        val session = HtmlReaderSession(state)
        rule.setContent {
            val scope = rememberCoroutineScope()
            val capture: HtmlPageDrawn? =
                onStill?.let {
                    { page, done ->
                        scope.launch {
                            try {
                                it(captureHtmlStill(page))
                            } finally {
                                done()
                            }
                        }
                    }
                }
            WhiteNoiseTheme {
                val reader: @Composable () -> Unit = {
                    Column {
                        HtmlDocumentReader(
                            session = session,
                            name = "page.html",
                            sourceTab = false,
                            actions = actions,
                            withHtmlBytes = { it(readForHtmlReader(AttachmentPlaintext.Bytes(html.toByteArray()))) },
                            retryLoad = { it() },
                            locked = { false },
                            onOpenExternal = null,
                            onPageDrawn = capture ?: onPageDrawn,
                        )
                    }
                    HtmlReaderDialogs(session, actions)
                }
                if (capture == null) reader() else Dialog({}, DialogProperties(usePlatformDefaultWidth = false), reader)
            }
        }
        rule.waitUntil(WAIT_MILLIS) { state.page != null || state.error != null }
        return state
    }

    /** Waits until the screen shows an area of each of [colors]. */
    private fun awaitPainted(vararg colors: Int) {
        rule.waitUntil("${colors.map(Integer::toHexString)} on screen", WAIT_MILLIS) { colors.all(::painted) }
    }

    /** True when the screen shows a visible area of about this [color], which JPEG may shift slightly. */
    private fun painted(color: Int): Boolean {
        val screen =
            InstrumentationRegistry
                .getInstrumentation()
                .uiAutomation
                .takeScreenshot()
                ?.copy(Bitmap.Config.ARGB_8888, false) ?: return false
        var hits = 0
        for (y in 0 until screen.height step 8) {
            for (x in 0 until screen.width step 8) {
                val pixel = screen.getPixel(x, y)
                val close =
                    abs(Color.red(pixel) - Color.red(color)) < 24 &&
                        abs(Color.green(pixel) - Color.green(color)) < 24 &&
                        abs(Color.blue(pixel) - Color.blue(color)) < 24
                if (close) hits++
            }
        }
        screen.recycle()
        return hits > 100
    }

    private companion object {
        const val WAIT_MILLIS = 20_000L
        const val SETTLE_MILLIS = 3_000L

        // Two frames of 4 x 1 pixels, of which the reader shows the first.
        const val GREEN_THEN_BLACK_GIF =
            "R0lGODlhBAABAIAAAAD/AAAAACH/C05FVFNDQVBFMi4wAwEAAAAh+QQAMgAAACwAAAAABAABAAACAwQIFAAh+QQAMgAAACwAAAAABAAB" +
                "AAACA0yYFAA7"

        val pictureBytes by lazy { encoded(Bitmap.CompressFormat.PNG, Color.MAGENTA) }

        /** A wide strip of each colour, in a format of its own. */
        val pictures =
            mapOf(
                Color.MAGENTA to "data:image/png;base64," + text(encoded(Bitmap.CompressFormat.PNG, Color.MAGENTA)),
                Color.CYAN to "data:image/jpeg;base64," + text(encoded(Bitmap.CompressFormat.JPEG, Color.CYAN)),
                Color.YELLOW to
                    "data:image/webp;base64," + text(encoded(Bitmap.CompressFormat.WEBP_LOSSLESS, Color.YELLOW)),
                Color.GREEN to "data:image/gif;base64,$GREEN_THEN_BLACK_GIF",
            )

        /** [bytes] as the base64 text of an embedded picture. */
        fun text(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

        /** A picture of one [color] in the given [format]. */
        fun encoded(
            format: Bitmap.CompressFormat,
            color: Int,
        ): ByteArray {
            val bitmap = Bitmap.createBitmap(400, 100, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
            return ByteArrayOutputStream().also { bitmap.compress(format, 90, it) }.toByteArray()
        }
    }
}
