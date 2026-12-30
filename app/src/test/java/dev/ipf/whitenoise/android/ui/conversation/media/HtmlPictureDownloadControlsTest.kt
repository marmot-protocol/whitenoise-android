package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.graphics.Color
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Collections

/** The real reader body: a request is made only after the user's tap and ends with whatever made it acceptable. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HtmlPictureDownloadControlsTest {
    @get:Rule val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val requested = Collections.synchronizedList(mutableListOf<String>())
    private val cancelled = Collections.synchronizedList(mutableListOf<String>())
    private var current by mutableStateOf(true)
    private var locked by mutableStateOf(false)
    private var shown by mutableStateOf(true)
    private var failing = false
    private val owner =
        object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
        }
    private val download = context.getString(R.string.document_pictures_download)
    private val confirmTitle = context.getString(R.string.document_pictures_sites_title)

    /** The bar names a single website and requests nothing until the tap. */
    @Test fun oneWebsiteIsNamedAndDownloadsOnTap() {
        show("a.example", "a.example")
        compose.onNodeWithText("a.example", substring = true).assertExists()
        assertTrue(requested.isEmpty())
        compose.onNodeWithText(download).assertIsEnabled().performClick()
        awaitRequest()
        compose.onNodeWithText(context.getString(R.string.document_pictures_downloading)).assertIsNotEnabled()
        assertEquals(listOf("https://a.example/0"), requested.toList())
    }

    /** Several websites are all listed, and only the confirmation starts a request. */
    @Test fun severalWebsitesAreListedAndConfirmedFirst() {
        show("a.example", "b.example", "c.example")
        compose.onNodeWithText("a.example", substring = true).assertDoesNotExist()
        compose.onNodeWithText(download).performClick()
        compose.waitForIdle()
        for (website in listOf("a.example", "b.example", "c.example")) {
            compose.onNodeWithText(website, substring = true).assertExists()
        }
        compose.onNodeWithText(context.getString(R.string.cancel)).performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText(confirmTitle).fetchSemanticsNodes().isEmpty() }
        assertTrue("reading the list is not consent", requested.isEmpty())
        compose.onNodeWithText(download).performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText(download).onLast().performClick()
        awaitRequest()
    }

    /** A name too long for the bar is listed in full first, as several websites are. */
    @Test fun aVeryLongWebsiteIsListedAndConfirmedFirst() {
        val website = "a".repeat(60) + "." + "b".repeat(60) + ".example"
        show(website)
        compose.onNodeWithText(website, substring = true).assertDoesNotExist()
        compose.onNodeWithText(download).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(website, substring = true).assertExists()
        assertTrue(requested.isEmpty())
        compose.onAllNodesWithText(download).onLast().performClick()
        awaitRequest()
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
        for (button in listOf(R.string.cancel, R.string.document_pictures_download)) {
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

    /** The viewer is black in every theme, so the button is too, whether idle, pressed or busy. */
    @Test fun theButtonIsBlackInTheLightTheme() = assertBlackButton(dark = false)

    /** The dark theme's tonal colours stay out as well. */
    @Test fun theButtonIsBlackInTheDarkTheme() = assertBlackButton(dark = true)

    /** Looks at the button's fill between its outline and its text in each of its states. */
    private fun assertBlackButton(dark: Boolean) {
        show("a.example", dark = dark)
        assertBlackFill("idle", download)
        compose.onNodeWithText(download).performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(500)
        assertBlackFill("pressed", download)
        compose.onNodeWithText(download).performTouchInput { up() }
        awaitRequest()
        assertBlackFill("busy", context.getString(R.string.document_pictures_downloading))
    }

    /** Every pixel of the button [words] in the space before its content is black, right behind a lighter outline. */
    private fun assertBlackFill(
        state: String,
        words: String,
    ) {
        val image = compose.onNodeWithText(words).captureToImage().asAndroidBitmap()
        val middle = image.height / 2
        assertNotEquals("$state outline", Color.BLACK, image.getPixel(0, middle))
        for (x in 3 until 12) assertEquals("$state at $x", Color.BLACK, image.getPixel(x, middle))
    }

    /** A short website name leaves room for the button beside it. */
    @Test fun theButtonSharesTheRowWithAWebsiteThatFits() {
        show("a.example")
        val words = boundsOf("a.example")
        val button = boundsOf(download)
        assertTrue(button.left > words.right && button.center.y in words.top..words.bottom)
    }

    /** A long website name keeps the whole width, so it is never cut off. */
    @Test fun theButtonGoesBelowAWebsiteThatWouldNotFit() = assertButtonBelow("averylongwebsitenamewithnobreak.example")

    /** The dots of a name do not count as places to break it. */
    @Test fun theButtonGoesBelowAWebsiteOfShortWords() = assertButtonBelow("pictures.garden.club.example")

    /** Expects the button below the bar's words, which show [website] on one line. */
    private fun assertButtonBelow(website: String) {
        show(website)
        assertTrue(boundsOf(download).top >= boundsOf(website).bottom)
        val layouts = mutableListOf<TextLayoutResult>()
        compose
            .onNodeWithText(website, substring = true, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val words = layouts.single()
        val start = words.layoutInput.text.indexOf(website)
        assertEquals(words.getLineForOffset(start), words.getLineForOffset(start + website.length - 1))
    }

    /** Lying down at the largest text, the words give way to the button and scroll instead. */
    @Test
    @Config(qualifiers = "w400dp-h160dp-land")
    fun theButtonStaysInViewInALowWindow() {
        RuntimeEnvironment.setFontScale(2f)
        show("pictures-from-the-garden-club.example")
        val button = compose.onNodeWithText(download).assertIsDisplayed()
        assertEquals("nothing is cut off", button.getUnclippedBoundsInRoot(), button.getBoundsInRoot())
        assertTrue(boundsOf(download).top >= boundsOf("pictures-from").bottom)
        val range =
            compose
                .onNode(hasScrollAction() and hasText("pictures-from", substring = true))
                .fetchSemanticsNode()
                .config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue("the rest of the words can be scrolled to", range.maxValue() > 0f)
        button.performTouchInput { click(center) }
        awaitRequest()
    }

    /** The notice above the bar and the line about a failed download do not push the button out either. */
    @Test
    @Config(qualifiers = "w400dp-h240dp-land")
    fun theButtonStaysInViewBelowEveryNotice() {
        RuntimeEnvironment.setFontScale(2f)
        failing = true
        show(
            "pictures-from-the-garden-club.example",
            before =
                "<link rel=stylesheet href='https://a.example/s'>" +
                    "<p style='background:url(data:image/png;base64,AAAA)'>x</p>",
        )
        val notice =
            listOf(R.string.document_html_omitted_pictures, R.string.document_html_omitted_styles)
                .joinToString(" ", transform = context::getString)
        compose.onNodeWithText(notice).assertIsDisplayed()
        compose.onNodeWithText(download).performTouchInput { click(center) }
        val failure = context.getString(R.string.document_pictures_failed)
        compose.waitUntil(5_000) {
            compose.waitForIdle()
            compose.onAllNodesWithText(failure, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        val button = compose.onNodeWithText(download).assertIsDisplayed().assertIsEnabled()
        assertEquals("nothing is cut off", button.getUnclippedBoundsInRoot(), button.getBoundsInRoot())
    }

    /** Where the text [words] sits on the screen. */
    private fun boundsOf(words: String) =
        compose
            .onNodeWithText(words, substring = true, useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot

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
        compose.onNodeWithText(download).performClick()
        awaitRequest()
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

    /** Waits until the first request was made. */
    private fun awaitRequest() =
        compose.waitUntil(5_000) {
            compose.waitForIdle()
            requested.isNotEmpty()
        }

    /** Shows the reader body with one linked picture from each of [websites] after the HTML in [before]. */
    private fun show(
        vararg websites: String,
        dark: Boolean = true,
        before: String = "",
    ) {
        val actions = TextAttachmentNativeActions(sourceIsCurrent = { current }, shareSource = null, saveSource = null)
        val state =
            HtmlDocumentState(
                account = "account",
                file = "file",
                labels = HtmlPictureLabels("Not included", "Not downloaded"),
                isCurrent = actions::isCurrent,
                sourcePicture = { "" },
                fetch = { request ->
                    requested += request.url
                    if (failing) return@HtmlDocumentState null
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
        val session = HtmlReaderSession(state)
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                WhiteNoiseTheme(darkTheme = dark) {
                    if (shown) {
                        Column {
                            HtmlDocumentReader(
                                session = session,
                                name = "page.html",
                                sourceTab = false,
                                actions = actions,
                                withHtmlBytes = {
                                    it(HtmlReaderBytes.of(AttachmentPlaintext.Bytes(html.toByteArray())))
                                },
                                retryLoad = { it() },
                                locked = { locked },
                                onOpenExternal = null,
                            )
                        }
                        HtmlReaderDialogs(session, actions)
                    }
                }
            }
        }
        compose.waitUntil(5_000) {
            compose.waitForIdle()
            compose.onAllNodesWithText(download).fetchSemanticsNodes().isNotEmpty()
        }
    }
}
