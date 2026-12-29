package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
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

    /** A short website name leaves room for the button beside it. */
    @Test fun theButtonSharesTheRowWithAWebsiteThatFits() {
        show("a.example")
        val words = boundsOf("a.example")
        val button = boundsOf(download)
        assertTrue(button.left > words.right && button.center.y in words.top..words.bottom)
    }

    /** A long website name keeps the whole width, so it is never cut off. */
    @Test fun theButtonGoesBelowAWebsiteThatWouldNotFit() {
        val website = "averylongwebsitenamewithoutabreak.example"
        show(website)
        assertTrue(boundsOf(download).top >= boundsOf(website).bottom)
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

    /** Shows the reader body with one linked picture from each of [websites]. */
    private fun show(vararg websites: String) {
        val actions = TextAttachmentNativeActions(sourceIsCurrent = { current }, shareSource = null, saveSource = null)
        val state =
            HtmlDocumentState(
                account = "account",
                file = "file",
                labels = HtmlPictureLabels("Not included", "Not downloaded"),
                isCurrent = actions::isCurrent,
                sourcePicture = { "" },
                fetch = { url, _, _ ->
                    requested += url
                    try {
                        awaitCancellation()
                    } catch (cancellation: CancellationException) {
                        cancelled += url
                        throw cancellation
                    }
                },
            )
        val html = websites.withIndex().joinToString("") { (index, name) -> "<img src='https://$name/$index'>" }
        val session = HtmlReaderSession(state)
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                WhiteNoiseTheme {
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
