package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.marmotkit.MessageDraftAttachmentInputFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.SelectedMessageDraftAttachmentFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.marmotkit.SelectedMessageDraftFfi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests for scrubbed PDFs, agent-addressed captions, and duplicate composer document picks on replies (#5640). */
class MediaReplyDraftMatchingTest {
    /** A scrubbed PDF reply matches its remembered pre-scrub native draft body and rejects genuine changes. */
    @Test
    fun scrubbedPdfReplyMatchesRememberedNativeDraftBodyAndRejectsGenuineChanges() {
        val originalBytes = "original-pdf-with-author-metadata".encodeToByteArray()
        val scrubbedBytes = "original-pdf-with-               ".encodeToByteArray()
        val nativePdf = PendingAttachment(originalBytes, "application/pdf", "report.pdf")
        val scrubbedPdf =
            nativePdf
                .copy(nativeDraftAttachmentId = "document-pdf-1")
                .rememberingNativeDraftBody()
                .copy(plaintextBytes = scrubbedBytes)

        assertAdmission(listOf("document-pdf-1" to nativePdf), listOf(scrubbedPdf), listOf("document-pdf-1"))
        // A later attempt after a failed send where the draft already holds scrubbed bytes also matches.
        assertAdmission(
            listOf("document-pdf-1" to nativePdf.copy(plaintextBytes = scrubbedBytes)),
            listOf(scrubbedPdf),
            listOf("document-pdf-1"),
        )
        // Genuine concurrent byte replacement in the native draft is still rejected.
        val replacedBytes = "completely-different-pdf-contents".encodeToByteArray()
        assertAdmission(
            listOf("document-pdf-1" to nativePdf.copy(plaintextBytes = replacedBytes)),
            listOf(scrubbedPdf),
            null,
        )
        // Replacing the draft attachment under a different native ID is still rejected.
        assertAdmission(listOf("document-pdf-other" to nativePdf), listOf(scrubbedPdf), null)
    }

    /** Duplicate composer document picks share one native document ID and stage distinct IDs with clean rollback. */
    @Test
    fun duplicateComposerDocumentPicksStageDistinctDocumentIdsAndRollbackCleanly() {
        val originalBytes = "original-pdf-with-author-metadata".encodeToByteArray()
        val scrubbedBytes = "original-pdf-with-               ".encodeToByteArray()
        val nativeDoc = PendingAttachment(originalBytes, "application/pdf", "report.pdf")
        val scrubbedDoc =
            nativeDoc
                .copy(nativeDraftAttachmentId = "document-shared-1")
                .rememberingNativeDraftBody()
                .copy(plaintextBytes = scrubbedBytes)
        val original = revision()
        val saved = revision()
        var submitted: List<MessageDraftAttachmentFfi>? = null
        var rollbackInputs: List<MessageDraftAttachmentInputFfi>? = null
        val previous = content("caption", listOf(descriptor("document-shared-1", nativeDoc)))
        val engine =
            nativeBoundary { method, args ->
                when (method) {
                    "selectedMessageDraft" -> SelectedMessageDraftFfi(original, previous)
                    "messageDraftAttachmentIfRevision" -> {
                        assertSame(original, args[1])
                        assertEquals("document-shared-1", args[2])
                        originalBytes
                    }
                    "saveMessageDraftIfRevision" -> {
                        submitted = (args[4] as List<*>).map { it as MessageDraftAttachmentFfi }
                        SelectedMessageDraftFfi(saved, null)
                    }
                    "saveMessageDraftInputsIfRevision" -> {
                        @Suppress("UNCHECKED_CAST")
                        rollbackInputs = args[4] as List<MessageDraftAttachmentInputFfi>
                        SelectedMessageDraftFfi(revision(), previous)
                    }
                    else -> error(method)
                }
            }

        val picks = listOf(scrubbedDoc, scrubbedDoc)
        val staged = requireNotNull(engine.stageMediaReply("account", "group", "poll-original", "caption", picks))
        assertSame(saved, staged.revision)
        val savedAttachments = requireNotNull(submitted)
        assertEquals(2, savedAttachments.size)
        assertEquals("document-shared-1", savedAttachments[0].id)
        assertTrue(savedAttachments[1].id.startsWith(DOCUMENT_ATTACHMENT_ID_PREFIX))
        assertFalse(savedAttachments[0].id == savedAttachments[1].id)
        assertTrue(savedAttachments.all { it.plaintext.contentEquals(scrubbedBytes) })

        engine.rollbackStagedMediaReply("account", staged)
        val expectedRollback =
            listOf(
                MessageDraftAttachmentInputFfi.Retained("document-shared-1"),
                MessageDraftAttachmentInputFfi.Removed(savedAttachments[1].id),
            )
        assertEquals(expectedRollback, rollbackInputs)
    }

    /** Non-document duplicate picks and drafts holding an extra unmatched document remain rejected. */
    @Test
    fun nonDocumentDuplicatePicksAndExtraNativeDocumentsStillConflict() {
        val nativeDoc = PendingAttachment("pdf-bytes".encodeToByteArray(), "application/pdf", "report.pdf")
        val docPick = nativeDoc.copy(nativeDraftAttachmentId = "document-shared-1")
        val visualPick = PendingAttachment(byteArrayOf(1), "image/jpeg", "pick", nativeDraftAttachmentId = "photo-1")
        val otherDoc = PendingAttachment(byteArrayOf(7, 8), "text/plain", "other.txt")

        assertAdmission(listOf("photo-1" to visualPick), listOf(visualPick, visualPick), null)
        assertAdmission(
            listOf("document-shared-1" to nativeDoc, "document-other" to otherDoc),
            listOf(docPick, docPick),
            null,
        )
    }

    /** Agent auto-addressed reply captions match the raw draft text while staging the addressed caption. */
    @Test
    fun agentAddressedCaptionMatchesRawDraftTextAndRejectsGenuineEdits() {
        val addressed = "@npub1agentaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa check this"
        val pick = PendingAttachment(byteArrayOf(1), "image/jpeg", "pick")
        for (savedText in listOf(" check this ", addressed)) {
            val original = revision()
            val saved = revision()
            var stagedContent: String? = null
            val engine =
                nativeBoundary { method, args ->
                    when (method) {
                        "selectedMessageDraft" ->
                            SelectedMessageDraftFfi(original, content(savedText, listOf(descriptor("id", pick))))
                        "messageDraftAttachmentIfRevision" -> byteArrayOf(1)
                        "saveMessageDraftIfRevision" -> {
                            assertSame(original, args[1])
                            stagedContent = args[2] as String
                            assertEquals("poll-original", args[3])
                            SelectedMessageDraftFfi(saved, null)
                        }
                        else -> error(method)
                    }
                }
            val result =
                engine.stageMediaReply("account", "group", "poll-original", addressed, listOf(pick), "check this")
            assertSame(saved, result?.revision)
            assertEquals(addressed, stagedContent)
        }

        val conflictEngine =
            nativeBoundary { method, _ ->
                when (method) {
                    "selectedMessageDraft" ->
                        SelectedMessageDraftFfi(
                            revision(),
                            content("edited concurrently", listOf(descriptor("id", pick))),
                        )
                    "messageDraftAttachmentIfRevision" -> byteArrayOf(1)
                    else -> error("Conflicting draft must not be saved: $method")
                }
            }
        assertNull(
            conflictEngine.stageMediaReply("account", "group", "poll-original", addressed, listOf(pick), "check this"),
        )
    }

    /** Verifies draft-to-outgoing matching and staged plaintext propagation. */
    private fun assertAdmission(
        nativeAttachments: List<Pair<String, PendingAttachment>>,
        outgoing: List<PendingAttachment>,
        expectedIds: List<String>?,
    ) {
        val original = revision()
        val saved = revision()
        var submitted: List<MessageDraftAttachmentFfi>? = null
        val engine =
            nativeBoundary { method, args ->
                when (method) {
                    "selectedMessageDraft" ->
                        SelectedMessageDraftFfi(
                            original,
                            content(
                                "caption",
                                nativeAttachments.map { (id, pick) -> descriptor(id, pick) },
                            ),
                        )
                    "messageDraftAttachmentIfRevision" -> {
                        assertSame(original, args[1])
                        nativeAttachments.single { it.first == args[2] }.second.plaintextBytes
                    }
                    "saveMessageDraftIfRevision" -> {
                        submitted = (args[4] as List<*>).map { it as MessageDraftAttachmentFfi }
                        SelectedMessageDraftFfi(saved, null)
                    }
                    else -> error(method)
                }
            }
        val actual = engine.stageMediaReply("account", "group", "poll-original", "caption", outgoing)?.revision
        assertSame(if (expectedIds == null) null else saved, actual)
        assertEquals(expectedIds, submitted?.map { it.id })
        submitted?.zip(outgoing)?.forEach { (native, pick) ->
            assertTrue(native.plaintext.contentEquals(pick.plaintextBytes))
        }
    }

    private fun descriptor(
        id: String,
        pick: PendingAttachment,
    ) = SelectedMessageDraftAttachmentFfi(
        id,
        pick.fileName,
        pick.mediaType,
        pick.plaintextBytes.size.toULong(),
        pick.dim,
        pick.thumbhash,
        null,
        emptyList(),
    )

    private fun content(
        text: String,
        attachments: List<SelectedMessageDraftAttachmentFfi>,
    ) = SelectedMessageDraftContentFfi("group", text, null, attachments, 1L, 1L)

    private fun revision(): MessageDraftRevisionFfi {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return unsafeClass
            .getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, MessageDraftRevisionFfi::class.java) as MessageDraftRevisionFfi
    }
}
