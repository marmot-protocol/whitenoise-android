package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.taggedVoiceM4aBytes
import dev.ipf.whitenoise.android.core.twoFrameGif
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataRefusal
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataResult
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataScrubber
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import dev.ipf.whitenoise.android.share.ShareFileImporter
import dev.ipf.whitenoise.android.share.SharePayload
import dev.ipf.whitenoise.android.share.ShareRequest
import dev.ipf.whitenoise.android.share.ShareSourceMetadata
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.acceptedUploadResult
import dev.ipf.whitenoise.android.state.finishMediaFixture
import dev.ipf.whitenoise.android.state.mediaSendReconciliationAppState
import dev.ipf.whitenoise.android.state.uploadCapturingController
import dev.ipf.whitenoise.android.ui.conversation.media.ComposerPdfMetadataChoices
import dev.ipf.whitenoise.android.ui.conversation.media.ComposerPdfState
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedSendLimits
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Inflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Gate for #3377: Files PDFs reach MDK scrubbed, and unscrubbable PDFs are only sent once the person chooses. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DocumentUploadPrivacyCoverageTest {
    private var fileSeq = 0

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val text = "Meeting notes: bring the WNPrivate agenda and the Ghostscript manual.\n".toByteArray()

    /** Registers the scripted provider and starts from an empty staging directory. */
    @Before
    fun setUp() {
        Robolectric.setupContentProvider(ScriptedPickProvider::class.java, AUTHORITY)
        File(context.cacheDir, MediaCacheDirs.UPLOAD_SOURCES).deleteRecursively()
    }

    /** Releases the scripted picks and anything a test left staged. */
    @After
    fun tearDown() {
        ScriptedPickProvider.picks.clear()
        File(context.cacheDir, MediaCacheDirs.UPLOAD_SOURCES).deleteRecursively()
    }

    /** The fixtures hide private values in plain and compressed bytes, and the inflater finds both. */
    @Test
    fun fixturesCarryMetadataTheScanFinds() {
        TAGGED.forEach { name -> assertTrue("$name is tagged", leaks(fixture(name)).isNotEmpty()) }
        val objectStreams = fixture("object-streams")
        assertFalse(objectStreams.containsText("WNPrivateCompany"))
        assertTrue(inflatedStreams(objectStreams).any { it.containsText("WNPrivateCompany") })
        REFUSED.forEach { (name, reason) ->
            assertEquals(name, PdfMetadataResult.Refused(reason), PdfMetadataScrubber.inspect(fixture(name)))
        }
    }

    /** Tagged PDFs picked through Files and read into memory reach MDK clean; a text file beside them is unchanged. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun inMemoryFilesPicksReachMdkClean() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            try {
                val sources = TAGGED.associate { "$it.pdf" to fixture(it) }
                val uris = sources.map { (name, bytes) -> pick(name, PDF, bytes, bytes.size.toLong()) }
                val notes = pick("notes.txt", "text/plain", text, text.size.toLong())

                val sent = send(uris + notes, expectedUploads = sources.size + 1)

                assertTrue(sent.accepted)
                sources.forEach { (name, source) -> assertCleanCopyOf(name, source, sent.upload(name)) }
                assertArrayEquals("a non-PDF document is sent byte-for-byte", text, sent.upload("notes.txt"))
            } finally {
                Dispatchers.resetMain()
            }
        }

    /** Tagged PDFs too large for memory are staged to files, and the files MDK uploads from are clean. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun stagedFilesPicksReachMdkClean() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            try {
                val sources = STAGED.associate { "large-$it.pdf" to fixture(it) }
                val uris = sources.map { (name, bytes) -> pick(name, PDF, bytes, LARGE) }
                val notes = pick("large-notes.txt", "text/plain", text, LARGE)

                val sent = send(uris + notes, expectedUploads = sources.size + 1)

                assertTrue(sent.accepted)
                assertEquals("every staged pick uploads from a file", sources.size + 1, sent.fromFiles)
                sources.forEach { (name, source) -> assertCleanCopyOf(name, source, sent.upload(name)) }
                assertArrayEquals("a staged non-PDF document is unchanged", text, sent.upload("large-notes.txt"))
            } finally {
                Dispatchers.resetMain()
            }
        }

    /** A legacy Files draft saved with its PDF metadata is cleaned on a copy; the native draft's array is untouched. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun preparedFilesDraftsAreCleanedOnACopy() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            try {
                val names = listOf("ghostscript", "flate-xmp")
                val drafts = names.associate { "draft-$it.pdf" to draft("draft-$it.pdf", PDF, fixture(it)) }
                val prepared =
                    drafts.entries.associate { (name, draft) ->
                        pick(name, PDF, draft.plaintext, draft.plaintext.size.toLong()) to draft.toPendingAttachment()
                    }

                val sent = send(prepared.keys.toList(), prepared, expectedUploads = drafts.size)

                assertTrue(sent.accepted)
                names.forEach { name ->
                    val source = fixture(name)
                    val draft = checkNotNull(drafts["draft-$name.pdf"])
                    assertCleanCopyOf(name, source, sent.upload("draft-$name.pdf"))
                    assertArrayEquals("the native $name draft's own array is never rewritten", source, draft.plaintext)
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    /** Signed, encrypted and unsupported PDFs without a choice never reach MDK and leave the draft unchanged. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun refusedPdfsWithoutAChoiceNeverReachMdk() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            try {
                REFUSED.keys.forEach { name ->
                    val source = fixture(name)
                    val small = pick("refused-$name.pdf", PDF, source, source.size.toLong())
                    val large = pick("refused-large-$name.pdf", PDF, source, LARGE)
                    val draftUri = pick("refused-draft-$name.pdf", PDF, source, source.size.toLong())
                    val draft = draft("refused-draft-$name.pdf", PDF, source.copyOf())
                    val prepared = mapOf(draftUri to draft.toPendingAttachment())
                    listOf(
                        "$name in memory" to send(listOf(small), expectedUploads = 0),
                        "$name staged" to send(listOf(large), expectedUploads = 0),
                        "$name draft" to send(listOf(draftUri), prepared, expectedUploads = 0),
                    ).forEach { (label, sent) ->
                        assertFalse("$label is rejected", sent.accepted)
                        assertTrue("$label never reaches MDK: ${sent.uploads.keys}", sent.uploads.isEmpty())
                        assertEquals(label, AppText.Resource(R.string.media_file_pdf_metadata_kept), sent.toast)
                    }
                    assertArrayEquals("the native $name draft's own array is never rewritten", source, draft.plaintext)
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    /** A Files photo keeps its name, and a HEIC reported as opaque binary is never uploaded as a raw document. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun filesPhotosKeepTheirNamesAndOpaqueHeicIsNeverSentRaw() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            try {
                val gif = twoFrameGif()
                val named = send(listOf(pick("holiday.gif", "image/gif", gif, gif.size.toLong())), expectedUploads = 1)
                assertTrue(named.accepted)
                named.upload("holiday.gif")

                val heic =
                    byteArrayOf(0, 0, 0, 24) + "ftypheic".encodeToByteArray() + ByteArray(4) +
                        "mif1heic".encodeToByteArray() + ByteArray(64)
                val opaque = pick("IMG_0001.heic", "application/octet-stream", heic, heic.size.toLong())
                val sent = send(listOf(opaque), expectedUploads = 1)
                assertTrue(
                    "only a re-encoded image reaches MDK: ${sent.uploads.keys}",
                    sent.uploads.none { (name, bytes) -> name.endsWith(".heic") || bytes.contentEquals(heic) },
                )
            } finally {
                Dispatchers.resetMain()
            }
        }

    /** A prepared signed PDF the person chose to send as it is reaches MDK with its original bytes. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun preparedPdfMarkedToKeepMetadataUploadsTheOriginal() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            try {
                val signed = fixture("signed")
                val uri = pick("kept-signed.pdf", PDF, signed, signed.size.toLong())
                val kept = PendingAttachment(signed.copyOf(), PDF, "kept-signed.pdf")
                val unconfirmed = send(listOf(uri), mapOf(uri to kept), expectedUploads = 0)
                assertTrue("a refused PDF without a choice is not sent", unconfirmed.uploads.isEmpty())

                val sent =
                    send(listOf(uri), mapOf(uri to kept), expectedUploads = 1) { sender ->
                        sender.pdfChoices.record(
                            uri,
                            ComposerPdfState("kept-signed.pdf", PdfMetadataScrubber.inspect(signed)),
                        )
                        sender.pdfChoices.approveForTest(uri)
                    }

                assertTrue(sent.accepted)
                assertArrayEquals(signed, sent.uploads.values.single())
            } finally {
                Dispatchers.resetMain()
            }
        }

    /** After the person confirms, a signed PDF reaches MDK with its original bytes, in memory and staged. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun confirmedChoiceUploadsTheOriginal() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            try {
                val signed = fixture("signed")
                val small = pick("chosen-signed.pdf", PDF, signed, signed.size.toLong())
                val large = pick("chosen-large-signed.pdf", PDF, signed, LARGE)
                listOf(small, large).forEach { uri ->
                    val sent =
                        send(listOf(uri), expectedUploads = 1) { sender ->
                            val choices = sender.pdfChoices
                            choices.record(uri, ComposerPdfState("signed.pdf", PdfMetadataScrubber.inspect(signed)))
                            choices.approveForTest(uri)
                        }

                    assertTrue("$uri is accepted", sent.accepted)
                    assertArrayEquals("$uri is sent as it is", signed, sent.uploads.values.single())
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    /** A ZIP with an ordinary, uncompressed PDF entry stays intact through Files. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun zipContainingPdfKeepsItsBytesAndCrc() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            try {
                val pdf = fixture("ghostscript")
                val buffer = ByteArrayOutputStream()
                ZipOutputStream(buffer).use { zip ->
                    val entry =
                        ZipEntry("example.pdf").apply {
                            method = ZipEntry.STORED
                            size = pdf.size.toLong()
                            crc = CRC32().apply { update(pdf) }.value
                        }
                    zip.putNextEntry(entry)
                    zip.write(pdf)
                    zip.closeEntry()
                }
                val original = buffer.toByteArray()
                val uri = pick("entries.zip", "application/zip", original, original.size.toLong())
                val sent = send(listOf(uri), expectedUploads = 1)

                assertArrayEquals(original, sent.upload("entries.zip"))
                ZipInputStream(sent.upload("entries.zip").inputStream()).use { zip ->
                    assertEquals("example.pdf", zip.nextEntry.name)
                    assertArrayEquals(pdf, zip.readBytes())
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    /** A supported PDF can go as its exact original after choosing Keep metadata for that attachment only. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun keepMetadataSendsOriginalPreparedBytes() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            try {
                val raw = fixture("ghostscript")
                val uri = pick("invoice.pdf", PDF, raw, raw.size.toLong())
                val kept = PendingAttachment(raw, PDF, "invoice.pdf")
                val sent =
                    send(listOf(uri), mapOf(uri to kept), expectedUploads = 1) { sender ->
                        val choices = sender.pdfChoices
                        choices.record(uri, ComposerPdfState("invoice.pdf", PdfMetadataScrubber.inspect(raw)))
                        choices.toggleKeepMetadata(uri)
                        var consent = emptySet<Uri>()
                        choices.confirmThen(listOf(uri), { error("unexpected refusal") }) { consent = it }
                        consent
                    }

                assertArrayEquals(raw, sent.upload("invoice.pdf"))
            } finally {
                Dispatchers.resetMain()
            }
        }

    /** A tagged PDF shared into the app is imported to a private file and read through Files clean. */
    @Test
    fun incomingSharedPdfIsCleaned() =
        runTest {
            val source = fixture("ghostscript")
            val files = PrivateShareFiles(context)
            val importer =
                ShareFileImporter(
                    files,
                    { _, _ -> ShareSourceMetadata("shared.pdf", PDF, source.size.toLong()) },
                    { _, _ -> ByteArrayInputStream(source) },
                )
            val request =
                ShareRequest(
                    SharePayload(null, listOf(Uri.parse("content://external/shared-pdf")), PDF),
                    shortcutId = null,
                    requestId = "pdf-metadata-share",
                )
            try {
                val uri =
                    importer
                        .import(request)
                        .payload.streamUris
                        .single()
                val reader =
                    ConversationAttachmentReader(
                        mediaSendReconciliationAppState(),
                        context,
                        fileBackedLimits = { LIMITS },
                    )
                val read = reader.readPickedDocuments(listOf(uri))
                assertCleanCopyOf("shared", source, read.attachments.single().plaintextBytes)
            } finally {
                files.leases.releaseRequest(request.requestId)
            }
        }

    /** Unscrubbed voice notes are scrubbed before reaching MDK, and malformed voice files fail closed (#5133). */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun outgoingVoiceNotesAreScrubbedBeforeMdkUploadAndMalformedVoiceFailsClosed() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val uploads = ConcurrentHashMap<String, ByteArray>()
            val uploaded = CompletableDeferred<Unit>()
            val controller =
                uploadCapturingController(
                    state,
                    inMemory = { req ->
                        req.attachments.forEach { uploads[it.fileName] = it.plaintext }
                        uploaded.complete(Unit)
                        acceptedUploadResult(req.attachments.size)
                    },
                    fromFiles = { req ->
                        req.attachments.forEach { uploads[it.fileName] = File(it.sourcePath).readBytes() }
                        uploaded.complete(Unit)
                        acceptedUploadResult(req.attachments.size)
                    },
                )
            try {
                controller.retryMembers()
                val sender =
                    ConversationMediaSender(state, controller, state.appContext, fileBackedLimits = { LIMITS }) {}
                val badFile = File(context.cacheDir, "bad-voice.m4a").apply { writeText("not-m4a") }
                val badOutcome = CompletableDeferred<Boolean>()
                sender.sendVoiceAttachment(badFile, 1_000L, { true }) { badOutcome.complete(it) }
                testScheduler.advanceUntilIdle()
                assertFalse("malformed voice note must fail closed", badOutcome.await())
                assertTrue("malformed voice note must never reach MDK", uploads.isEmpty())

                val tagged = taggedVoiceM4aBytes("voice-payload".toByteArray(), "com.android.version\u0000Android 15")
                val taggedFile = File(context.cacheDir, "tagged-voice.m4a").apply { writeBytes(tagged) }
                val goodOutcome = CompletableDeferred<Boolean>()
                sender.sendVoiceAttachment(taggedFile, 1_500L, { true }) { goodOutcome.complete(it) }
                testScheduler.advanceUntilIdle()
                assertTrue(goodOutcome.await())
                uploaded.await()
                val sent = uploads.values.single()
                val ascii = String(sent, Charsets.ISO_8859_1)
                assertFalse("com.android.version" in ascii)
                assertTrue("voice-payload" in ascii)
                assertM4aTimestampsZeroed(sent)
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** Verifies every `mvhd`, `tkhd`, and `mdhd` timestamp box in uploaded M4A bytes has zeroed timestamps. */
    private fun assertM4aTimestampsZeroed(m4a: ByteArray) {
        val timestampBoxes = listOf("mvhd", "tkhd", "mdhd")
        val ascii = String(m4a, Charsets.ISO_8859_1)
        for (box in timestampBoxes) {
            val typeIndex = ascii.indexOf(box)
            assertTrue("expected $box box in uploaded voice M4A", typeIndex >= 4)
            // FullBox layout: [size:4][type:4][version:1][flags:3][creation_time:4][modification_time:4]
            val creationOffset = typeIndex + 8
            val modificationOffset = typeIndex + 12
            val creation = readU32Be(m4a, creationOffset)
            val modification = readU32Be(m4a, modificationOffset)
            assertEquals("$box creation_time must be zeroed before upload", 0L, creation)
            assertEquals("$box modification_time must be zeroed before upload", 0L, modification)
        }
    }

    private fun readU32Be(
        bytes: ByteArray,
        offset: Int,
    ): Long =
        ((bytes[offset].toLong() and 0xffL) shl 24) or
            ((bytes[offset + 1].toLong() and 0xffL) shl 16) or
            ((bytes[offset + 2].toLong() and 0xffL) shl 8) or
            (bytes[offset + 3].toLong() and 0xffL)

    /** What MDK received from one send, by file name, and how the send ended. */
    private class SentDocuments(
        val accepted: Boolean,
        val uploads: Map<String, ByteArray>,
        val fromFiles: Int,
        val toast: AppText?,
    ) {
        fun upload(name: String): ByteArray = checkNotNull(uploads[name]) { "$name never reached MDK: ${uploads.keys}" }
    }

    /** Sends [documents] through the real sender and waits for rejection or [expectedUploads] attachments. */
    private suspend fun TestScope.send(
        documents: List<Uri>,
        prepared: Map<Uri, PendingAttachment> = emptyMap(),
        expectedUploads: Int,
        choose: (ConversationMediaSender) -> Set<Uri> = { emptySet() },
    ): SentDocuments {
        val state = mediaSendReconciliationAppState()
        val uploads = ConcurrentHashMap<String, ByteArray>()
        val fileNames = ConcurrentHashMap.newKeySet<String>()
        val uploaded = CompletableDeferred<Unit>()
        val record = { name: String, bytes: ByteArray ->
            uploads[name] = bytes
            if (uploads.size >= expectedUploads) uploaded.complete(Unit)
        }
        val controller =
            uploadCapturingController(
                state,
                inMemory = { request ->
                    request.attachments.forEach { record(it.fileName, it.plaintext) }
                    acceptedUploadResult(request.attachments.size)
                },
                fromFiles = { request ->
                    request.attachments.forEach {
                        fileNames += it.fileName
                        record(it.fileName, File(it.sourcePath).readBytes())
                    }
                    acceptedUploadResult(request.attachments.size)
                },
            )
        val outcome = CompletableDeferred<Boolean>()
        try {
            controller.retryMembers()
            val sender = ConversationMediaSender(state, controller, state.appContext, fileBackedLimits = { LIMITS }) {}
            val consent = choose(sender)
            sender.sendStagedAttachments(
                imageSlots = emptyList(),
                documentUris = documents,
                caption = "",
                preparedDocumentAttachments = prepared,
                onAccepted = { outcome.complete(true) },
                onRejected = { outcome.complete(false) },
                keepPdfMetadata = consent,
            )
            val accepted = outcome.await()
            if (accepted && expectedUploads > 0) uploaded.await()
            testScheduler.advanceUntilIdle()
            return SentDocuments(accepted, uploads.toMap(), fileNames.size, state.toast?.title)
        } finally {
            finishMediaFixture(controller, state)
        }
    }

    private fun ComposerPdfMetadataChoices.approveForTest(uri: Uri): Set<Uri> {
        var approved = emptySet<Uri>()
        confirmThen(listOf(uri), { error("unexpected refusal") }) { approved = it }
        assertNotNull("a refused PDF asks before it is sent", decision)
        confirm()
        return approved
    }

    /** Checks that [uploaded] is a same-length rewrite of the tagged [source] with no private value left. */
    private fun assertCleanCopyOf(
        label: String,
        source: ByteArray,
        uploaded: ByteArray,
    ) {
        assertEquals("$label keeps its length", source.size, uploaded.size)
        assertFalse("$label was cleaned", source.contentEquals(uploaded))
        assertTrue("$label leaked ${leaks(uploaded)}", leaks(uploaded).isEmpty())
    }

    /** The private values in [bytes], raw or inside any stream that inflates. */
    private fun leaks(bytes: ByteArray): Set<String> =
        (listOf(bytes) + inflatedStreams(bytes)).flatMapTo(sortedSetOf()) { data ->
            PRIVATE_PATTERN.findAll(String(data, Charsets.ISO_8859_1)).map { it.value }.toList()
        }

    /** Every zlib or raw-deflate stream body in [bytes], found independently of the production parser. */
    private fun inflatedStreams(bytes: ByteArray): List<ByteArray> {
        val marker = "stream".toByteArray(Charsets.ISO_8859_1)
        val streams = mutableListOf<ByteArray>()
        var at = bytes.indexOf(marker, 0)
        while (at >= 0) {
            var start = at + marker.size
            if (start < bytes.size && bytes[start] == '\r'.code.toByte()) start++
            if (start < bytes.size && bytes[start] == '\n'.code.toByte()) {
                val data = start + 1
                (inflate(bytes, data, nowrap = false) ?: inflate(bytes, data, nowrap = true))?.let(streams::add)
            }
            at = bytes.indexOf(marker, at + 1)
        }
        return streams
    }

    /** What inflating [bytes] from [start] produces, or null when it is not a deflate stream. */
    private fun inflate(
        bytes: ByteArray,
        start: Int,
        nowrap: Boolean,
    ): ByteArray? {
        val inflater = Inflater(nowrap).apply { setInput(bytes, start, bytes.size - start) }
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(BUFFER_BYTES)
        return try {
            while (!inflater.finished() && out.size() < MAX_INFLATED_BYTES) {
                val count = inflater.inflate(buffer)
                if (count == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
                out.write(buffer, 0, count)
            }
            out.toByteArray().takeIf { it.isNotEmpty() }
        } catch (_: DataFormatException) {
            null
        } finally {
            inflater.end()
        }
    }

    private fun ByteArray.indexOf(
        needle: ByteArray,
        from: Int,
    ): Int {
        for (i in from..size - needle.size) {
            if (needle.indices.all { this[i + it] == needle[it] }) return i
        }
        return -1
    }

    private fun ByteArray.containsText(text: String): Boolean = indexOf(text.toByteArray(Charsets.ISO_8859_1), 0) >= 0

    /** A committed fixture, decoded from its Base64 resource. */
    private fun fixture(name: String): ByteArray {
        val resource = checkNotNull(javaClass.getResourceAsStream("/pdf-metadata/$name.pdf.b64")) { name }
        return Base64.getMimeDecoder().decode(resource.use { it.readBytes() })
    }

    /** A native draft attachment as MarmotKit stores it. */
    private fun draft(
        name: String,
        mediaType: String,
        bytes: ByteArray,
    ) = MessageDraftAttachmentFfi(
        id = "media-$name",
        fileName = name,
        mediaType = mediaType,
        plaintext = bytes,
        dim = null,
        thumbhash = null,
        durationSeconds = null,
        waveformSamples = emptyList(),
    )

    /** Publishes one scripted pick through the provider and returns its content Uri. */
    private fun pick(
        name: String,
        mediaType: String,
        bytes: ByteArray,
        declaredSize: Long,
    ): Uri {
        val file = File(context.cacheDir, "provider-${fileSeq++}-$name").apply { writeBytes(bytes) }
        ScriptedPickProvider.picks[name] = ScriptedPick(file, mediaType, declaredSize)
        return Uri.parse("content://$AUTHORITY/$name")
    }

    private companion object {
        const val AUTHORITY = "dev.ipf.whitenoise.test.pdfmetadata"
        const val PDF = "application/pdf"
        const val MIB = 1024L * 1024L
        const val LARGE = 40L * MIB
        const val BUFFER_BYTES = 8 * 1024
        const val MAX_INFLATED_BYTES = 4 * 1024 * 1024
        val LIMITS = FileBackedSendLimits(perFileBytes = 64L * MIB, batchCiphertextBytes = 900L * MIB)
        val PRIVATE_PATTERN = Regex("WNPrivate[A-Za-z0-9]*|Ghostscript")
        val TAGGED =
            listOf("ghostscript", "object-streams", "flate-xmp", "incremental", "form-photo", "pdfa", "thumbnail-xmp")
        val STAGED = listOf("ghostscript", "object-streams", "incremental")
        val REFUSED =
            mapOf(
                "signed" to PdfMetadataRefusal.Signed,
                "encrypted" to PdfMetadataRefusal.Encrypted,
                "hex-xmp" to PdfMetadataRefusal.Unsupported,
            )
    }
}
