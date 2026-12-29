package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AttachmentDeclaredMatchFfi
import dev.ipf.marmotkit.AttachmentOpenClassFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.state.verifiedTestText
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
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
        show { readForTextReader(AttachmentPlaintext.Bytes(PAGE.toByteArray(), verdict)) }

        compose.onNodeWithText(context.getString(R.string.document_html_unavailable)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.media_couldnt_load)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.document_source)).performClick()
        compose.onNodeWithText(PAGE).assertExists()
    }

    /** A dropped transfer says so and its Retry loads the page. */
    @Test
    fun failedDownloadIsNamedAndRetries() {
        var loads = 0
        show {
            loads++
            if (loads == 1) throw IOException("relay unavailable")
            PAGE.toByteArray()
        }

        compose.onNodeWithText(context.getString(R.string.document_html_unavailable)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.media_couldnt_load)).assertExists()
        compose.onNodeWithText(context.getString(R.string.retry)).performClick()
        compose.waitForIdle()
        assertEquals(2, loads)
        compose.onNodeWithText(context.getString(R.string.media_couldnt_load)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.document_source)).performClick()
        compose.onNodeWithText(PAGE).assertExists()
    }

    /** Content that contradicts its declared type stays closed, without a Retry that could never succeed. */
    @Test
    fun mismatchedHtmlIsRefusedWithoutRetry() {
        val mismatch = verdict.copy(declaredMatch = AttachmentDeclaredMatchFfi.DIFFERS)
        show { readForTextReader(AttachmentPlaintext.Bytes(PAGE.toByteArray(), mismatch)) }

        compose.onNodeWithText(context.getString(R.string.document_html_unavailable)).assertExists()
        compose.onNodeWithText(context.getString(R.string.retry)).assertDoesNotExist()
    }

    /** Shows the production viewer over [loadBytes] and waits for its first result. */
    private fun show(loadBytes: suspend () -> ByteArray) {
        val actions = TextAttachmentNativeActions(sourceIsCurrent = { true }, shareSource = null, saveSource = null)
        compose.setContent {
            WhiteNoiseTheme {
                DocumentAttachmentViewer(
                    kind = DocumentAttachmentKind.Html,
                    name = "page.html",
                    account = "account",
                    source = "source",
                    actions = actions,
                    loadBytes = loadBytes,
                    withPdfFile = {},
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
