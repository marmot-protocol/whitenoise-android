package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

/** What Retry does in the production PDF reader, depending on whether the file itself arrived. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class PdfReaderRetryTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val temporary = TemporaryFolder()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private var opens = 0
    private var restarts = 0

    /** MarmotKit can refuse to download a file this device already holds, so a failed render never asks it to. */
    @Test
    fun failedRenderReopensTheFileWithoutRestartingItsDownload() {
        // The isolated renderer refuses an empty file.
        val unreadable = temporary.newFile("notes.pdf")
        showAndRetry { use -> use(unreadable) }

        awaitOpens(2)
        assertEquals(0, restarts)
    }

    /** A PDF on this device whose private copy failed, as on a full disk, is copied again without a download. */
    @Test
    fun failedCopyReopensTheFileWithoutRestartingItsDownload() {
        val full = temporary.newFile("full-disk")
        val freed = temporary.newFolder("freed")
        // The isolated renderer refuses an empty file before it starts, so the second attempt also ends in the error.
        val unreadable = temporary.newFile("notes.pdf")
        var copies = 0
        showAndRetry { use ->
            val cacheDir = if (opens == 1) full else freed
            withPrivatePdfFile(cacheDir, { AttachmentPlaintext.Bytes(byteArrayOf(1)) }) {
                copies++
                use(unreadable)
            }
        }

        awaitOpens(2)
        assertEquals("the second copy must succeed", 1, copies)
        assertEquals(0, restarts)
    }

    /** A file that never arrived is read again only once its download is accepted, which this one never is. */
    @Test
    fun failedDownloadIsRestartedBeforeTheFileIsReopened() {
        showAndRetry { throw IOException("relay unavailable") }

        compose.waitForIdle()
        assertEquals(1, restarts)
        assertEquals(1, opens)
    }

    /** Opens a PDF through [withFile], waits for its error and taps Retry. Restarts are counted and never accepted. */
    private fun showAndRetry(withFile: suspend (suspend (File) -> Unit) -> Unit) {
        compose.setContent {
            WhiteNoiseTheme {
                DocumentAttachmentViewer(
                    kind = DocumentAttachmentKind.Pdf,
                    name = "notes.pdf",
                    account = "account",
                    source = "source",
                    actions = ACTIONS,
                    withHtmlBytes = { error("a PDF is read from its file") },
                    retryLoad = { restarts++ },
                    withPdfFile = {
                        opens++
                        withFile(it)
                    },
                    locked = { false },
                    onOpenExternal = null,
                    onDismiss = {},
                )
            }
        }
        awaitOpens(1)
        compose.onNodeWithText(context.getString(R.string.retry)).performClick()
    }

    /** Waits until the file was opened [count] times and the reader shows its error again. */
    private fun awaitOpens(count: Int) =
        compose.waitUntil(5_000) {
            compose.waitForIdle()
            val errors = compose.onAllNodesWithText(context.getString(R.string.document_pdf_unavailable))
            opens == count && errors.fetchSemanticsNodes().isNotEmpty()
        }

    private companion object {
        val ACTIONS = TextAttachmentNativeActions(sourceIsCurrent = { true }, shareSource = null, saveSource = null)
    }
}
