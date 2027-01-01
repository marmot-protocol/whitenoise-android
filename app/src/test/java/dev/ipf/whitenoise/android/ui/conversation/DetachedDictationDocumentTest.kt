package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest
import dev.ipf.whitenoise.android.media.pdf.pdfFixture
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ACCOUNT_REF
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.group
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.GROUP_ID
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.SHARED_DOC_ID
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.joinMutations
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.replyAppState
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.replyController
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.replyRecord
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.ReplyDraftAdmissionBoundary
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.cancelOptimisticSendResult
import dev.ipf.whitenoise.android.state.collectionLifecycleController
import dev.ipf.whitenoise.android.state.finishMediaFixture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Closed-chat PDF sends through the real attachment queue and a revision-aware native boundary. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DetachedDictationDocumentTest {
    /** After the shelf checks, the final native draft read may already return a migrated reply. */
    @Test
    fun preparingPdfReplyRecoversBeforeHandingOver() {
        val successor = "ba".repeat(16)
        closedDocumentChat("ghostscript", onPrepare = { it.moveDraftTo(successor) }) { boundary, state ->
            val events = mutableListOf<String>()
            val request = documentDictation(state, events, TARGET).translated("translation")
            assertFalse(state.sendDictationTranscriptIfOriginUnchanged(request))
            joinMutations(state)
            assertTrue(events.isEmpty())
            assertEquals(0, boundary.uploadAttempts)
            assertNull(boundary.admittedCaption)
            assertEquals(listOf(SHARED_DOC_ID), boundary.currentDraft?.mediaAttachments?.map { it.id })
            assertEquals("", boundary.currentDraft?.content)
            assertNull(boundary.currentDraft?.replyToMessageIdHex)
            val notices = state.attachmentCollections.retiredDictations
            val notice = notices.words.value.single()
            assertEquals(successor, notice.group)
            assertEquals("spoken", notice.text)
        }
    }

    /** A saved PDF leaves once in the message that carries the dictated text. */
    @Test
    fun aSavedDocumentLeavesWithTheDictation() =
        closedDocumentChat("ghostscript") { _, state ->
            val events = mutableListOf<String>()
            state.detachedStagedSends.reads =
                DetachedChatReads(
                    sender = { _, _ ->
                        val closed =
                            collectionLifecycleController(
                                state,
                                upload = { events += "upload ${it.attachments.single().fileName}" },
                                publish = { events += "publish $it" },
                            )
                        closed.retryMembers()
                        ConversationMediaSender(state, closed, state.appContext) {}
                    },
                    group = { _, _ -> group() },
                    reply = { _, _, _ -> null },
                )
            val sent = async { state.sendDictationTranscriptIfOriginUnchanged(documentDictation(state, events, null)) }
            assertTrue("the dictation was handed over", sent.await())
            joinMutations(state)
            assertEquals(listOf("handover", "pending", "upload notes.pdf", "publish spoken"), events)
        }

    /**
     * A saved PDF leaves once with a dictated reply, which quotes the message the reply was started on. The reply is
     * admitted against the draft the dictation left: the document, and no text.
     */
    @Test
    fun aSavedDocumentLeavesWithADictatedReply() =
        closedDocumentChat("ghostscript") { boundary, state ->
            val events = mutableListOf<String>()
            val request = documentDictation(state, events, TARGET)
            val sent = async { state.sendDictationTranscriptIfOriginUnchanged(request) }
            joinMutations(state)

            assertTrue("the dictation was handed over", sent.await())
            assertEquals(listOf("handover", "pending"), events)
            assertEquals("spoken", boundary.admittedCaption)
            assertEquals(TARGET, boundary.admittedReplyTarget)
            assertEquals(listOf("notes.pdf"), boundary.uploadedFileNames)
            assertNull("the sent document left the draft", boundary.currentDraft)
        }

    /** A retired predecessor can refuse the reply before MDK knows which chat will replace it. */
    @Test
    fun retirementDuringPdfAdmissionReturnsTheWordsOnceWhenTheReplacementJoins() =
        closedDocumentChat("ghostscript") { boundary, state ->
            val reads = state.detachedChatReads
            val retired = group().copy(reinitialized = true)
            val successor = group().copy(groupIdHex = "ba".repeat(16))
            boundary.onAdmitReply = {
                state.detachedStagedSends.reads = DetachedChatReads(reads.sender, { _, _ -> retired }, reads.reply)
                throw MarmotKitException.GroupDisbanding(GROUP_ID)
            }
            val events = mutableListOf<String>()
            val request = documentDictation(state, events, TARGET).translated("translation")
            state.sendDictationTranscriptIfOriginUnchanged(request)
            joinMutations(state)
            assertTrue("reply was queued", "pending" in events)
            assertEquals(1, boundary.uploadAttempts)
            assertNull(boundary.admittedCaption)
            val notices = state.attachmentCollections.retiredDictations
            val original = notices.words.value.single()
            assertEquals(GROUP_ID, original.group)
            assertFalse("the chat ended with the same PDF", original.attachmentsChanged)
            boundary.moveDraftTo(successor.groupIdHex)
            state.detachedStagedSends.reads = DetachedChatReads(reads.sender, { _, _ -> successor }, reads.reply)
            state.followRetiredDictation(original)
            val notice = notices.words.value.single()
            assertEquals(successor.groupIdHex, notice.group)
            assertEquals("spoken", notice.text)
            assertEquals(listOf(SHARED_DOC_ID), boundary.currentDraft?.mediaAttachments?.map { it.id })
            assertEquals("", boundary.currentDraft?.content)
            assertNull(boundary.currentDraft?.replyToMessageIdHex)
        }

    /** A failed read must not make the translated pending row the only surviving copy of the words. */
    @Test
    fun failedReadFollowsLaterRetirementWithoutRetry() =
        closedDocumentChat("ghostscript") { boundary, state ->
            val reads = state.detachedChatReads
            val successor = group().copy(groupIdHex = "ba".repeat(16))
            boundary.onAdmitReply = {
                state.detachedStagedSends.reads = DetachedChatReads(reads.sender, { _, _ -> null }, reads.reply)
                throw MarmotKitException.GroupDisbanding(GROUP_ID)
            }
            val request = documentDictation(state, mutableListOf(), TARGET).translated("translation")
            state.sendDictationTranscriptIfOriginUnchanged(request)
            joinMutations(state)
            val notices = state.attachmentCollections.retiredDictations
            assertTrue(notices.words.value.isEmpty())
            val refusal = notices.refused.value.single()
            val retired = group().copy(reinitialized = true)
            state.detachedStagedSends.reads = DetachedChatReads(reads.sender, { _, _ -> retired }, reads.reply)
            state.checkRefusedReply(refusal)
            val original = notices.words.value.single()
            assertFalse(original.attachmentsChanged)
            boundary.moveDraftTo(successor.groupIdHex)
            state.detachedStagedSends.reads = DetachedChatReads(reads.sender, { _, _ -> successor }, reads.reply)
            state.followRetiredDictation(original)
            state.checkRefusedReply(refusal)
            val notice = notices.words.value.single()
            assertEquals(successor.groupIdHex, notice.group)
            assertEquals("spoken", notice.text)
            assertEquals(1, boundary.uploadAttempts)
            assertNull(boundary.admittedCaption)
            assertEquals(listOf(SHARED_DOC_ID), boundary.currentDraft?.mediaAttachments?.map { it.id })
        }

    /** A stale upload needs a fresh transfer, but opening just the successor still returns the words. */
    @Test
    fun staleEpochThenUpgrade() {
        upgradeAfterRefusal(MarmotKitException.MediaReferenceStaleEpoch(sourceEpoch = 3uL, currentEpoch = 4uL))
    }

    /** An unsettled epoch leaves the same draft and transcript as a stale one after retirement. */
    @Test
    fun unsettledEpochThenUpgrade() {
        upgradeAfterRefusal(MarmotKitException.MediaReferenceEpochUnsettled(sourceEpoch = 3uL))
    }

    private fun upgradeAfterRefusal(failure: MarmotKitException) =
        closedDocumentChat("ghostscript") { boundary, state ->
            val prior = "already typed"
            val request = prefilledRequest(state, boundary, prior).translated("translation")
            boundary.onAdmitReply = { throw failure }
            state.sendDictationTranscriptIfOriginUnchanged(request)
            joinMutations(state)
            val notices = state.attachmentCollections.retiredDictations
            assertEquals(1, boundary.uploadAttempts)
            assertNull(boundary.admittedCaption)
            assertEquals("", boundary.currentDraft?.content)
            assertTrue(notices.words.value.isEmpty())
            val refusal = notices.refused.value.single()
            val successor = group().copy(groupIdHex = "ba".repeat(16))
            boundary.moveDraftTo(successor.groupIdHex)
            val reads = state.detachedChatReads
            state.detachedStagedSends.reads = DetachedChatReads(reads.sender, { _, _ -> successor }, reads.reply)
            state.checkRefusedReply(refusal)
            val notice = notices.words.value.single()
            assertEquals(successor.groupIdHex, notice.group)
            assertEquals("$prior\nspoken", notice.text)
            notices.discard(notice)
            state.checkRefusedReply(refusal)
            joinMutations(state)
            assertTrue(notices.words.value.isEmpty())
            assertTrue(notices.refused.value.isEmpty())
            assertEquals(successor.groupIdHex, boundary.currentDraft?.groupIdHex)
            assertEquals(prior, boundary.currentDraft?.content)
            assertEquals(listOf(SHARED_DOC_ID), boundary.currentDraft?.mediaAttachments?.map { it.id })
            assertNull(boundary.admittedCaption)
        }

    /** Clearing the reserved text is real. Discard removes the notice, never the existing text or PDF. */
    @Test
    fun discardingTheWordsLeavesTheReservedDraftAndPdf() = reservedDraftAfterRetirement(migrate = false)

    /** The successor joins before the first successful group read and inherits the reserved PDF. */
    @Test
    fun migratedPdfRegainsOnlyTheOriginalDraft() = reservedDraftAfterRetirement(migrate = true)

    /** MDK resolves a joined replacement inside admission, after the original text has been reserved. */
    @Test
    fun conflictKeepsTheMigratedDraft() = reservedDraftAfterRetirement(migrate = true, atAdmission = true)

    /** When the first lookup fails, only MDK's carried draft can regain its text before the chat is known. */
    @Test
    fun conflictBeforeLookup() = reservedDraftAfterRetirement(migrate = true, atAdmission = true, unavailable = true)

    /** A concurrent edit to the same file shelf takes precedence over returning the reserved text. */
    @Test
    fun newerSuccessorDraftWins() = reservedDraftAfterRetirement(migrate = true, edit = "newer")

    /** The newest edit owns the draft even when the empty text has not reached native storage. */
    @Test
    fun queuedClearWinsOverTheReservedPrefix() = reservedDraftAfterRetirement(migrate = true, edit = "")

    /** A failed save keeps its text in the writer, and recovery cannot replace the user's clear. */
    @Test
    fun failedClearWinsOverTheReservedPrefix() = reservedDraftAfterRetirement(migrate = true, edit = "", fail = true)

    /** Reserve the actual prefilled text before the detached reply reaches MDK. */
    private suspend fun prefilledRequest(
        state: WhiteNoiseAppState,
        boundary: ReplyDraftAdmissionBoundary,
        prior: String,
        events: MutableList<String> = mutableListOf(),
    ): ConversationDictationSendRequest {
        val bridge = state.composerDraftExpansionBridge
        state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue(prior))
        bridge.flushText(ACCOUNT_REF, GROUP_ID)
        assertEquals(prior, boundary.currentDraft?.content)
        val original = documentDictation(state, events, TARGET)
        return original.copy(
            expectedDraftText = prior,
            payload = "$prior\nspoken",
            reserveDispatch = {
                val revision = original.expectedDraftRevision
                bridge.setDraftIfCurrent(ACCOUNT_REF, GROUP_ID, revision, TextFieldValue())
            },
        )
    }

    private fun reservedDraftAfterRetirement(
        migrate: Boolean,
        edit: String? = null,
        fail: Boolean = false,
        atAdmission: Boolean = false,
        unavailable: Boolean = false,
    ) = closedDocumentChat("ghostscript") { boundary, state ->
        val reads = state.detachedChatReads
        val retired = group().copy(reinitialized = true).takeUnless { migrate }
        val prior = "typed before speaking"
        val request = prefilledRequest(state, boundary, prior)
        val expectedGroup = if (migrate) "ba".repeat(16) else GROUP_ID
        val successor = group().copy(groupIdHex = expectedGroup)
        val joined = DetachedChatReads(reads.sender, { _, _ -> successor }, reads.reply)
        val initial = DetachedChatReads(reads.sender, { _, _ -> retired }, reads.reply)
        boundary.onAdmitReply = {
            assertEquals("", boundary.currentDraft?.content)
            state.detachedStagedSends.reads = initial
            if (atAdmission) {
                boundary.moveDraftTo(expectedGroup)
                if (!unavailable) state.detachedStagedSends.reads = joined
                throw MarmotKitException.MessageDraftRevisionConflict()
            }
            throw MarmotKitException.GroupDisbanding(GROUP_ID)
        }
        state.sendDictationTranscriptIfOriginUnchanged(request.translated("translation"))
        joinMutations(state)
        val notices = state.attachmentCollections.retiredDictations
        if (unavailable) {
            state.detachedStagedSends.reads = joined
            state.followRetiredDictation(notices.words.value.single())
        }
        if (migrate && !atAdmission) {
            boundary.moveDraftTo(expectedGroup)
            if (edit == "") {
                clearSuccessor(state, boundary, expectedGroup, fail)
            } else {
                edit?.let { boundary.saveConcurrentEdit(it) }
            }
            state.detachedStagedSends.reads = joined
            state.checkRefusedReply(notices.refused.value.single())
            joinMutations(state)
        }
        val notice = notices.words.value.single()
        assertEquals(expectedGroup, notice.group)
        assertFalse(notice.attachmentsChanged)
        assertEquals("$prior\nspoken", notice.text)
        notices.discard(notice)
        state.composerDraftExpansionBridge.flushText(ACCOUNT_REF, expectedGroup)
        assertTrue(notices.words.value.isEmpty())
        assertEquals(expectedGroup, boundary.currentDraft?.groupIdHex)
        assertEquals(edit ?: prior, boundary.currentDraft?.content)
        if (edit == "") assertTrue(state.draftStore.get(ACCOUNT_REF, expectedGroup).isNullOrEmpty())
        assertEquals(listOf(SHARED_DOC_ID), boundary.currentDraft?.mediaAttachments?.map { it.id })
        assertNull(boundary.admittedCaption)
    }

    /** Fail only the clear's draft read. Recovery gets a healthy store and must respect the unsaved edit. */
    private suspend fun clearSuccessor(
        state: WhiteNoiseAppState,
        boundary: ReplyDraftAdmissionBoundary,
        group: String,
        fail: Boolean,
    ) {
        state.setDraft(ACCOUNT_REF, group, TextFieldValue("new"))
        state.setDraft(ACCOUNT_REF, group, TextFieldValue())
        if (fail) {
            boundary.onSelectedDraftRead = { error("cannot read the draft for this clear") }
            try {
                state.composerDraftExpansionBridge.flushText(ACCOUNT_REF, group)
            } finally {
                boundary.onSelectedDraftRead = null
            }
            val writer = state.draftWriter
            val stamp = writer.generation(ACCOUNT_REF, group)
            assertFalse(writer.runHydrationIfCurrent(ACCOUNT_REF, group, stamp) {})
            assertTrue(writer.isCurrent(ACCOUNT_REF, group, stamp))
        }
    }

    /** A replacement joining after a PDF reply queues must receive neither the file nor the words. */
    @Test
    fun queuedPdfReplyCannotFollowTheReplacement() = upgradePdfReply(duringUpload = false)

    /** A replacement joining mid-transfer must stop admission and recover the original transcript. */
    @Test
    fun uploadingPdfReplyCannotFollowTheReplacement() = upgradePdfReply(duringUpload = true)

    /** A failed transfer check leaves Retry available, then the replacement alone can reclaim the words. */
    @Test
    fun replacementAfterMissingTransferRead() = upgradePdfReply(duringUpload = false, firstReadMissing = true)

    /** Transfer errors can skip the final destination check even after a replacement has joined. */
    @Test
    fun failedUploadAfterReplacement() = upgradePdfReply(duringUpload = true, failedUpload = true)

    /** Retirement while the first read is suspended cannot bring a cancelled dictation back. */
    @Test
    fun cancelledReplyStaysDiscardedAfterLookup() =
        closedDocumentChat("ghostscript") { boundary, state ->
            val reads = state.detachedChatReads
            val sender = checkNotNull(reads.sender(ACCOUNT_REF, GROUP_ID))
            val controller = sender.controller
            val registry = state.attachmentCollections
            val request = prefilledRequest(state, boundary, "typed")
            var cancelled = false
            val afterCancel =
                DetachedChatReads(
                    sender = reads.sender,
                    group = { _, _ ->
                        val row = controller.optimisticMessages.values.single()
                        cancelled = controller.cancelOptimisticSendResult(row.record).isSuccess
                        registry.invalidateConversation(ACCOUNT_REF, GROUP_ID, retired = true)
                        null
                    },
                    reply = reads.reply,
                )
            state.detachedStagedSends.reads = DetachedChatReads({ _, _ -> sender }, reads.group, reads.reply)
            state.sendDictationTranscriptIfOriginUnchanged(
                request.copy(onPendingShown = { state.detachedStagedSends.reads = afterCancel }),
            )
            joinMutations(state)
            assertTrue(cancelled)
            val notices = registry.retiredDictations
            assertTrue(notices.words.value.isEmpty())
            assertTrue(notices.refused.value.isEmpty())
            assertEquals(0, boundary.uploadAttempts)
            assertNull(boundary.admittedCaption)
        }

    private fun upgradePdfReply(
        duringUpload: Boolean,
        failedUpload: Boolean = false,
        firstReadMissing: Boolean = false,
    ) = closedDocumentChat("ghostscript") { boundary, state ->
        val successor = group().copy(groupIdHex = "ba".repeat(16))
        val reads = state.detachedChatReads
        val upgrade = {
            boundary.moveDraftTo(successor.groupIdHex)
            state.detachedStagedSends.reads = DetachedChatReads(reads.sender, { _, _ -> successor }, reads.reply)
        }
        if (duringUpload) boundary.onUploadStarted = upgrade
        if (failedUpload) boundary.failNextUploads = 1
        val events = mutableListOf<String>()
        val prior = "already typed"
        val request = prefilledRequest(state, boundary, prior, events).translated("translation")
        val queued =
            request.copy(onPendingShown = {
                request.onPendingShown()
                if (firstReadMissing) {
                    state.detachedStagedSends.reads = DetachedChatReads(reads.sender, { _, _ -> null }, reads.reply)
                } else if (!duringUpload) {
                    upgrade()
                }
            })
        state.sendDictationTranscriptIfOriginUnchanged(queued)
        joinMutations(state)
        assertTrue("reply was queued", "pending" in events)
        assertNull(boundary.admittedCaption)
        assertNull(boundary.admittedReplyTarget)
        val notices = state.attachmentCollections.retiredDictations
        if (firstReadMissing || failedUpload) {
            assertTrue(notices.words.value.isEmpty())
            val refusal = notices.refused.value.single()
            if (firstReadMissing) upgrade()
            state.checkRefusedReply(refusal)
            state.checkRefusedReply(refusal)
            joinMutations(state)
        }
        val notice = notices.words.value.single()
        assertEquals(successor.groupIdHex, notice.group)
        assertEquals("$prior\nspoken", notice.text)
        notices.discard(notice)
        assertTrue(notices.words.value.isEmpty())
        assertEquals(if (duringUpload) 1 else 0, boundary.uploadAttempts)
        assertNull(boundary.admittedCaption)
        assertEquals(listOf(SHARED_DOC_ID), boundary.currentDraft?.mediaAttachments?.map { it.id })
        assertEquals(prior, boundary.currentDraft?.content)
        assertNull(boundary.currentDraft?.replyToMessageIdHex)
        assertEquals(successor.groupIdHex, boundary.currentDraft?.groupIdHex)
    }

    /** A saved PDF whose metadata cannot be removed needs an answer nobody can give here, so nothing is sent. */
    @Test
    fun aSavedDocumentThatNeedsAnAnswerRefusesAndStaysInTheDraft() =
        closedDocumentChat("signed") { boundary, state ->
            val events = mutableListOf<String>()
            val sent = async { state.sendDictationTranscriptIfOriginUnchanged(documentDictation(state, events, null)) }
            joinMutations(state)

            assertFalse("nothing was handed over", sent.await())
            assertEquals(listOf("rejected"), events)
            assertEquals(0, boundary.uploadAttempts)
            assertEquals(listOf(SHARED_DOC_ID), boundary.currentDraft?.mediaAttachments?.map { it.id })
        }

    /** A dictation of "spoken" for the document fixture's chat, answering [reply] when one is given. */
    private fun documentDictation(
        state: WhiteNoiseAppState,
        events: MutableList<String>,
        reply: String?,
    ) = ConversationDictationSendRequest(
        accountRef = ACCOUNT_REF,
        groupIdHex = GROUP_ID,
        expectedDraftRevision = state.composerDraftGeneration(ACCOUNT_REF, GROUP_ID),
        expectedDraftText = "",
        payload = "spoken",
        replyToMessageIdHex = reply,
        beginDispatch = {
            events += "handover"
            true
        },
        onDispatchRejectedBeforeTransport = { events += "rejected" },
        onPendingShown = { events += "pending" },
    )

    /**
     * Runs [block] on a chat with no composer shown whose saved draft holds the PDF fixture [pdf] and no text, over a
     * native boundary that keeps the draft, uploads and reply admissions.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun closedDocumentChat(
        pdf: String,
        onPrepare: (ReplyDraftAdmissionBoundary) -> Unit = {},
        block: suspend TestScope.(ReplyDraftAdmissionBoundary, WhiteNoiseAppState) -> Unit,
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val boundary = ReplyDraftAdmissionBoundary(expectedTarget = TARGET)
        val state = replyAppState(context, dispatcher, boundary)
        try {
            val document = PendingAttachment(pdfFixture(pdf), "application/pdf", "notes.pdf")
            boundary.installDraft("", listOf(SHARED_DOC_ID to document))
            state.detachedStagedSends.reads =
                DetachedChatReads(
                    sender = { _, _ ->
                        val closed = replyController(state) { onPrepare(boundary) }
                        closed.retryMembers()
                        ConversationMediaSender(state, closed, context) {}
                    },
                    group = { _, _ -> group() },
                    reply = { _, _, id -> replyRecord(id) },
                )
            block(boundary, state)
        } finally {
            finishMediaFixture(state = state)
            Dispatchers.resetMain()
        }
    }

    private companion object {
        val TARGET = "e6".repeat(32)
    }
}
