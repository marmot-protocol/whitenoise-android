package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AttachmentTransferState
import dev.ipf.whitenoise.android.state.FileUploadPhase
import dev.ipf.whitenoise.android.state.FileUploadProgress
import dev.ipf.whitenoise.android.state.NativeAttachmentProgress
import dev.ipf.whitenoise.android.ui.conversation.nostr.asByteCountLabel
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Every chat surface that shows a file size, spoken or drawn, reads it in the UI locale's own digits and units. */
@RunWith(AndroidJUnit4::class)
class AttachmentSizeLocalizationTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    /** TalkBack hears an upload's and a download's bytes in French units, not the English MB. */
    @Test
    @Config(qualifiers = "fr")
    fun spokenProgressUsesTheLocalesUnits() {
        val upload = FileUploadProgress(FileUploadPhase.UPLOADING, 4_000_000L, 8_000_000L, 0.5f)
        val download =
            NativeAttachmentProgress(AttachmentTransferStateFfi.DOWNLOADING, 1uL, 4_000_000uL, 8_000_000uL, null, null)
        var spokenUpload: String? = null
        var spokenDownload: String? = null
        composeRule.setContent {
            spokenUpload = uploadProgressDescription(upload)
            spokenDownload = nativeProgressDescription(download, AttachmentTransferState.Downloading)
        }
        composeRule.waitForIdle()

        val half = isolated("4,0 Mo")
        val whole = isolated("8,0 Mo")
        assertEquals(context.getString(R.string.media_upload_body_known, half, whole), spokenUpload)
        assertEquals(context.getString(R.string.media_download_body_known, half, whole), spokenDownload)
    }

    /** A pending file's size line uses German digits and decimal steps, and an unknown size stays blank. */
    @Test
    @Config(qualifiers = "de")
    fun pendingFileSizeUsesTheLocaleAndKeepsUnknownSizesBlank() {
        composeRule.setContent {
            WhiteNoiseTheme {
                Column {
                    PendingFilePill("report.pdf", "application/pdf", 1_500_000L, false, "Wird gesendet")
                    PendingFilePill("unknown.bin", "application/octet-stream", -1L, false, "Wird gesendet")
                }
            }
        }

        composeRule.onNodeWithText(isolated("1,5 MB")).assertExists()
        // An unknown size must not wrap to the top of the unsigned range.
        composeRule.onAllNodesWithText("PB", substring = true).assertCountEquals(0)
    }

    /** A shared file event's size tag reads in the locale's units, and values outside the accepted range show none. */
    @Test
    @Config(qualifiers = "de")
    fun nostrFileSizeIsLocalizedWithinItsInputBounds() {
        assertEquals(isolated("2,0 kB"), "2048".asByteCountLabel())
        // German keeps GB on the number with a no-break space, as Android's own size formatter does.
        assertEquals(isolated("17,2\u00A0GB"), "17179869184".asByteCountLabel())
        assertNull("17179869185".asByteCountLabel())
        assertNull("-1".asByteCountLabel())
    }

    /** [text] isolated as the shared formatter returns it, so it keeps its order inside right-to-left text. */
    private fun isolated(text: String): String = "⁨$text⁩"
}
