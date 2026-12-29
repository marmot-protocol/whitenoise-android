package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.webkit.WebView
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.view.children
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AttachmentDeclaredMatchFfi
import dev.ipf.marmotkit.AttachmentOpenClassFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.state.verifiedTestText
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException

/** Opens HTML in the production reader with the verdict MarmotKit gives a received `.html` file. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class ReceivedHtmlReaderTest {
    @get:Rule val compose = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val verdict = verifiedTestText("page.html").copy(openClass = AttachmentOpenClassFfi.RUNS_CODE)

    /** The Source tab shows the original only once the bytes were read, whatever the WebView does here. */
    @Test
    fun receivedHtmlOpensInTheReader() {
        show { it(readForHtmlReader(AttachmentPlaintext.Bytes(PAGE.toByteArray(), verdict))) }

        compose.onNodeWithText(context.getString(R.string.document_source)).performClick()
        awaitText(PAGE)
        compose.onNodeWithText(context.getString(R.string.document_html_unavailable)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.media_couldnt_load)).assertDoesNotExist()
    }

    /** A dropped transfer says so, and its Retry loads the page once the download starts again. */
    @Test
    fun failedDownloadIsNamedAndRetries() {
        var loads = 0
        var reload: (() -> Unit)? = null
        show(retryLoad = { reload = it }) {
            loads++
            if (loads == 1) throw IOException("relay unavailable")
            it(readForHtmlReader(AttachmentPlaintext.Bytes(PAGE.toByteArray(), verdict)))
        }

        awaitText(context.getString(R.string.media_couldnt_load))
        compose.onNodeWithText(context.getString(R.string.document_html_unavailable)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.retry)).performClick()
        compose.waitForIdle()
        assertEquals("the page is read again only after the download restarts", 1, loads)
        compose.runOnIdle { checkNotNull(reload)() }
        assertTrue("the page must reach the Rendered tab", "Day overview" in renderedPage())
        assertEquals(2, loads)
        compose.onNodeWithText(context.getString(R.string.media_couldnt_load)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.document_source)).performClick()
        awaitText(PAGE)
    }

    /** Content that contradicts its declared type stays closed, without a Retry that could never succeed. */
    @Test
    fun mismatchedHtmlIsRefusedWithoutRetry() {
        val mismatch = verdict.copy(declaredMatch = AttachmentDeclaredMatchFfi.DIFFERS)
        show { it(readForHtmlReader(AttachmentPlaintext.Bytes(PAGE.toByteArray(), mismatch))) }

        awaitText(context.getString(R.string.document_html_unavailable))
        compose.onNodeWithText(context.getString(R.string.retry)).assertDoesNotExist()
    }

    /** Waits for [text], because the file is read and decoded off the main thread, which Compose idleness ignores. */
    private fun awaitText(text: String) =
        compose.waitUntil(5_000) {
            compose.waitForIdle()
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }

    /** The markup the Rendered tab handed to its WebView, which appears once the page is sanitized off main. */
    private fun renderedPage(): String {
        var browser: WebView? = null
        compose.waitUntil(5_000) {
            compose.waitForIdle()
            browser = WindowInspector.getGlobalWindowViews().firstNotNullOfOrNull(::findBrowser)
            browser != null
        }
        return compose.runOnIdle { shadowOf(browser).lastLoadDataWithBaseURL.data }
    }

    /** The WebView under [view], if any. */
    private fun findBrowser(view: View): WebView? {
        if (view is WebView) return view
        return (view as? ViewGroup)?.children?.firstNotNullOfOrNull(::findBrowser)
    }

    /** Shows the production viewer over [withHtmlBytes]. */
    private fun show(
        retryLoad: ReaderLoadRetry = { reload -> reload() },
        withHtmlBytes: HtmlReaderSource,
    ) {
        val actions = TextAttachmentNativeActions(sourceIsCurrent = { true }, shareSource = null, saveSource = null)
        compose.setContent {
            WhiteNoiseTheme {
                DocumentAttachmentViewer(
                    kind = DocumentAttachmentKind.Html,
                    name = "page.html",
                    account = "account",
                    source = "source",
                    actions = actions,
                    withHtmlBytes = withHtmlBytes,
                    retryLoad = retryLoad,
                    withPdfFile = {},
                    locked = { false },
                    onOpenExternal = null,
                    onDismiss = {},
                )
            }
        }
        compose.waitForIdle()
    }

    private companion object {
        const val PAGE = "<h1>Day overview</h1>"
    }
}
