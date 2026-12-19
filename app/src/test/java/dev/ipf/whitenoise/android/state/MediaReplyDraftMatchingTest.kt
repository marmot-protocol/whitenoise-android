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

/** Unit tests for scrubbed PDFs, transformed captions, duplicate picks, and legacy names on replies (#5640). */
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
        val replacedBytes = "completely-different-pdf-contents".encodeToByteArray()
        assertAdmission(
            listOf("document-pdf-1" to nativePdf.copy(plaintextBytes = replacedBytes)),
            listOf(scrubbedPdf),
            null,
        )
        // Replacing the draft attachment under a different native ID is rejected even when bytes are identical.
        assertAdmission(listOf("document-pdf-other" to nativePdf), listOf(scrubbedPdf), null)
        assertAdmission(
            listOf("document-pdf-other" to nativePdf),
            listOf(nativePdf.copy(nativeDraftAttachmentId = "document-pdf-1")),
            null,
        )
    }

    /** Duplicate scrubbed document picks stage distinct IDs and rollback restores the exact original bytes inline. */
    @Test
    fun duplicateScrubbedDocumentPicksStageDistinctIdsAndRollbackRestoresOriginalBytes() {
        val originalBytes = "original-pdf-with-author-metadata".encodeToByteArray()
        val scrubbedBytes = "original-pdf-with-               ".encodeToByteArray()
        val nativeDoc = PendingAttachment(originalBytes, "application/pdf", "report.pdf")
        val scrubbedDoc =
            nativeDoc
                .copy(nativeDraftAttachmentId = "document-shared-1")
                .rememberingNativeDraftBody()
                .copy(plaintextBytes = scrubbedBytes)
        val store = StatefulReplyDraftBoundary("caption", listOf("document-shared-1" to nativeDoc))

        val picks = listOf(scrubbedDoc, scrubbedDoc)
        val staged =
            requireNotNull(
                store.engine.stageMediaReply("account", "group", "poll-original", "caption", picks),
            )
        assertTrue(staged.transformedPreviousDraft)
        assertEquals(2, store.currentAttachments.size)
        assertEquals("document-shared-1", store.currentAttachments[0].id)
        assertTrue(store.currentAttachments[1].id.startsWith(DOCUMENT_ATTACHMENT_ID_PREFIX))
        assertFalse(store.currentAttachments[0].id == store.currentAttachments[1].id)
        assertTrue(store.currentAttachments.all { it.plaintext.contentEquals(scrubbedBytes) })

        store.engine.rollbackStagedMediaReply("account", staged)
        assertEquals(1, store.currentAttachments.size)
        assertEquals("document-shared-1", store.currentAttachments.single().id)
        assertTrue(
            "rollback must restore original pre-scrub PDF bytes",
            store.currentAttachments
                .single()
                .plaintext
                .contentEquals(originalBytes),
        )
        assertEquals("caption", store.currentContent)
        assertNull(store.currentReplyTarget)
    }

    /** Bound IDs never fall back to content matching against distinct native attachments, even with identical bytes. */
    @Test
    fun boundIdsAndDuplicateExpansionCannotConsumeDistinctIdenticalNativeAttachments() {
        val docBytes = "identical-pdf-bytes".encodeToByteArray()
        val nativeDoc = PendingAttachment(docBytes, "application/pdf", "report.pdf")
        val docA = nativeDoc.copy(nativeDraftAttachmentId = "document-A")
        val docD =
            PendingAttachment(
                "doc-d".encodeToByteArray(),
                "application/pdf",
                "d.pdf",
                nativeDraftAttachmentId = "document-D",
            )
        val visualPick = PendingAttachment(byteArrayOf(1), "image/jpeg", "pick", nativeDraftAttachmentId = "photo-1")

        // Mixed selection where another surface cleared A and re-picked the same bytes as B.
        assertAdmission(
            listOf("document-B" to nativeDoc, "document-D" to docD),
            listOf(docA, docD, docD),
            null,
        )
        // Stale shelf with three A occurrences against native A + distinct identical-byte B in either order.
        assertAdmission(
            listOf("document-A" to nativeDoc, "document-B" to nativeDoc),
            listOf(docA, docA, docA),
            null,
        )
        assertAdmission(
            listOf("document-B" to nativeDoc, "document-A" to nativeDoc),
            listOf(docA, docA, docA),
            null,
        )
        // Non-document duplicate picks remain rejected.
        assertAdmission(listOf("photo-1" to visualPick), listOf(visualPick, visualPick), null)
    }

    /** Agent-addressed and translated reply captions match only the raw source draft and reject concurrent edits. */
    @Test
    fun transformedCaptionsMatchSourceDraftOnlyAndRollbackRestoresSourceText() {
        val addressed = "@npub1agentaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa Bonjour"
        val pick = PendingAttachment(byteArrayOf(1), "image/jpeg", "pick", nativeDraftAttachmentId = "photo-1")
        val store = StatefulReplyDraftBoundary(" Hello ", listOf("photo-1" to pick))

        val staged =
            requireNotNull(
                store.engine.stageMediaReply("account", "group", "poll-original", addressed, listOf(pick), "Hello"),
            )
        assertTrue(staged.transformedPreviousDraft)
        assertEquals(addressed, store.currentContent)
        assertEquals("poll-original", store.currentReplyTarget)

        store.engine.rollbackStagedMediaReply("account", staged)
        assertEquals(" Hello ", store.currentContent)
        assertNull(store.currentReplyTarget)

        // Concurrent edits — including one equal to the translated or addressed text — must fail closed.
        for (concurrentText in listOf("Bonjour", addressed, "edited concurrently")) {
            val conflict = StatefulReplyDraftBoundary(concurrentText, listOf("photo-1" to pick))
            assertNull(
                conflict.engine.stageMediaReply("account", "group", "poll-original", addressed, listOf(pick), "Hello"),
            )
            assertEquals(concurrentText, conflict.currentContent)
        }
    }

    /** Restored drafts with >255 UTF-8 byte filenames match original names, stage clamped names, and roll back. */
    @Test
    fun legacyOverlongFilenameMatchesOriginalStagesClampedAndRollsBackOriginalName() {
        val overlong = "報".repeat(100) + ".pdf"
        val bytes = "legacy-pdf".encodeToByteArray()
        val nativeDoc = PendingAttachment(bytes, "application/pdf", overlong)
        val normalized = nativeDoc.copy(nativeDraftAttachmentId = "document-legacy-1").withSafeUploadFileName()
        assertEquals("報".repeat(83) + ".pdf", normalized.fileName)
        assertEquals(overlong, normalized.nativeDraftFileName)

        val store = StatefulReplyDraftBoundary("caption", listOf("document-legacy-1" to nativeDoc))
        val staged =
            requireNotNull(
                store.engine.stageMediaReply("account", "group", "poll-original", "caption", listOf(normalized)),
            )
        assertTrue(staged.transformedPreviousDraft)
        assertEquals("報".repeat(83) + ".pdf", store.currentAttachments.single().fileName)

        store.engine.rollbackStagedMediaReply("account", staged)
        assertEquals(overlong, store.currentAttachments.single().fileName)

        // A native filename edit still conflicts.
        val editedStore =
            StatefulReplyDraftBoundary(
                "caption",
                listOf("document-legacy-1" to nativeDoc.copy(fileName = "renamed.pdf")),
            )
        assertNull(
            editedStore.engine.stageMediaReply("account", "group", "poll-original", "caption", listOf(normalized)),
        )
    }

    /** Verifies draft-to-outgoing matching and staged plaintext propagation. */
    private fun assertAdmission(
        nativeAttachments: List<Pair<String, PendingAttachment>>,
        outgoing: List<PendingAttachment>,
        expectedIds: List<String>?,
    ) {
        val store = StatefulReplyDraftBoundary("caption", nativeAttachments)
        val staged = store.engine.stageMediaReply("account", "group", "poll-original", "caption", outgoing)
        if (expectedIds == null) {
            assertNull(staged)
            return
        }
        assertEquals(expectedIds, store.currentAttachments.map { it.id })
        store.currentAttachments.zip(outgoing).forEach { (native, pick) ->
            assertTrue(native.plaintext.contentEquals(pick.plaintextBytes))
        }
    }

    /** Stateful in-memory native draft boundary that enforces revisions and applies Inline/Retained/Removed inputs. */
    private class StatefulReplyDraftBoundary(
        initialContent: String,
        initialAttachments: List<Pair<String, PendingAttachment>>,
    ) {
        private var currentRevision: MessageDraftRevisionFfi = newRevision()
        var currentContent: String = initialContent
            private set
        var currentReplyTarget: String? = null
            private set
        var currentAttachments: List<MessageDraftAttachmentFfi> =
            initialAttachments.map { (id, pick) ->
                MessageDraftAttachmentFfi(
                    id = id,
                    fileName = pick.fileName,
                    mediaType = pick.mediaType,
                    plaintext = pick.plaintextBytes.copyOf(),
                    dim = pick.dim,
                    thumbhash = pick.thumbhash,
                    durationSeconds = null,
                    waveformSamples = emptyList(),
                )
            }
            private set

        /** Builds the current descriptor-only snapshot matching [currentAttachments]. */
        private fun snapshot(): SelectedMessageDraftFfi =
            SelectedMessageDraftFfi(
                currentRevision,
                SelectedMessageDraftContentFfi(
                    "group",
                    currentContent,
                    currentReplyTarget,
                    currentAttachments.map { item ->
                        SelectedMessageDraftAttachmentFfi(
                            item.id,
                            item.fileName,
                            item.mediaType,
                            item.plaintext.size.toULong(),
                            item.dim,
                            item.thumbhash,
                            item.durationSeconds,
                            item.waveformSamples,
                        )
                    },
                    1L,
                    1L,
                ),
            )

        val engine =
            nativeBoundary { method, args ->
                when (method) {
                    "selectedMessageDraft" -> snapshot()
                    "messageDraftAttachmentIfRevision" -> {
                        assertSame(currentRevision, args[1])
                        currentAttachments.singleOrNull { it.id == args[2] }?.plaintext?.copyOf()
                    }
                    "saveMessageDraftIfRevision" -> {
                        assertSame(currentRevision, args[1])
                        currentContent = args[2] as String
                        currentReplyTarget = args[3] as String?
                        @Suppress("UNCHECKED_CAST")
                        val items = args[4] as List<MessageDraftAttachmentFfi>
                        currentAttachments = items.map { it.copy(plaintext = it.plaintext.copyOf()) }
                        currentRevision = newRevision()
                        snapshot()
                    }
                    "saveMessageDraftInputsIfRevision" -> {
                        assertSame(currentRevision, args[1])
                        val existingById = currentAttachments.associateBy { it.id }

                        @Suppress("UNCHECKED_CAST")
                        val inputs = args[4] as List<MessageDraftAttachmentInputFfi>
                        currentContent = args[2] as String
                        currentReplyTarget = args[3] as String?
                        currentAttachments =
                            inputs.mapNotNull { input ->
                                when (input) {
                                    is MessageDraftAttachmentInputFfi.Inline ->
                                        input.attachment.copy(plaintext = input.attachment.plaintext.copyOf())
                                    is MessageDraftAttachmentInputFfi.Retained ->
                                        requireNotNull(existingById[input.id]) { "Missing retained id ${input.id}" }
                                    is MessageDraftAttachmentInputFfi.Removed -> null
                                }
                            }
                        currentRevision = newRevision()
                        snapshot()
                    }
                    else -> error(method)
                }
            }

        /** Allocates an opaque revision token without calling the native constructor. */
        private fun newRevision(): MessageDraftRevisionFfi {
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
            return unsafeClass
                .getMethod("allocateInstance", Class::class.java)
                .invoke(unsafe, MessageDraftRevisionFfi::class.java) as MessageDraftRevisionFfi
        }
    }
}
