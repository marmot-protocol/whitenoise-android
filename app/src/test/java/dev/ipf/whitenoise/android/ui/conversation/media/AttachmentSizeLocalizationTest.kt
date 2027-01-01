package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AttachmentTransferState
import dev.ipf.whitenoise.android.state.FileUploadPhase
import dev.ipf.whitenoise.android.state.FileUploadProgress
import dev.ipf.whitenoise.android.state.NativeAttachmentProgress
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import dev.ipf.whitenoise.android.ui.conversation.nostr.asByteCount
import dev.ipf.whitenoise.android.ui.settings.storageBytes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.Locale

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
        val upload = FileUploadProgress(FileUploadPhase.UPLOADING, 4_000_000L, 8_000_000L, 1u)
        val download =
            NativeAttachmentProgress(AttachmentTransferStateFfi.DOWNLOADING, 1uL, 4_000_000uL, 8_000_000uL, null, null)
        var spokenMirror: String? = null
        var spokenUpload: String? = null
        var spokenDownload: String? = null
        composeRule.setContent {
            spokenUpload = uploadProgressDescription(upload)
            spokenMirror = uploadProgressDescription(upload.copy(phase = FileUploadPhase.MIRRORING))
            spokenDownload = nativeProgressDescription(download, AttachmentTransferState.Downloading)
        }
        composeRule.waitForIdle()
        val half = isolated("4,0\u202FMo")
        val whole = isolated("8,0\u202FMo")
        assertEquals(context.getString(R.string.media_upload_mirroring_body, half, whole), spokenMirror)
        assertEquals(context.getString(R.string.media_upload_body_known, half, whole), spokenUpload)
        assertEquals(context.getString(R.string.media_download_body_known, half, whole), spokenDownload)
    }

    @Test
    @Config(qualifiers = "de")
    fun pendingFileSizeUsesTheLocaleAndKeepsUnknownSizesBlank() {
        composeRule.setThemed {
            Column {
                PendingFilePill("report.pdf", "application/pdf", 1_500_000L, false, "Wird gesendet")
                Box(Modifier.testTag(UNKNOWN_CARD)) {
                    PendingFilePill("unknown.bin", "application/octet-stream", -1L, false, "Wird gesendet")
                }
            }
        }
        composeRule.onNodeWithText(isolated("1,5 MB")).assertExists()
        // Every size label carries a digit, so the unknown card's text holds none: not "0 B", not a wrapped range.
        val unknownCardText =
            composeRule
                .onAllNodes(hasAnyAncestor(hasTestTag(UNKNOWN_CARD)) and hasText("", substring = true))
                .fetchSemanticsNodes()
                .flatMap { node -> node.config[SemanticsProperties.Text].map { it.text } }
        assertTrue("Expected the unknown card's name", "unknown.bin" in unknownCardText)
        assertEquals(emptyList<String>(), unknownCardText.filter { text -> text.any(Char::isDigit) })
    }

    /** A file reads the same size on its chat card as in Manage storage, also where Android steps up above 900. */
    @Test
    fun staticSizesMatchManageStorage() {
        val sizes = listOf(900L, 901L, 48_213L, 900_000L, 901_000L, 950_000L, 1_500_000L)
        val storage = mutableMapOf<Long, String>()
        composeRule.setThemed {
            Column {
                sizes.forEach { bytes ->
                    storage[bytes] = storageBytes(bytes)
                    PendingFilePill("file-$bytes.bin", "application/octet-stream", bytes, false, "Sending")
                }
            }
        }
        composeRule.waitForIdle()
        sizes.forEach { bytes ->
            val stored = storage.getValue(bytes)
            composeRule.onNodeWithText(stored).assertExists()
        }
        // Android shows 950,000 bytes as a fraction of a megabyte, not as 950 kilobytes.
        assertEquals(isolated("0.95 MB"), storage.getValue(950_000L).replace('\u00A0', ' '))
    }

    /** A file event's size tag is kept as a byte count only within the accepted range, for the card to write. */
    @Test
    fun nostrFileSizeTagKeepsItsInputBounds() {
        assertEquals(2_048L, "2048".asByteCount())
        assertEquals(17_179_869_184L, "17179869184".asByteCount())
        assertNull("17179869185".asByteCount())
        assertNull("-1".asByteCount())
    }

    private fun isolated(text: String): String = "\u2068$text\u2069"

    /** Byte counters step by 1,000 into Android's unit abbreviations, never rounding up into the next value or unit. */
    @Test
    fun readableUnitsCoverSmallFilesAndLargeTransfers() {
        mapOf(
            0uL to "0 bytes",
            999uL to "999 bytes",
            1_000uL to "1.0 kB",
            1_599uL to "1.5 kB",
            999_999uL to "999.9 kB",
            1_000_000uL to "1.0 MB",
            1_048_576uL to "1.0 MB",
            1_000_000_000uL to "1.0 GB",
            1_000_000_000_000uL to "1.0 TB",
        ).forEach { (bytes, expected) ->
            assertEquals("$bytes bytes", isolated(expected), formatAttachmentProgressSize(bytes, Locale.US))
        }
    }

    /** The decimal separator and unit follow the UI locale rather than forcing English punctuation. */
    @Test
    fun unitsKeepLocalizedNumbers() {
        assertEquals(isolated("1,5 MB"), formatAttachmentProgressSize(1_572_864uL, Locale.GERMANY))
        assertEquals(isolated("1,5\u202FMo"), formatAttachmentProgressSize(1_572_864uL, Locale.FRANCE))
    }

    /** Native unsigned sizes above Long.MAX_VALUE remain positive and do not overflow. */
    @Test
    fun fullUnsignedByteRangeIsRepresentable() {
        assertEquals(isolated("18,446.7 PB"), formatAttachmentProgressSize(ULong.MAX_VALUE, Locale.US))
    }

    private companion object {
        const val UNKNOWN_CARD = "unknown-size-card"
    }
}
