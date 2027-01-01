package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.net.Uri
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebView
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.view.children
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowWebView
import java.util.Collections

/** The real reader body: a request is made only after the websites were allowed, and ends once it may not go on. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalCoroutinesApi::class)
class HtmlPictureDownloadControlsTest {
    @get:Rule val compose = createComposeRule()

    private val copyClock = TestCoroutineScheduler()
    private val copyDispatcher = StandardTestDispatcher(copyClock)
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val requested = Collections.synchronizedList(mutableListOf<String>())
    private val cancelled = Collections.synchronizedList(mutableListOf<String>())
    private var current by mutableStateOf(true)
    private var locked by mutableStateOf(false)
    private var shown by mutableStateOf(true)
    private var sourceTab by mutableStateOf(false)
    private var failing = false
    private var answer: ByteArray? = null
    private val allowed = AllowedPictureWebsites()
    private val owner =
        object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
        }
    private val allow = context.getString(R.string.document_pictures_allow)
    private val progress = context.getString(R.string.document_pictures_downloading)
    private var root: View? = null

    /** Every website is listed, and only the confirmation starts a request. */
    @Test fun websitesAreListedAndConfirmedFirst() {
        show("a.example", "b.example", "c.example")
        tapPicture()
        for (website in listOf("a.example", "b.example", "c.example")) {
            compose.onNodeWithText(website, substring = true).assertExists()
        }
        compose.onNodeWithText(context.getString(R.string.cancel)).performClick()
        awaitNoDialog()
        assertTrue("reading the list is not consent", requested.isEmpty())
        tapPicture()
        compose.onNodeWithText(allow).performClick()
        awaitRequest()
        assertEquals(listOf("https://a.example/0"), requested.toList())
    }

    /** A single website is named before anything is requested as well. */
    @Test fun oneWebsiteIsNamedAndConfirmedFirst() {
        show("a.example", "a.example")
        tapPicture()
        compose.onNodeWithText("a.example", substring = true).assertExists()
        assertTrue(requested.isEmpty())
        compose.onNodeWithText(allow).performClick()
        awaitRequest()
    }

    /** A running download shows a line over the page, which stays where it is, and ignores further taps. */
    @Test fun aDownloadShowsProgressWithoutMovingThePage() {
        show("a.example")
        val top = compose.runOnIdle { IntArray(2).also { browser().getLocationInWindow(it) } }
        startDownload()
        compose.onNodeWithContentDescription(progress).assertIsDisplayed()
        assertArrayEquals(top, compose.runOnIdle { IntArray(2).also { browser().getLocationInWindow(it) } })
        tapPicture()
        compose.onNodeWithText(allow).assertDoesNotExist()
        assertEquals(1, requested.size)
    }

    /** A failed download ends the line, and the same box offers another try. */
    @Test fun aFailedDownloadCanBeRepeatedFromTheSameBox() {
        failing = true
        show("a.example")
        startDownload()
        awaitRetry()
        tapPicture()
        compose.onNodeWithText(allow).assertDoesNotExist()
        compose.waitUntil(5_000) { requested.size == 2 }
    }

    /** A website that was allowed before is asked for its pictures on opening, and the others wait for an answer. */
    @Test fun allowedWebsitesLoadOnOpening() {
        allowed.allow("account", listOf("a.example"))
        show("a.example", "b.example")
        awaitRequest()
        compose.onNodeWithText(allow).assertDoesNotExist()
        assertEquals(listOf("https://a.example/0"), requested.toList())
    }

    /** Another try for a picture of an allowed website asks nothing about the websites of other pictures. */
    @Test fun retryingAnAllowedWebsiteDoesNotAskAboutOthers() {
        failing = true
        allowed.allow("account", listOf("a.example"))
        show("a.example", "b.example")
        awaitRetry()
        tapPicture()
        compose.onNodeWithText(allow).assertDoesNotExist()
        compose.waitUntil(5_000) { requested.size == 2 }
        assertEquals(List(2) { "https://a.example/0" }, requested.toList())
        awaitRetry()
        tapPicture("w1")
        compose.onNodeWithText("b.example", substring = true).assertExists()
        assertEquals("the other website still needs an answer", 2, requested.size)
    }

    /** An allowed website is not contacted while the app is locked. */
    @Test fun allowedWebsitesStayUntouchedWhileLocked() {
        allowed.allow("account", listOf("a.example"))
        locked = true
        show("a.example")
        assertTrue(requested.isEmpty())
    }

    /** The page as it opened covers the one with pictures only once, also after a look at the source. */
    @Test fun theSourceTabDoesNotCoverThePageAgain() {
        allowed.allow("account", listOf("a.example"))
        answer = testPicture()
        show("a.example", onPageDrawn = { _, _ -> })
        advanceCopyTimeout(3_000)
        compose.mainClock.autoAdvance = true
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            requested.isNotEmpty() && browsers() == 1
        }
        sourceTab = true
        compose.waitUntil(5_000) {
            compose.waitForIdle()
            browsers() == 0
        }
        sourceTab = false
        compose.waitForIdle()
        assertEquals("only the page with its pictures", 1, browsers())
    }

    /** The pictures of an allowed website wait until the page as it opened is copied, or its copy failed. */
    @Test
    @Config(shadows = [DrawnWebView::class])
    fun allowedPicturesWaitForTheCopy() {
        val copied = showWaiting()
        advanceCopyTimeout(1_000)
        assertTrue("nothing is requested before the copy", requested.isEmpty())
        compose.runOnIdle { copied.single()() }
        awaitRequest()
        assertEquals(listOf("https://a.example/0"), requested.toList())
    }

    /** A copy that is skipped at once, as for a file that is no longer current, holds nothing back. */
    @Test
    @Config(shadows = [DrawnWebView::class])
    fun aSkippedCopyHoldsNothingBack() {
        allowed.allow("account", listOf("a.example"))
        show("a.example", onPageDrawn = { _, copied -> copied() })
        assertTrue("the page has not drawn yet", requested.isEmpty())
        val opened = compose.mainClock.currentTime
        drawOpeningPage()
        awaitRequest()
        assertTrue(compose.mainClock.currentTime - opened < 1_000)
    }

    /** A page that never draws or a copy that never ends holds the pictures back for three seconds, on either tab. */
    @Test
    fun aStuckCopyHoldsThePicturesForThreeSecondsAtMost() {
        allowed.allow("account", listOf("a.example"))
        show("a.example", onPageDrawn = { _, _ -> })
        compose.runOnIdle { sourceTab = true }
        awaitBrowserCount(0)
        advanceCopyTimeout(2_999)
        assertTrue(requested.isEmpty())
        advanceCopyTimeout(1)
        awaitRequest()
    }

    /** A file that needs no still asks for its allowed pictures at once. */
    @Test fun withoutACopyNothingWaits() {
        allowed.allow("account", listOf("a.example"))
        val opened = compose.mainClock.currentTime
        show("a.example")
        awaitRequest()
        assertTrue(compose.mainClock.currentTime - opened < 1_000)
    }

    /** Locking the app while the pictures wait for the copy drops them. */
    @Test
    @Config(shadows = [DrawnWebView::class])
    fun lockingDropsWaitingPictures() = assertDroppedBy { locked = true }

    /** The same for a file or account that is no longer the current one. */
    @Test
    @Config(shadows = [DrawnWebView::class])
    fun losingTheFileOrAccountDropsWaitingPictures() = assertDroppedBy { current = false }

    /** The same for a closed reader. */
    @Test
    @Config(shadows = [DrawnWebView::class])
    fun leavingTheReaderDropsWaitingPictures() = assertDroppedBy { shown = false }

    /** The same for an app in the background. */
    @Test
    @Config(shadows = [DrawnWebView::class])
    fun leavingTheAppDropsWaitingPictures() = assertDroppedBy { owner.lifecycle.currentState = Lifecycle.State.CREATED }

    /** Makes the [change] while pictures wait for the copy, which then ends and must not bring them back. */
    private fun assertDroppedBy(change: () -> Unit) {
        val copied = showWaiting()
        compose.runOnIdle(change)
        advanceReader()
        compose.runOnIdle { copied.single()() }
        advanceReader()
        compose.runOnIdle {
            locked = false
            current = true
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
        }
        advanceCopyTimeout(3_000)
        compose.mainClock.advanceTimeBy(5_000)
        compose.waitForIdle()
        assertTrue("nothing may be requested any more", requested.isEmpty())
    }

    /** The interactive page gets the whole swipe and the cover disappears after the last event. */
    @Test
    fun aSwipeThroughTheCoverReachesTheReader() = assertCoverGestureEndsWith(MotionEvent.ACTION_UP)

    /** Cancel also reaches the reader and releases the cover. */
    @Test
    fun cancellingASwipeReleasesTheCover() = assertCoverGestureEndsWith(MotionEvent.ACTION_CANCEL)

    /** The downloaded picture can finish while a finger is down, but the original browser still gets the release. */
    @Test
    fun aDownloadFinishingMidSwipeKeepsTheOriginalBrowser() {
        allowed.allow("account", listOf("a.example"))
        answer = testPicture()
        val state = show("a.example", onPageDrawn = { _, _ -> })
        val (page, cover) = compose.runOnIdle { allBrowsers() }
        val received = mutableListOf<Int>()
        compose.runOnIdle {
            page.setOnTouchListener { _, event ->
                received += event.actionMasked
                true
            }
            sendMotion(MotionEvent.ACTION_DOWN, InputDevice.SOURCE_TOUCHSCREEN, cover::dispatchTouchEvent)
        }
        compose.waitUntil(5_000) {
            advanceReader()
            compose.runOnIdle { state.page?.pictures?.isNotEmpty() == true && !state.downloading }
        }
        compose.runOnIdle {
            assertSame(page, allBrowsers().first())
            sendMotion(MotionEvent.ACTION_MOVE, InputDevice.SOURCE_TOUCHSCREEN, cover::dispatchTouchEvent)
            sendMotion(MotionEvent.ACTION_UP, InputDevice.SOURCE_TOUCHSCREEN, cover::dispatchTouchEvent)
        }
        compose.waitUntil(5_000) {
            advanceReader()
            compose.runOnIdle { allBrowsers().singleOrNull()?.let { it !== page } == true }
        }
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP), received)
    }

    private fun assertCoverGestureEndsWith(last: Int) {
        show("a.example", onPageDrawn = { _, _ -> })
        val (page, cover) = compose.runOnIdle { allBrowsers() }
        val received = mutableListOf<Int>()
        val swipe = listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, last)
        compose.runOnIdle {
            page.setOnTouchListener { _, event ->
                received += event.actionMasked
                true
            }
            sendMotion(MotionEvent.ACTION_DOWN, InputDevice.SOURCE_TOUCHSCREEN, cover::dispatchTouchEvent)
        }
        advanceReader()
        assertSame(cover, compose.runOnIdle { allBrowsers().last() })
        assertEquals(0f, compose.runOnIdle { cover.alpha }, 0f)
        compose.runOnIdle {
            for (action in swipe.drop(1)) {
                sendMotion(action, InputDevice.SOURCE_TOUCHSCREEN, cover::dispatchTouchEvent)
            }
        }
        assertReleasedCover(page)
        assertEquals(swipe, received)
    }

    /** A mouse or trackpad scroll also goes to the reader while the cover is still visible. */
    @Test
    fun aWheelScrollThroughTheCoverReachesTheReader() {
        show("a.example", onPageDrawn = { _, _ -> })
        val (page, cover) = compose.runOnIdle { allBrowsers() }
        val received = mutableListOf<Int>()
        compose.runOnIdle {
            assertTrue("the copy must not take keyboard focus", !cover.isFocusable)
            page.setOnGenericMotionListener { _, event ->
                received += event.actionMasked
                true
            }
            sendMotion(MotionEvent.ACTION_SCROLL, InputDevice.SOURCE_MOUSE, cover::dispatchGenericMotionEvent)
            assertEquals(0f, cover.alpha, 0f)
            assertEquals(listOf(MotionEvent.ACTION_SCROLL), received)
        }
        assertReleasedCover(page)
    }

    private fun assertReleasedCover(page: WebView) {
        val released = compose.mainClock.currentTime
        awaitBrowserCount(1)
        assertTrue("the cover was removed promptly", compose.mainClock.currentTime - released < 500)
        assertSame(page, compose.runOnIdle { allBrowsers() }.single())
        assertTrue(requested.isEmpty())
        compose.onNodeWithText(allow).assertDoesNotExist()
    }

    private fun awaitBrowserCount(expected: Int) =
        compose.waitUntil(5_000) {
            advanceReader()
            compose.runOnIdle { allBrowsers().size == expected }
        }

    private fun sendMotion(
        action: Int,
        source: Int,
        send: (MotionEvent) -> Boolean,
    ) {
        val event = MotionEvent.obtain(0, 0, action, 10f, 10f, 0).apply { this.source = source }
        try {
            assertTrue(send(event))
        } finally {
            event.recycle()
        }
    }

    /** Opens a file with a picture of an allowed website, whose first page is being copied, and gives the copies. */
    private fun showWaiting(): List<() -> Unit> {
        val copied = mutableListOf<() -> Unit>()
        allowed.allow("account", listOf("a.example"))
        show("a.example", onPageDrawn = { _, done -> copied += done })
        drawOpeningPage()
        assertEquals(1, copied.size)
        assertTrue("the copy is in progress", requested.isEmpty())
        return copied
    }

    /** Has the browser on top report that it has drawn its page. */
    private fun drawOpeningPage() {
        compose.runOnIdle {
            val opening = allBrowsers().last()
            shadowOf(opening).webViewClient.onPageFinished(opening, null)
        }
    }

    /** Nothing but the page is on the screen, whatever was left out of it. */
    @Test fun nothingStandsAboveThePage() {
        show("a.example", before = "<link rel=stylesheet href='https://a.example/s'><iframe></iframe><p>x</p>")
        val texts = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)).fetchSemanticsNodes()
        assertTrue(texts.isEmpty())
    }

    /** Upright and lying down, the largest text leaves the whole name and both buttons within reach. */
    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun theLongestWebsiteFitsUpright() = assertLongestWebsiteFits()

    /** See [theLongestWebsiteFitsUpright]. */
    @Test
    @Config(qualifiers = "w640dp-h360dp-land")
    fun theLongestWebsiteFitsLyingDown() = assertLongestWebsiteFits()

    /** Lists a name of the greatest length a website can have, from right to left. */
    private fun assertLongestWebsiteFits() {
        RuntimeEnvironment.setFontScale(2f)
        val website = List(3) { "w".repeat(63) }.joinToString(".") + ".example"
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                WhiteNoiseTheme { HtmlPictureWebsites(listOf(website), {}, {}) }
            }
        }
        for (button in listOf(R.string.cancel, R.string.document_pictures_allow)) {
            val node = compose.onNodeWithText(context.getString(button)).assertIsDisplayed()
            assertEquals(node.getUnclippedBoundsInRoot(), node.getBoundsInRoot())
        }
        val list = compose.onNode(hasScrollAction())
        val range = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        val name = compose.onNodeWithText(website, substring = true, useUnmergedTree = true)
        val visible = list.fetchSemanticsNode().size.height
        assertTrue("room for a line of the name", visible > 40)
        assertTrue(range.maxValue() + visible >= name.fetchSemanticsNode().size.height)
    }

    /** Locking the app ends a running download. */
    @Test fun lockingCancels() = assertCancelledBy { locked = true }

    /** A download ends once its file or account is no longer the current one. */
    @Test fun losingTheFileOrAccountCancels() = assertCancelledBy { current = false }

    /** Closing the reader ends a running download. */
    @Test fun leavingTheReaderCancels() = assertCancelledBy { shown = false }

    /** Going to the background ends a running download. */
    @Test fun leavingTheAppCancels() = assertCancelledBy { owner.lifecycle.currentState = Lifecycle.State.CREATED }

    /** Starts a download, makes the [change] and expects the download to end and stay ended. */
    private fun assertCancelledBy(change: () -> Unit) {
        show("a.example", "a.example")
        startDownload()
        compose.runOnIdle(change)
        compose.waitUntil(5_000) {
            compose.waitForIdle()
            cancelled.isNotEmpty()
        }
        compose.runOnIdle {
            locked = false
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
        }
        compose.waitForIdle()
        assertEquals("the download must not start again by itself", 1, requested.size)
    }

    /** Waits until a download has ended and left a button for another try. */
    private fun awaitRetry() =
        compose.waitUntil(5_000) {
            compose.waitForIdle()
            compose.onAllNodesWithContentDescription(progress).fetchSemanticsNodes().isEmpty() &&
                "Retry" in compose.runOnIdle { shadowOf(browser()).lastLoadDataWithBaseURL.data }
        }

    /** Taps the button of the picture called [name] in the page, as the browser reports it. */
    private fun tapPicture(name: String = "w0") {
        compose.runOnIdle {
            val tap =
                object : WebResourceRequest {
                    override fun getUrl() = Uri.parse(HTML_PICTURES_LINK + name)

                    override fun isForMainFrame() = true

                    override fun isRedirect() = false

                    override fun hasGesture() = true

                    override fun getMethod() = "GET"

                    override fun getRequestHeaders() = emptyMap<String, String>()
                }
            shadowOf(browser()).webViewClient.shouldOverrideUrlLoading(browser(), tap)
        }
        compose.waitForIdle()
    }

    /** Taps the button and confirms the websites. */
    private fun startDownload() {
        val before = requested.size
        tapPicture()
        compose.onNodeWithText(allow).performClick()
        awaitNoDialog()
        compose.waitUntil(5_000) {
            compose.waitForIdle()
            requested.size > before
        }
    }

    /** Waits until the list of websites has closed. */
    private fun awaitNoDialog() =
        compose.waitUntil(5_000) {
            compose.waitForIdle()
            compose.onAllNodesWithText(allow).fetchSemanticsNodes().isEmpty()
        }

    /** The reader's browser. */
    private fun browser() = checkNotNull(root?.let(::browserIn))

    /** How many pages lie on each other in the reader. */
    private fun browsers() = allBrowsers().size

    /** The pages in the reader, with the one on top at the end. */
    private fun allBrowsers(): List<WebView> {
        val views =
            generateSequence(listOfNotNull(root)) { level ->
                level.filterIsInstance<ViewGroup>().flatMap { it.children }.takeIf { it.isNotEmpty() }
            }
        return views.flatten().filterIsInstance<WebView>().toList()
    }

    /** The browser in [view]. */
    private fun browserIn(view: View): WebView? {
        if (view is WebView) return view
        return (view as? ViewGroup)?.children?.firstNotNullOfOrNull(::browserIn)
    }

    /** Waits until the first request was made. */
    private fun awaitRequest() =
        compose.waitUntil(5_000) {
            advanceReader()
            requested.isNotEmpty()
        }

    private fun advanceReader() {
        if (!compose.mainClock.autoAdvance) compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
    }

    /** Advances the timeout independently of the frames needed by the reader and its browsers. */
    private fun advanceCopyTimeout(millis: Long) {
        copyClock.advanceTimeBy(millis)
        copyClock.runCurrent()
        advanceReader()
    }

    /** Shows the reader body with one linked picture from each of [websites] after the HTML in [before]. */
    private fun show(
        vararg websites: String,
        before: String = "",
        onPageDrawn: HtmlPageDrawn? = null,
    ): HtmlDocumentState {
        val actions = TextAttachmentNativeActions(sourceIsCurrent = { current }, shareSource = null, saveSource = null)
        val state =
            HtmlDocumentState(
                account = "account",
                file = "file",
                labels = HtmlPictureLabels("Download", "Retry"),
                isCurrent = actions::isCurrent,
                sourcePicture = { "" },
                allowed = allowed,
                fetch = { request ->
                    requested += request.url
                    if (failing || answer != null) return@HtmlDocumentState answer
                    try {
                        awaitCancellation()
                    } catch (cancellation: CancellationException) {
                        cancelled += request.url
                        throw cancellation
                    }
                },
            )
        val linked = websites.withIndex().joinToString("") { (index, name) -> "<img src='https://$name/$index'>" }
        val html = before + linked
        val session = HtmlReaderSession(state) { millis -> withContext(copyDispatcher + copyClock) { delay(millis) } }
        if (onPageDrawn != null) compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                WhiteNoiseTheme {
                    val view = LocalView.current
                    SideEffect { root = view.rootView }
                    if (shown) {
                        Column {
                            HtmlDocumentReader(
                                session = session,
                                name = "page.html",
                                sourceTab = sourceTab,
                                actions = actions,
                                withHtmlBytes = {
                                    it(HtmlReaderBytes.of(AttachmentPlaintext.Bytes(html.toByteArray())))
                                },
                                retryLoad = { it() },
                                locked = { locked },
                                onOpenExternal = null,
                                onPageDrawn = onPageDrawn,
                            )
                        }
                        HtmlReaderDialogs(session, actions)
                    }
                }
            }
        }
        awaitBrowserCount(if (onPageDrawn == null) 1 else 2)
        return state
    }

    /** A browser that has drawn whatever it was given, in its real size. */
    @Implements(WebView::class)
    internal class DrawnWebView : ShadowWebView() {
        /** Answers at once, as there is nothing to draw. */
        @Implementation
        @Suppress("unused", "ProtectedMemberInFinalClass")
        protected fun postVisualStateCallback(
            requestId: Long,
            callback: WebView.VisualStateCallback,
        ) = callback.onComplete(requestId)

        /** The page is not zoomed. */
        @Implementation
        @Suppress("unused", "ProtectedMemberInFinalClass", "FunctionOnlyReturningConstant")
        protected fun getScale() = 1f
    }
}
