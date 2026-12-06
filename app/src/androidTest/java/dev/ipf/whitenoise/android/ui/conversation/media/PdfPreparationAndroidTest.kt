package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.ConversationAttachmentReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Base64

/** Exercises real PDF bytes through the private-share content provider and production document preparation. */
@RunWith(AndroidJUnit4::class)
@PullRequestDeviceSmoke
class PdfPreparationAndroidTest {
    /** Cleaned and retained originals both remain usable; a small budget also exercises private file staging. */
    @Test
    fun realDocumentsPreservePageRenderingAndOriginalBytesAcrossPreparationPaths() =
        runBlocking {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val context = instrumentation.targetContext
            val state = withContext(Dispatchers.Main.immediate) { preparationState(context) }
            val reader = ConversationAttachmentReader(state, context)
            val shares = PrivateShareFiles(context)
            try {
                for (name in listOf("ghostscript", "form-photo")) {
                    val original =
                        instrumentation.context.assets.open("pdf-preparation/$name.pdf.b64").use {
                            Base64.getMimeDecoder().decode(it.readBytes())
                        }
                    val (uri, source) = shares.newFile()
                    try {
                        source.writeBytes(original)
                        shares.finish(uri, "$name.pdf", "application/pdf", original.size.toLong())
                        verifyPreparation(reader, uri, source, original)
                    } finally {
                        check(shares.delete(uri))
                    }
                }
            } finally {
                state.mutationsScope.cancel()
            }
        }

    /** Tests both choices independently, through memory and actual staged-file reads. */
    private suspend fun verifyPreparation(
        reader: ConversationAttachmentReader,
        uri: Uri,
        source: File,
        original: ByteArray,
    ) {
        val draft = checkNotNull(reader.readDocumentDraft(uri)).copy(nativeDraftAttachmentId = "fixture-draft")
        assertArrayEquals(original, draft.plaintextBytes)
        val drafts = mapOf(uri to draft)
        val keptDraft = checkNotNull(removePreparedDocumentMetadata(drafts, setOf(uri)).ready[uri])
        assertArrayEquals(original, keptDraft.plaintextBytes)
        val preparedDraft = checkNotNull(removePreparedDocumentMetadata(drafts).ready[uri])
        assertEquals(original.size.toLong(), preparedDraft.nativeDraftBody?.byteCount)
        verifyCleaned(source, original, preparedDraft.plaintextBytes)
        assertArrayEquals(original, draft.plaintextBytes)
        for (fileBacked in listOf(false, true)) {
            for (keep in listOf(false, true)) {
                val outcome =
                    reader.readPickedDocuments(
                        listOf(uri),
                        bytesBudget = if (fileBacked) 1L else original.size.toLong(),
                        allowFileBacked = fileBacked,
                        keepPdfMetadata = if (keep) setOf(uri) else emptySet(),
                    )
                val attachment = outcome.attachments.single()
                val staged = attachment.sourceFile
                try {
                    assertTrue(outcome.failures.isEmpty())
                    assertEquals(fileBacked, staged != null)
                    assertEquals("application/pdf", attachment.mediaType)
                    val bytes = staged?.file?.readBytes() ?: attachment.plaintextBytes
                    if (keep) {
                        assertArrayEquals(original, bytes)
                    } else {
                        verifyCleaned(source, original, bytes)
                    }
                    assertArrayEquals(original, source.readBytes())
                } finally {
                    staged?.close()
                }
                if (staged != null) assertFalse(staged.file.exists())
            }
        }
    }

    /** Compares actual Android page rendering, not just parser structure or a synthetic success flag. */
    private fun verifyCleaned(
        source: File,
        original: ByteArray,
        cleaned: ByteArray,
    ) {
        val originalText = String(original, Charsets.ISO_8859_1)
        val cleanedText = String(cleaned, Charsets.ISO_8859_1)
        assertTrue(originalText.contains("WNPrivateTitle"))
        assertFalse("fixture metadata remained", cleanedText.contains("WNPrivate"))
        assertEquals(original.size, cleaned.size)
        val copy = File.createTempFile("prepared-pdf", ".pdf", source.parentFile)
        try {
            copy.writeBytes(cleaned)
            PdfRenderer(ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)).use { before ->
                PdfRenderer(ParcelFileDescriptor.open(copy, ParcelFileDescriptor.MODE_READ_ONLY)).use { after ->
                    assertTrue(before.pageCount > 0)
                    assertEquals(before.pageCount, after.pageCount)
                    repeat(before.pageCount) { index -> comparePage(before, after, index) }
                }
            }
        } finally {
            check(copy.delete())
        }
    }

    /** Each original page has visible content and must render identically after preparation. */
    private fun comparePage(
        before: PdfRenderer,
        after: PdfRenderer,
        index: Int,
    ) {
        before.openPage(index).use { source ->
            after.openPage(index).use { cleaned ->
                assertEquals(source.width, cleaned.width)
                assertEquals(source.height, cleaned.height)
                val original = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
                val result = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
                try {
                    original.eraseColor(Color.WHITE)
                    result.eraseColor(Color.WHITE)
                    source.render(original, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    cleaned.render(result, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    val pixels = IntArray(original.width * original.height)
                    original.getPixels(pixels, 0, original.width, 0, 0, original.width, original.height)
                    assertTrue("fixture page must have visible content", pixels.any { it != Color.WHITE })
                    assertTrue("page $index changed after metadata removal", original.sameAs(result))
                } finally {
                    original.recycle()
                    result.recycle()
                }
            }
        }
    }

    /** Isolated state; preparing a local document must not start an account or network runtime. */
    private fun preparationState(context: Context): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(EmptyPreparationDrafts),
            accountIdHexResolver = { null },
            accounts = emptyList(),
            activeAccountRef = "",
            preferences = context.getSharedPreferences("fixture-pdf-preparation", Context.MODE_PRIVATE),
            marmotRuntimeFactory = { error("PDF preparation must not open a native runtime") },
        )
}

private object EmptyPreparationDrafts : DraftPersistence {
    /** No persisted drafts are needed to qualify the prepared-draft copy. */
    override fun read(): Map<String, String> = emptyMap()

    /** This test never writes a native draft. */
    override fun write(
        key: String,
        value: String?,
    ) = Unit
}
