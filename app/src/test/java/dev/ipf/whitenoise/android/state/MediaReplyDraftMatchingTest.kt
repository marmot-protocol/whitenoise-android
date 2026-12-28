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
        assertSame(
            "filename-only rollback must reuse the outgoing byte array rather than retaining a duplicate copy",
            normalized.plaintextBytes,
            staged.rewrittenOriginals["document-legacy-1"]?.plaintext,
        )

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

    /** Editing the caption during upload still reconciles rewritten bytes and synthetic rows while keeping new text. */
    @Test
    fun rollbackAfterConcurrentCaptionEditReconcilesStagedRowsAndPreservesNewText() {
        val originalBytes = "original-pdf-with-author-metadata".encodeToByteArray()
        val scrubbedBytes = "original-pdf-with-               ".encodeToByteArray()
        val nativeDoc = PendingAttachment(originalBytes, "application/pdf", "report.pdf")
        val scrubbedDoc =
            nativeDoc
                .copy(nativeDraftAttachmentId = "document-shared-1")
                .rememberingNativeDraftBody()
                .copy(plaintextBytes = scrubbedBytes)
        val store = StatefulReplyDraftBoundary("review this", listOf("document-shared-1" to nativeDoc))

        val picks = listOf(scrubbedDoc, scrubbedDoc)
        val staged =
            requireNotNull(
                store.engine.stageMediaReply(
                    "account",
                    "group",
                    "target-a",
                    "@agent review this",
                    picks,
                    "review this",
                ),
            )
        assertEquals(2, store.currentAttachments.size)

        // Simulate a user typing a new caption while upload is running (advancing revision while keeping staged rows).
        store.simulateConcurrentTextEdit("next note")

        store.engine.rollbackStagedMediaReply("account", staged)
        assertEquals("next note", store.currentContent)
        assertNull(
            "reconciled rollback must restore previous reply target when draft still holds this attempt's target",
            store.currentReplyTarget,
        )
        assertEquals(1, store.currentAttachments.size)
        assertEquals("document-shared-1", store.currentAttachments.single().id)
        assertTrue(
            "reconciled rollback must restore original unscrubbed PDF bytes",
            store.currentAttachments
                .single()
                .plaintext
                .contentEquals(originalBytes),
        )
    }

    /** Changing only the reply target marks the draft transformed so failed sends restore the prior reply target. */
    @Test
    fun replyTargetOnlyStagingMarksDraftTransformedAndRollsBackReplyTarget() {
        val doc =
            PendingAttachment(
                "clean".encodeToByteArray(),
                "text/plain",
                "note.txt",
                nativeDraftAttachmentId = "document-1",
            )
        val store = StatefulReplyDraftBoundary("same caption", listOf("document-1" to doc))
        val staged =
            requireNotNull(
                store.engine.stageMediaReply("account", "group", "target-a", "same caption", listOf(doc)),
            )
        assertTrue("reply target change alone must trigger pre-acceptance rollback", staged.transformedPreviousDraft)
        assertEquals("target-a", store.currentReplyTarget)

        store.engine.rollbackStagedMediaReply("account", staged)
        assertNull("rollback must clear staged reply target so selecting target-b succeeds", store.currentReplyTarget)
    }

    /** White space at the ends of the caption is part of the draft, so only a changed one marks it transformed. */
    @Test
    fun onlyChangedWhitespaceAtTheEndsMarksTheDraftTransformed() {
        for ((caption, transformed) in listOf(" same caption\n" to false, "same caption" to true)) {
            val doc =
                PendingAttachment(
                    "clean".encodeToByteArray(),
                    "text/plain",
                    "note.txt",
                    nativeDraftAttachmentId = "document-1",
                )
            val store = StatefulReplyDraftBoundary(" same caption\n", listOf("document-1" to doc))
            store.currentReplyTarget = "target-a"
            val staged =
                requireNotNull(store.engine.stageMediaReply("account", "group", "target-a", caption, listOf(doc)))
            assertEquals(caption, store.currentContent)
            assertEquals(transformed, staged.transformedPreviousDraft)
        }
    }

    /** Reconciled rollback restores carried targets on clean/duplicate drafts while keeping independent targets. */
    @Test
    fun reconciledRollbackPreservesUntouchedOriginalsAndIndependentReplyTargets() {
        val pdfBytes = "clean-pdf".encodeToByteArray()
        val cleanDoc =
            PendingAttachment(pdfBytes, "application/pdf", "clean.pdf", nativeDraftAttachmentId = "document-clean-1")
        // Keep-metadata duplicate pick + concurrent text edit: failure removes synthetic copy, keeps original & text.
        val dupStore = StatefulReplyDraftBoundary("caption", listOf("document-clean-1" to cleanDoc))
        val dupStaged =
            requireNotNull(
                dupStore.engine.stageMediaReply("account", "group", "target-a", "caption", listOf(cleanDoc, cleanDoc)),
            )
        dupStore.simulateConcurrentEdit("newer text")
        dupStore.engine.rollbackStagedMediaReply("account", dupStaged)
        assertEquals("newer text", dupStore.currentContent)
        assertNull(dupStore.currentReplyTarget)
        assertEquals(listOf("document-clean-1"), dupStore.currentAttachments.map { it.id })
        assertTrue(pdfBytes.contentEquals(dupStore.currentAttachments.single().plaintext))

        // Target-only staging + concurrent text edit restores prior null target while keeping the attachment.
        val targetOnlyStore = StatefulReplyDraftBoundary("caption", listOf("document-clean-1" to cleanDoc))
        val targetOnlyStaged =
            requireNotNull(
                targetOnlyStore.engine.stageMediaReply("account", "group", "target-a", "caption", listOf(cleanDoc)),
            )
        targetOnlyStore.simulateConcurrentEdit("newer text")
        targetOnlyStore.engine.rollbackStagedMediaReply("account", targetOnlyStaged)
        assertEquals("newer text", targetOnlyStore.currentContent)
        assertNull(targetOnlyStore.currentReplyTarget)
        assertEquals(listOf("document-clean-1"), targetOnlyStore.currentAttachments.map { it.id })

        // Independent reply target saved concurrently is preserved during rollback.
        val independentStore = StatefulReplyDraftBoundary("caption", listOf("document-clean-1" to cleanDoc))
        val independentStaged =
            requireNotNull(
                independentStore.engine.stageMediaReply(
                    "account",
                    "group",
                    "target-a",
                    "caption",
                    listOf(cleanDoc, cleanDoc),
                ),
            )
        independentStore.simulateConcurrentEdit("newer text", newReplyTarget = "target-c")
        independentStore.engine.rollbackStagedMediaReply("account", independentStaged)
        assertEquals("newer text", independentStore.currentContent)
        assertEquals("target-c", independentStore.currentReplyTarget)
        assertEquals(listOf("document-clean-1"), independentStore.currentAttachments.map { it.id })
    }

    /** Post-acceptance cleanup removes still-matching sent rows, preserves newer edits, and clears empty drafts. */
    @Test
    fun consumeAcceptedReplyDraftAttachmentsRemovesMatchingRowsAndPreservesNewerState() {
        val cleanDoc =
            PendingAttachment(
                "clean-pdf".encodeToByteArray(),
                "application/pdf",
                "clean.pdf",
                nativeDraftAttachmentId = "document-clean-1",
            )
        // Duplicate unscrubbed PDF + concurrent caption edit: both sent rows and carried targetA are removed.
        val (store, staged) = stageCleanReply(cleanDoc, count = 2)
        store.simulateConcurrentEdit("next message")
        val firstOutcome = store.engine.consumeAcceptedReplyDraftAttachments("account", staged)
        assertEquals(ReplyDraftCleanupOutcome.CLEANED, firstOutcome)
        assertTrue(store.hasDraft)
        assertEquals("next message", store.currentContent)
        assertNull(store.currentReplyTarget)
        assertTrue(store.currentAttachments.isEmpty())

        // Replaced body + added row + independent targetC are all preserved while matching duplicate is removed.
        val (editStore, editStaged) = stageCleanReply(cleanDoc, count = 2)
        val extra =
            MessageDraftAttachmentFfi(
                "document-extra",
                "extra.txt",
                "text/plain",
                "extra".encodeToByteArray(),
                null,
                null,
                null,
                emptyList(),
            )
        val replaced = "replaced-body".encodeToByteArray()
        val bodies = mapOf("document-clean-1" to replaced)
        editStore.simulateConcurrentEdit("next message", "target-c", bodies, listOf(extra))
        assertEquals(
            ReplyDraftCleanupOutcome.CLEANED,
            editStore.engine.consumeAcceptedReplyDraftAttachments("account", editStaged),
        )
        assertEquals("next message", editStore.currentContent)
        assertEquals("target-c", editStore.currentReplyTarget)
        assertEquals(listOf("document-clean-1", "document-extra"), editStore.currentAttachments.map { it.id })
        assertTrue(replaced.contentEquals(editStore.currentAttachments[0].plaintext))

        // Blank text + all rows matching + carried target clears the draft completely; second call is a no-op.
        val (emptyStore, emptyStaged) = stageCleanReply(cleanDoc, count = 1)
        emptyStore.simulateConcurrentEdit("   ")
        assertEquals(
            ReplyDraftCleanupOutcome.CLEANED,
            emptyStore.engine.consumeAcceptedReplyDraftAttachments("account", emptyStaged),
        )
        assertFalse("now-empty draft must be cleared", emptyStore.hasDraft)
        assertEquals(
            ReplyDraftCleanupOutcome.NOTHING_TO_CLEAN,
            emptyStore.engine.consumeAcceptedReplyDraftAttachments("account", emptyStaged),
        )
    }

    /** Creates a stateful draft boundary holding [doc] and stages [count] picks of it onto target-a. */
    private fun stageCleanReply(
        doc: PendingAttachment,
        count: Int,
    ): Pair<StatefulReplyDraftBoundary, MediaReplyDraft> {
        val store = StatefulReplyDraftBoundary("caption", listOf(requireNotNull(doc.nativeDraftAttachmentId) to doc))
        val staged =
            requireNotNull(
                store.engine.stageMediaReply("account", "group", "target-a", "caption", List(count) { doc }),
            )
        return store to staged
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
        var hasDraft: Boolean = true
            private set
        var currentContent: String = initialContent
            private set
        var currentReplyTarget: String? = null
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

        /** Simulates another writer saving newer text while preserving the current staged attachment rows. */
        fun simulateConcurrentTextEdit(newContent: String) = simulateConcurrentEdit(newContent)

        /** Simulates a concurrent text, reply-target, or attachment edit moving [currentRevision]. */
        fun simulateConcurrentEdit(
            newContent: String,
            newReplyTarget: String? = currentReplyTarget,
            replaceBodies: Map<String, ByteArray> = emptyMap(),
            appendAttachments: List<MessageDraftAttachmentFfi> = emptyList(),
        ) {
            hasDraft = true
            currentContent = newContent
            currentReplyTarget = newReplyTarget
            currentAttachments =
                currentAttachments.map { item ->
                    val replacement = replaceBodies[item.id]
                    if (replacement != null) item.copy(plaintext = replacement.copyOf()) else item
                } + appendAttachments.map { it.copy(plaintext = it.plaintext.copyOf()) }
            currentRevision = newRevision()
        }

        /** Builds the current descriptor-only snapshot matching [currentAttachments]. */
        private fun snapshot(): SelectedMessageDraftFfi =
            SelectedMessageDraftFfi(
                currentRevision,
                if (!hasDraft) {
                    null
                } else {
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
                    )
                },
            )

        val engine: dev.ipf.marmotkit.MarmotInterface =
            object : dev.ipf.marmotkit.MarmotInterface by nativeBoundary(handler = { method, _ -> error(method) }) {
                override fun selectedMessageDraft(
                    accountRef: String,
                    groupIdHex: String,
                ): SelectedMessageDraftFfi = snapshot()

                override fun messageDraftAttachmentIfRevision(
                    accountRef: String,
                    revision: MessageDraftRevisionFfi,
                    attachmentId: String,
                ): ByteArray? {
                    if (revision !== currentRevision) {
                        throw dev.ipf.marmotkit.MarmotKitException
                            .MessageDraftRevisionConflict()
                    }
                    return currentAttachments.singleOrNull { it.id == attachmentId }?.plaintext?.copyOf()
                }

                override fun saveMessageDraftIfRevision(
                    accountRef: String,
                    revision: MessageDraftRevisionFfi,
                    content: String,
                    replyToMessageIdHex: String?,
                    mediaAttachments: List<MessageDraftAttachmentFfi>,
                ): SelectedMessageDraftFfi {
                    if (revision !== currentRevision) {
                        throw dev.ipf.marmotkit.MarmotKitException
                            .MessageDraftRevisionConflict()
                    }
                    currentContent = content
                    currentReplyTarget = replyToMessageIdHex
                    currentAttachments = mediaAttachments.map { it.copy(plaintext = it.plaintext.copyOf()) }
                    currentRevision = newRevision()
                    return snapshot()
                }

                override fun saveMessageDraftInputsIfRevision(
                    accountRef: String,
                    revision: MessageDraftRevisionFfi,
                    content: String,
                    replyToMessageIdHex: String?,
                    mediaAttachments: List<MessageDraftAttachmentInputFfi>,
                ): SelectedMessageDraftFfi {
                    if (revision !== currentRevision) {
                        throw dev.ipf.marmotkit.MarmotKitException
                            .MessageDraftRevisionConflict()
                    }
                    val existingById = currentAttachments.associateBy { it.id }
                    currentContent = content
                    currentReplyTarget = replyToMessageIdHex
                    currentAttachments =
                        mediaAttachments.mapNotNull { input ->
                            when (input) {
                                is MessageDraftAttachmentInputFfi.Inline ->
                                    input.attachment.copy(plaintext = input.attachment.plaintext.copyOf())
                                is MessageDraftAttachmentInputFfi.Retained ->
                                    requireNotNull(existingById[input.id]) { "Missing retained id ${input.id}" }
                                is MessageDraftAttachmentInputFfi.Removed -> null
                            }
                        }
                    currentRevision = newRevision()
                    return snapshot()
                }

                override fun clearMessageDraftIfRevision(
                    accountRef: String,
                    revision: MessageDraftRevisionFfi,
                ): SelectedMessageDraftFfi {
                    if (revision !== currentRevision) {
                        throw dev.ipf.marmotkit.MarmotKitException
                            .MessageDraftRevisionConflict()
                    }
                    hasDraft = false
                    currentContent = ""
                    currentReplyTarget = null
                    currentAttachments = emptyList()
                    currentRevision = newRevision()
                    return snapshot()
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
