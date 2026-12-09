package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.MarmotMessageDraftGateway
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataResult
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.LoopbackNostrRelay
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.requireCreatedGroupId
import dev.ipf.whitenoise.android.ui.conversation.ContextDraftPresentation
import dev.ipf.whitenoise.android.ui.conversation.ConversationAttachmentReader
import dev.ipf.whitenoise.android.ui.conversation.DraftAttachmentTarget
import dev.ipf.whitenoise.android.ui.conversation.DraftRestoreAttempt
import dev.ipf.whitenoise.android.ui.conversation.stageGenericAttachment
import dev.ipf.whitenoise.android.ui.conversation.stagedDocumentAttachmentId
import dev.ipf.whitenoise.android.ui.conversation.withStoredComposerPdf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.util.Base64

private data class PdfFixture(
    val uri: Uri,
    val source: File,
    val original: ByteArray,
)

/** Exercises real PDF bytes through the private-share content provider and production document preparation. */
@RunWith(AndroidJUnit4::class)
@PullRequestDeviceSmoke
class PdfPreparationAndroidTest {
    /** A file-backed PDF with metadata survives a reopened native draft after its source has been deleted. */
    @Test
    fun fileBackedPdfRestoresFromNativeStorageWithoutItsSource() =
        runBlocking {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val context = instrumentation.targetContext
            MarmotAndroid.initialize(context)
            val root = Files.createTempDirectory(context.cacheDir.toPath(), "pdf-draft-").toFile()
            val shares = PrivateShareFiles(context)
            val fixture = stageFixture(shares, instrumentation.context.assets, "incremental")
            try {
                LoopbackNostrRelay().use { relay ->
                    withTimeout(25_000) {
                        val target =
                            withPdfDraftNative(root, relay.url) { native ->
                                stageNativePdfDraft(context, native, relay.url, fixture)
                            }
                        assertTrue(shares.delete(fixture.uri))
                        withPdfDraftNative(root, relay.url) { native ->
                            verifyRestoredPdfDraft(context, native, target, fixture.original)
                        }
                    }
                }
            } finally {
                shares.delete(fixture.uri)
                root.deleteRecursively()
            }
        }

    /** Stages the existing fixture through the Files preparation and native draft write used by the composer. */
    private suspend fun stageNativePdfDraft(
        context: Context,
        native: Marmot,
        relay: String,
        fixture: PdfFixture,
    ): DraftAttachmentTarget {
        val account = native.createIdentity(listOf(relay), listOf(relay)).label
        val group = native.createGroup(account, "PDF draft fixture", emptyList(), null).requireCreatedGroupId()
        val id = stagedDocumentAttachmentId(account, group, fixture.uri.toString())
        val target = DraftAttachmentTarget(account, group, id)
        val state = withContext(Dispatchers.Main.immediate) { preparationState(context) }
        try {
            val pending =
                ConversationAttachmentReader(state, context)
                    .readPickedDocuments(
                        listOf(fixture.uri),
                        bytesBudget = 1L,
                        allowFileBacked = true,
                        keepPdfMetadata = setOf(fixture.uri),
                    ).attachments
                    .single()
            val source = checkNotNull(pending.sourceFile)
            val drafts = pdfDraftRepository(context, native)
            val prepared = checkNotNull(stageGenericAttachment(drafts, target, pending))
            assertFalse("the temporary staging copy must be released", source.file.exists())
            assertEquals(fixture.original.size.toLong(), prepared.storedBytes)

            val replacement = ByteArray(fixture.original.size)
            fixture.source.writeBytes(replacement)
            val pickerBytes = checkNotNull(context.contentResolver.openInputStream(fixture.uri)).use { it.readBytes() }
            assertArrayEquals(replacement, pickerBytes)

            val snapshots =
                StoredComposerPdf { document, use ->
                    native.withStoredComposerPdf(context.cacheDir, account, group, document, use)
                }
            val metadata = inspectComposerPdf(context, fixture.uri, "incremental.pdf", prepared, snapshots)
            assertTrue(metadata is PdfMetadataResult.Removable)
            val stale = prepared.copy(storedBytes = prepared.storedBytes + 1)
            assertNull(inspectComposerPdf(context, fixture.uri, "incremental.pdf", stale, snapshots))
        } finally {
            state.mutationsScope.cancel()
        }
        return target
    }

