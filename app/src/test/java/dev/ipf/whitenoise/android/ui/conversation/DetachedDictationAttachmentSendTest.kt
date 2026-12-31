package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.net.Uri
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest
import dev.ipf.whitenoise.android.media.pdf.pdfFixture
import dev.ipf.whitenoise.android.state.ATTACHMENT_CHUNK_MAX_ITEMS
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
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
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.agentMessageTargetPreferences
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.collectionLifecycleController
import dev.ipf.whitenoise.android.state.finishMediaFixture
import dev.ipf.whitenoise.android.state.nativeBoundary
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.withLock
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A dictation that finishes after its chat closed is sent with the attachments the chat's saved draft holds, or not
 * at all (#6524). Every case goes through the app's dictation send with no composer shown.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DetachedDictationAttachmentSendTest {
    /** A second visit can replace a stored photo while MDK resolves the recipient, before the shelf opens. */
    @Test
    fun visitDuringAgentLookupRefusesTheChangedPhotoSend() {
        val resolving = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val native =
            nativeBoundary { method, args ->
                when (method) {
                    "chatListRow" ->
                        StateRecords.chatListRow(
                            groupIdHex = args[1] as String,
                            groupName = "Agent group",
                            conversationKind = ChatConversationKindFfi.GROUP,
                        )
                    "groupMembers" -> {
                        resolving.complete(Unit)
                        check(release.await(10, TimeUnit.SECONDS))
                        listOf(AppGroupMemberRecordFfi("bc".repeat(32), null, false))
                    }
                    "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                    else -> error("Unexpected call $method")
                }
            }
        earlyPhotoConversation(runtime = AppMarmotRuntime("test", native)) { fixture ->
            fixture.leaveWith(this, photos = 1)
            val app = fixture.state
            val account = fixture.account
            app.runtimeMirrors.blocks.install(BlockListSnapshotFfi(1uL, emptyList()), account)
            app.agentMessageTargetPreferences.updateTarget(account, fixture.group, "ac".repeat(32))
            val send = fixture.dictate(this)
            try {
                awaitUntil("address lookup") { resolving.isCompleted }
                app.detachedStagedSends.noteComposerShown(account, fixture.group)
            } finally {
                release.countDown()
            }
            assertFalse(send.await())
            assertFalse(fixture.hasPublished)
            assertFalse("handover" in fixture.events)
            assertEquals(1, fixture.draftRows.size)
        }
    }

    /** One saved photo leaves once, in the message that carries the typed and the dictated text. */
    @Test
    fun aClosedChatSendsItsDictationWithTheSavedPhoto() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 1)
            fixture.state.setDraft(fixture.account, fixture.group, TextFieldValue("typed"))

            val sent = fixture.dictate(this, typed = "typed").await()
            awaitUntil("the photo published") { fixture.events.any { it.startsWith("publish ") } }

            assertTrue("the dictation was handed over", sent)
            val sends = listOf("handover", "pending", "upload ${PICKED_WIDTH}x30", "publish typed spoken")
            assertEquals(sends, fixture.events)
        }

    /** Several saved photos leave as one collection whose first message carries the dictated text. */
    @Test
    fun severalSavedPhotosLeaveOnceWithTheDictation() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 3)

            val sent = fixture.dictate(this).await()
            awaitUntil("the photos published") { fixture.hasPublished }

            assertTrue("the dictation was handed over", sent)
            val upload = "upload " + List(3) { "${PICKED_WIDTH + it}x30" }.joinToString()
            assertEquals(listOf("handover", "pending", upload, "publish spoken"), fixture.events)
        }

    /** A composer that closed over a pick its draft never stored sends nothing and keeps the stored photo. */
    @Test
    fun aChatLeftWithAnUnstoredPickRefusesAndKeepsItsDraft() =
        earlyPhotoConversation { fixture ->
            val composer = fixture.preparedComposer(this, photos = 1)
            val drops = ComposerImageDropImport(backgroundScope, { "" }, { uri, _ -> uri }, {})
            val closed = composer.shownToDetachedSends(drops) { composer }
            val late = PendingMediaSlot("late", fixture.picker.add("late"))
            composer.pendingMediaSlots = composer.pendingMediaSlots + late
            closed()
            composer.mediaDraftState.dispose()
            fixture.installClosedChat()
            val saved = fixture.draftRows.map { it.id }

            assertFalse("nothing was handed over", fixture.dictate(this).await())

            assertEquals(listOf("rejected"), fixture.events)
            assertEquals("the stored photo is still in the draft", saved, fixture.draftRows.map { it.id })
            assertEquals(0, fixture.controller.timeline.size)
        }

    /** A shared-in photo that left the draft with its composer makes the dictation refuse, as nothing stands for it. */
    @Test
    fun aChatWhoseSharedPhotoWasReleasedOnLeavingRefuses() =
        earlyPhotoConversation { fixture ->
            val composer = fixture.preparedComposer(this, photos = 1)
            val shared = RestoredConversationAttachments(composer.pendingMediaSlots, emptyList())
            fixture.state.noteSharesLeavingShelf(fixture.account, fixture.group, shared, keptIn = null)
            composer.mediaDraftState.dispose()
            fixture.installClosedChat()

            assertFalse("nothing was handed over", fixture.dictate(this).await())

            assertEquals(listOf("rejected"), fixture.events)
        }

    /** A shared-in PDF the person set to keep its metadata makes the dictation refuse, as the draft forgot that. */
    @Test
    fun aSharedPdfKeptWithItsMetadataRefuses() =
        earlyPhotoConversation { fixture ->
            val composer = fixture.preparedComposer(this, photos = 1)
            val draft = composer.mediaDraftState
            val pdf = Uri.parse("content://shared/kept.pdf")
            draft.recordPreparedDocument(pdf, draft.preparedPhotos.values.single())
            val shared = RestoredConversationAttachments(emptyList(), listOf(pdf))
            fixture.state.noteSharesLeavingShelf(fixture.account, fixture.group, shared, draft) { it == pdf }
            draft.dispose()
            fixture.installClosedChat()

            assertFalse("nothing was handed over", fixture.dictate(this).await())

            assertEquals(listOf("rejected"), fixture.events)
        }

    /** A composer that opened and closed over an unstored pick while the send was prepared makes it refuse. */
    @Test
    fun aChatLeftWithAnUnstoredPickWhileTheSendIsPreparedRefuses() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 1)
            val sends = fixture.state.detachedStagedSends
            fixture.installClosedChat { sends.noteLeftUnstored(fixture.account, fixture.group) }

            assertFalse("nothing was handed over", fixture.dictate(this).await())

            assertEquals(listOf("rejected"), fixture.events)
            assertEquals(1, fixture.draftRows.size)
        }

    /**
     * Several saved attachments leave together or not at all. When one cannot be prepared for sending, here a clip
     * whose metadata cannot be removed, the collection would skip it and publish the words with the rest.
     */
    @Test
    fun aSavedAttachmentThatCannotBeSentKeepsTheOthersFromLeaving() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 2)
            val saved = requireNotNull(fixture.draft.current)
            val clip = saved.mediaAttachments.last().copy(mediaType = "video/mp4", fileName = "clip.mp4")
            fixture.draft.current = saved.copy(mediaAttachments = saved.mediaAttachments.dropLast(1) + clip)

            assertFalse("nothing was handed over", fixture.dictate(this).await())

            assertEquals(listOf("rejected"), fixture.events)
            assertEquals(2, fixture.draftRows.size)
        }

    /** A shared-in photo that stays stored when its composer closes leaves with the dictation. */
    @Test
    fun aSharedPhotoKeptInTheDraftLeavesWithTheDictation() =
        earlyPhotoConversation { fixture ->
            val composer = fixture.preparedComposer(this, photos = 1)
            val shared = RestoredConversationAttachments(composer.pendingMediaSlots, emptyList())
            fixture.state.noteSharesLeavingShelf(fixture.account, fixture.group, shared, composer.mediaDraftState)
            composer.mediaDraftState.dispose()
            fixture.installClosedChat()

            assertTrue("the dictation was handed over", fixture.dictate(this).await())
            awaitUntil("the photo published") { fixture.hasPublished }

            assertEquals(1, fixture.events.count { it.startsWith("upload ") })
        }

    /** While the detached send owns the saved photo, and after it, a composer that opens is offered nothing to send. */
    @Test
    fun comingBackDuringTheSendOffersNothingTwice() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 1)
            val saved = fixture.draftRows.map { it.id }.toSet()
            var ownedAtHandover = emptySet<String>()
            val sending =
                fixture.uploads.withLock {
                    val owned = { fixture.state.collectionOwnedDraftIds(fixture.account, fixture.group) }
                    val dictation = fixture.dictate(this) { ownedAtHandover = owned() }
                    awaitUntil("the message pending") { "pending" in fixture.events }
                    val reopened = fixture.composerWith(emptyList())
                    reopened.restoreFromDraft(fixture)
                    assertTrue("the composer shows no sent photo", reopened.pendingMediaSlots.isEmpty())
                    dictation
                }
            val sent = sending.await()
            awaitUntil("the photo published") { fixture.hasPublished }

            assertTrue(sent)
            assertEquals("a composer opened before the handover is not offered the photo", saved, ownedAtHandover)
            assertEquals(1, fixture.events.count { it.startsWith("upload ") })
            assertEquals(1, fixture.events.count { it.startsWith("publish ") })
        }

    /** A composer of the chat that is shown before the send starts keeps the send, so nothing leaves from behind it. */
    @Test
    fun aChatOpenedWhileTheSendIsPreparedKeepsEverything() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 1)
            fixture.installClosedChat { fixture.state.attachConversationController(fixture.controller) }

            assertFalse("nothing was handed over", fixture.dictate(this).await())

            assertEquals(listOf("rejected"), fixture.events)
            assertEquals(1, fixture.draftRows.size)
            val reopened = fixture.composerWith(emptyList())
            reopened.restoreFromDraft(fixture)
            assertEquals("the photo is back in the composer", 1, reopened.pendingMediaSlots.size)
            fixture.state.detachConversationController(fixture.controller)
        }

    /** An account switch while the send is prepared ends it, and the first account keeps its saved photo. */
    @Test
    fun anAccountSwitchWhileTheSendIsPreparedSendsNothing() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 1)
            fixture.installClosedChat { fixture.activateAccount("other") }

            assertFalse("nothing was handed over", fixture.dictate(this).await())

            assertEquals(listOf("rejected"), fixture.events)
            assertEquals(1, fixture.draftRows.size)
        }

    /** A composer that was shown and closed again while the send was prepared may have changed the draft. */
    @Test
    fun aChatOpenedAndLeftAgainWhileTheSendIsPreparedRefuses() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 2)
            val sends = fixture.state.detachedStagedSends
            fixture.installClosedChat { sends.noteComposerShown(fixture.account, fixture.group) }

            assertFalse("nothing was handed over", fixture.dictate(this).await())

            assertEquals(listOf("rejected"), fixture.events)
            assertEquals(2, fixture.draftRows.size)
        }

    /** A composer shown while the empty draft is read may hold a pick not stored yet, so the words do not go alone. */
    @Test
    fun aChatOpenedWhileItsEmptyDraftIsReadKeepsTheWords() =
        earlyPhotoConversation { fixture ->
            fixture.installClosedChat()
            val sends = fixture.state.detachedStagedSends
            var shown = false
            fixture.draft.beforeRead = {
                if (!shown) sends.noteComposerShown(fixture.account, fixture.group)
                shown = true
            }

            val outcome = sends.send(fixture.state, fixture.dictation())

            assertTrue("the draft was read", shown)
            assertEquals(DetachedStagedSendOutcome.REFUSED, outcome)
            assertEquals(emptyList<String>(), fixture.events)
        }

    /** A chat whose agent target changed after the dictation was addressed sends nothing and keeps its photo. */
    @Test
    fun anAgentTargetChangedWhileTheSendIsPreparedSendsNothing() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 1)
            var sameTarget = true
            fixture.installClosedChat { sameTarget = false }

            val outcome = fixture.state.detachedStagedSends.send(fixture.state, fixture.dictation()) { sameTarget }

            assertEquals(DetachedStagedSendOutcome.REFUSED, outcome)
            assertEquals("nothing was handed over", emptyList<String>(), fixture.events)
            assertEquals(1, fixture.draftRows.size)
        }

    /** A composer shown and closed while the send is dispatched refuses it at the claim, the send's last step. */
    @Test
    fun aChatOpenedAndLeftAgainAsTheSendIsAdmittedRefuses() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 2)
            val sends = fixture.state.detachedStagedSends
            var asked = 0
            val visitedAtDispatch = {
                if (asked++ == 0) sends.noteComposerShown(fixture.account, fixture.group)
                true
            }

            val outcome = sends.send(fixture.state, fixture.dictation(), targetIsCurrent = visitedAtDispatch)

            assertTrue("the send reached its dispatch", asked > 0)
            assertEquals(DetachedStagedSendOutcome.REFUSED, outcome)
            assertEquals("nothing was handed over", emptyList<String>(), fixture.events)
            assertEquals(2, fixture.draftRows.size)
            assertNull("the collection is gone", fixture.operation)
        }

    /** Photos that need a second message are not sent, as the words would be out before the second is prepared. */
    @Test
    fun photosThatNeedASecondMessageRefuseAndStayInTheDraft() =
        earlyPhotoConversation { fixture ->
            val photos = ATTACHMENT_CHUNK_MAX_ITEMS + 1
            fixture.leaveWith(this, photos)

            assertFalse("nothing was handed over", fixture.dictate(this).await())

            assertEquals(listOf("rejected"), fixture.events)
            assertEquals(photos, fixture.draftRows.size)
            assertNull("the collection is gone", fixture.operation)
        }

    /**
     * An account switch after the collection is journaled and before its first pending message drops the collection.
     * Its words were only in memory, so they go back into the draft beside the photos.
     */
    @Test
    fun anAccountSwitchAfterTheCollectionIsJournaledGivesTheWordsBack() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 3)

            val sent = fixture.dictate(this, atHandover = { fixture.activateAccount("other") }).await()
            awaitUntil("the words back in the draft") { fixture.draftText == "spoken" }

            assertTrue("the collection took the dictation", sent)
            assertEquals(listOf("handover", "pending"), fixture.events)
            assertEquals("the photos are still in the draft", 3, fixture.draftRows.size)
            assertNull("the collection is gone", fixture.operation)
            assertTrue("the person is told", fixture.saidNotSent)
        }

    /**
     * A collection whose own preparation loses a file, after the check before the send passed, is dropped whole:
     * nothing is published, and the words go back into the draft beside both photos.
     */
    @Test
    fun aFileLostInTheCollectionsOwnPreparationSendsNothing() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 2)
            var dropped: Boolean? = null

            val sent = fixture.dictate(this, whenPending = fixture.losingAFile(this) { dropped = it }).await()
            awaitUntil("the words back in the draft") { fixture.draftText == "spoken" }

            assertEquals("the collection was dropped", true, dropped)
            assertTrue("the collection took the dictation", sent)
            assertEquals(listOf("handover", "pending"), fixture.events)
            assertEquals("both photos are still in the draft", 2, fixture.draftRows.size)
            assertNull("the collection is gone", fixture.operation)
        }

    /** A collection that prepares every file publishes them, and its accepted words stay out of the draft. */
    @Test
    fun aSentCollectionLeavesNoWordsInTheDraft() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 2)

            assertTrue("the collection took the dictation", fixture.dictate(this).await())
            awaitUntil("the words accepted") { fixture.hasPublished && !fixture.followsACollection }

            val upload = "upload " + List(2) { "${PICKED_WIDTH + it}x30" }.joinToString()
            assertEquals(listOf("handover", "pending", upload, "publish spoken"), fixture.events)
            assertEquals("", fixture.draftText)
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

    /** A replacement joining after a PDF reply queues must receive neither the file nor the words. */
    @Test
    fun queuedPdfReplyCannotFollowTheReplacement() = upgradePdfReply(duringUpload = false)

    /** A replacement joining mid-transfer must stop admission and recover the original transcript. */
    @Test
    fun uploadingPdfReplyCannotFollowTheReplacement() = upgradePdfReply(duringUpload = true)

    private fun upgradePdfReply(duringUpload: Boolean) =
        closedDocumentChat("ghostscript") { boundary, state ->
            val successor = group().copy(groupIdHex = "ba".repeat(16))
            val reads = state.detachedChatReads
            val upgrade = {
                state.detachedStagedSends.reads = DetachedChatReads(reads.sender, { _, _ -> successor }, reads.reply)
            }
            if (duringUpload) boundary.onUploadStarted = upgrade
            val events = mutableListOf<String>()
            val request = documentDictation(state, events, TARGET).translated("translation")
            val queued =
                request.copy(onPendingShown = {
                    request.onPendingShown()
                    if (!duringUpload) upgrade()
                })
            state.sendDictationTranscriptIfOriginUnchanged(queued)
            joinMutations(state)
            assertTrue("reply was queued", "pending" in events)
            assertNull(boundary.admittedCaption)
            assertNull(boundary.admittedReplyTarget)
            assertEquals(if (duringUpload) 1 else 0, boundary.uploadAttempts)
            assertEquals(listOf(SHARED_DOC_ID), boundary.currentDraft?.mediaAttachments?.map { it.id })
            assertEquals("", boundary.currentDraft?.content)
            val notices = state.attachmentCollections.retiredDictations
            val notice = notices.words.value.single()
            assertEquals(successor.groupIdHex, notice.group)
            assertEquals("spoken", notice.text)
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

    /** Fills this composer's shelf from the saved draft, as opening its chat does. */
    private suspend fun ConversationStagedAttachments.restoreFromDraft(fixture: EarlyPhotoFixture) {
        mediaDraftState.restoreComposerAttachments(
            fixture.controller,
            mediaSlotsState,
            documentUrisState,
            documentDraftIdsState,
            importedShareFiles,
        )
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
                        val closed = replyController(state)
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