    /** Restores through the production cache and provider, then compares the restored bytes to the original. */
    private suspend fun verifyRestoredPdfDraft(
        context: Context,
        native: Marmot,
        target: DraftAttachmentTarget,
        original: ByteArray,
    ) {
        val drafts = pdfDraftRepository(context, native)
        val read = drafts.files.revisioned(target.accountRef, target.groupIdHex).getOrThrow()
        val presentation = ContextDraftPresentation(context)
        val attempt = DraftRestoreAttempt(presentation, drafts, target.accountRef, read)
        try {
            val restored = attempt.materializeAll(read.draft?.mediaAttachments.orEmpty(), emptyList())
            val (attachment, uri) = restored.added.single()
            assertEquals(target.attachmentId, attachment.id)
            val bytes = checkNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes() }
            assertArrayEquals(original, bytes)
        } finally {
            attempt.releaseUnadopted()
        }
    }

    /** Opens the isolated draft account database and closes it before another client reopens it. */
    private suspend fun <T> withPdfDraftNative(
        root: File,
        relay: String,
        use: suspend (Marmot) -> T,
    ): T {
        val native =
            Marmot.newWithConfiguration(
                root.absolutePath,
                listOf(relay),
                MarmotOptions(
                    relayPolicy = RelayPolicyFfi.ALLOW_LOOPBACK_RELAYS_AND_BLOBS,
                    deployment = marmotDeploymentWhiteNoise(),
                ),
            )
        try {
            native.start()
            return use(native)
        } finally {
            withContext(NonCancellable) { native.shutdownAndClose() }
        }
    }

    /** A new Android draft repository backed by the isolated test client. */
    private fun pdfDraftRepository(
        context: Context,
        native: Marmot,
    ): MessageDraftRepository {
        val gateway = MarmotMessageDraftGateway { native }
        return MessageDraftRepository(gateway, EditorSessionStore.create(context))
    }

    /** Cleaned and retained originals both remain usable; a small budget also exercises private file staging. */
    @Test
    fun realDocumentsPreservePageRenderingAndOriginalBytesAcrossPreparationPaths() =
        runBlocking {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val context = instrumentation.targetContext
            val state = withContext(Dispatchers.Main.immediate) { preparationState(context) }
            val reader = ConversationAttachmentReader(state, context)
            val shares = PrivateShareFiles(context)
            val fixtures = mutableListOf<PdfFixture>()
            try {
                for (name in listOf("ghostscript", "form-photo", "incremental")) {
                    val fixture = stageFixture(shares, instrumentation.context.assets, name)
                    fixtures.add(fixture)
                    verifyPreparation(reader, fixture.uri, fixture.source, fixture.original)
                }
                verifyMixedPreparation(reader, fixtures[1], fixtures[2])
            } finally {
                try {
                    val deletions = fixtures.map { shares.delete(it.uri) }
                    check(deletions.all { it })
                } finally {
                    state.mutationsScope.cancel()
                }
            }
        }

    /** Stages a named synthetic PDF behind the production content provider. */
    private fun stageFixture(
        shares: PrivateShareFiles,
        assets: AssetManager,
        name: String,
    ): PdfFixture {
        val input = assets.open("pdf-preparation/$name.pdf.b64")
        val decoder = Base64.getMimeDecoder()
        val original = input.use { decoder.decode(it.readBytes()) }
        val (uri, source) = shares.newFile()
        try {
            source.writeBytes(original)
            shares.finish(uri, "$name.pdf", "application/pdf", original.size.toLong())
            return PdfFixture(uri, source, original)
        } catch (error: Exception) {
            shares.delete(uri)
            throw error
        }
    }

    /** A batch keeps only the explicitly selected PDF, even when both payloads are private staged files. */
    private suspend fun verifyMixedPreparation(
        reader: ConversationAttachmentReader,
        keep: PdfFixture,
        clean: PdfFixture,
    ) {
        for (fileBacked in listOf(false, true)) {
            val outcome =
                reader.readPickedDocuments(
                    listOf(clean.uri, keep.uri),
                    bytesBudget = if (fileBacked) 1L else clean.original.size.toLong() + keep.original.size,
                    allowFileBacked = fileBacked,
                    keepPdfMetadata = setOf(keep.uri),
                )
            val staged = outcome.attachments.mapNotNull { it.sourceFile }
            try {
                assertTrue(outcome.failures.isEmpty())
                assertEquals(2, outcome.attachments.size)
                assertEquals(if (fileBacked) 2 else 0, staged.size)
                val (cleaned, kept) = outcome.attachments
                val cleanedBytes = cleaned.sourceFile?.file?.readBytes() ?: cleaned.plaintextBytes
                verifyCleaned(clean.source, clean.original, cleanedBytes)
                assertArrayEquals(keep.original, kept.sourceFile?.file?.readBytes() ?: kept.plaintextBytes)
                assertArrayEquals(clean.original, clean.source.readBytes())
                assertArrayEquals(keep.original, keep.source.readBytes())
            } finally {
                staged.forEach { it.close() }
            }
            staged.forEach { assertFalse(it.file.exists()) }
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
