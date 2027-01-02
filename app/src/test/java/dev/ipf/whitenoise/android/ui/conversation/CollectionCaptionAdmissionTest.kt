package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.whitenoise.android.core.agent.prependAgentMention
import dev.ipf.whitenoise.android.media.captureSharedPlaintextWrite
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.media.editor.NoOpEditorStringStore
import dev.ipf.whitenoise.android.media.editor.stagedPhotoAttachmentId
import dev.ipf.whitenoise.android.state.AttachmentCollectionJournal
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.NoOpDraftPersistence
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.captureDraftForSend
import dev.ipf.whitenoise.android.state.collectionResumeInProgress
import dev.ipf.whitenoise.android.state.encodeCollectionOperation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Exercise production admission and reopen in a separate registry sharing only the saved draft and journal. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CollectionCaptionAdmissionTest {
    /** A Markdown heading must keep the original agent and separator, without repeating an explicit mention. */
    @Test fun agentAddressSurvivesProcessRestartAndPublishesExactlyOnce() =
        earlyPhotoConversation { fixture ->
            val restored = fixture.restart(RAW, withRow = false)
            val recovered = requireNotNull(recoverSavedCollectionCaption(fixture.state, restored)?.liveCaption)
            assertEquals(RAW, recovered.draftText)
            assertEquals(ADDRESSED, recovered.text)
            assertNull(recoverSavedCollectionCaption(fixture.state, restored.copy(followUpAgentMentions = emptyList())))
            fixture.sender.resumeCollection(restored.id)
            awaitUntil("addressed collection finished") { fixture.operation == null }
            assertEquals(listOf("publish $ADDRESSED"), fixture.events.filter { it.startsWith("publish ") })
        }

    /** An explicit address already in the draft does not gain another prefix when the original early row goes. */
    @Test fun droppingAnEarlyPhotoRowDoesNotInvalidateAnUnchangedDraft() =
        earlyPhotoConversation { fixture ->
            val restored = fixture.restart(ADDRESSED, withRow = true)
            assertTrue(fixture.draftRows.isEmpty())
            assertEquals(2L, fixture.draft.current?.updatedAtMs)
            fixture.sender.resumeCollection(restored.id)
            awaitUntil("collection finished after early-row removal") { fixture.operation == null }
            assertEquals(listOf("publish $ADDRESSED"), fixture.events.filter { it.startsWith("publish ") })
        }

    /** Neither an edit at the same millisecond nor a replacement draft with identical prose may be borrowed. */
    @Test fun laterEditsStillBlockResumeAfterRemovingAnEarlyPhotoRow() =
        earlyPhotoConversation { fixture ->
            val restored = fixture.restart(RAW, withRow = true)
            val original = requireNotNull(fixture.draft.current)
            val live = requireNotNull(recoverSavedCollectionCaption(fixture.state, restored)).liveCaption
            assertEquals(ADDRESSED, live?.text)
            fixture.draft.current = original.copy(updatedAtMs = original.updatedAtMs + 1)
            assertNull(recoverSavedCollectionCaption(fixture.state, restored))
            fixture.draft.current = original.copy(createdAtMs = original.createdAtMs + 1)
            assertNull(recoverSavedCollectionCaption(fixture.state, restored))
            val replacement = original.copy(content = "New private message")
            fixture.draft.current = replacement
            fixture.sender.resumeCollection(restored.id)
            awaitUntil("edited caption released Resume") { !collectionResumeInProgress(restored.id) }
            assertTrue(fixture.operation?.paused == true)
            assertTrue(fixture.events.isEmpty())
            assertEquals(replacement, fixture.draft.current)
        }

    /** A previously dispatched native write can surface between the caption read and the journal write. */
    @Test fun latePhotoCommitStillLetsTheOriginalAddressedCaptionResume() =
        earlyPhotoConversation { fixture ->
            val restored = fixture.restart(RAW, withRow = false, lateRow = true)
            assertTrue(fixture.draftRows.isEmpty())
            assertEquals(3L, fixture.draft.current?.updatedAtMs)
            fixture.sender.resumeCollection(restored.id)
            awaitUntil("the late photo resumed") { fixture.operation == null }
            assertEquals(listOf("publish $ADDRESSED"), fixture.events.filter { it.startsWith("publish ") })
        }

    /** A cleanup digest is usable only for the observed row and cannot authorize a subsequent edit. */
    @Test fun latePhotoCommitDoesNotAuthorizeALaterEdit() =
        earlyPhotoConversation { fixture ->
            val restored = fixture.restart(RAW, withRow = false, lateRow = true)
            val saved = requireNotNull(fixture.draft.current)
            assertEquals(ADDRESSED, recoverSavedCollectionCaption(fixture.state, restored)?.liveCaption?.text)
            fixture.draft.current = saved.copy(updatedAtMs = saved.updatedAtMs + 1)
            assertNull(recoverSavedCollectionCaption(fixture.state, restored))
            fixture.draft.current = saved.copy(content = "Different words")
            assertNull(recoverSavedCollectionCaption(fixture.state, restored))
        }

    /** An unexplained revision is still an edit even if no words changed and an early pick was pending. */
    @Test fun noEarlyRowMeansNoTimestampException() =
        earlyPhotoConversation { fixture ->
            val restored = fixture.restart(RAW, withRow = false)
            val saved = requireNotNull(fixture.draft.current)
            fixture.draft.current = saved.copy(updatedAtMs = saved.updatedAtMs + 1)
            assertNull(recoverSavedCollectionCaption(fixture.state, restored))
        }

    /** The target alone needs no native text save and never gains ownership of the next conversation draft. */
    @Test fun anAddressOnlyPhotoResumesWithoutBorrowingOrClearingNewText() =
        earlyPhotoConversation { fixture ->
            val restored = fixture.restart("", withRow = false)
            assertNull(fixture.draft.current)
            val recovered = requireNotNull(recoverSavedCollectionCaption(fixture.state, restored)?.liveCaption)
            assertEquals("@$AGENT", recovered.text)
            assertNull(recovered.draftClear)
            val changed = restored.copy(followUpAgentMentions = listOf("npub1other"))
            assertNull(recoverSavedCollectionCaption(fixture.state, changed))
            val later = fixture.draft.save(fixture.account, fixture.group, "Private later draft", null, emptyList())
            fixture.sender.resumeCollection(restored.id)
            awaitUntil("address-only send finished") { fixture.operation == null }
            assertEquals(listOf("publish @$AGENT"), fixture.events.filter { it.startsWith("publish ") })
            assertEquals(later, fixture.draft.current)
        }

    /** Starts a fresh admission, then uses the same reconciliation that runs when the conversation reopens. */
    private suspend fun EarlyPhotoFixture.restart(
        raw: String,
        withRow: Boolean,
        lateRow: Boolean = false,
    ): AttachmentCollectionOperation {
        val slots = listOf(photo(0), photo(1))
        val rows = if (withRow) listOf(earlyRow(slots.first().id)) else emptyList()
        if (raw.isNotBlank()) draft.save(account, group, raw, null, rows)
        val initial =
            WhiteNoiseAppState(
                context = state.appContext,
                draftStore = DraftStore(NoOpDraftPersistence),
                accountIdHexResolver = { null },
                accounts = state.accounts,
                activeAccountRef = account,
                messageDraftRepository =
                    MessageDraftRepository(draft, EditorSessionStore(NoOpEditorStringStore), Dispatchers.IO),
            )
        try {
            val clear = initial.captureDraftForSend(account, group)
            val commits = Mutex()
            val admission =
                StagedSendAdmission(
                    draftCaption = raw,
                    tappedDraft = clear,
                    photoCommitMutex = commits,
                    canQueue = {
                        assertTrue("the shelf cannot start another commit before handover", commits.isLocked)
                        if (lateRow && draftRows.isEmpty()) {
                            draft.save(account, group, raw, null, listOf(earlyRow(slots.first().id)))
                        }
                        true
                    },
                )
            val request =
                CollectionSendRequest(
                    slots,
                    emptyList(),
                    if (raw == ADDRESSED) raw else prependAgentMention(raw, AGENT),
                    draftClear = clear,
                    unpreparedPhotos = slots.associate { it.id to "image/png" },
                    sendAdmission = admission,
                    followUpAgentMentions = listOf(AGENT),
                )
            admit(initial, request)
            assertFalse(commits.isLocked)
            assertTrue(initial.earlySendOwnsPhoto(account, group, slots.first().id))
        } finally {
            initial.mutationsScope.cancel()
            initial.profileScope.cancel()
        }
        val persisted = AttachmentCollectionJournal(state.appContext.noBackupFilesDir).read(account, group).single()
        assertNull(persisted.liveCaption)
        assertFalse(encodeCollectionOperation(persisted, withUris = true).decodeToString().contains("Private launch"))
        state.reconcileDraftSends(account, controller)
        return requireNotNull(operation).also {
            assertTrue(it.paused)
            assertNull(it.liveCaption)
            assertEquals(persisted.id, it.id)
        }
    }

    /** The actual handover journals the captured route, held copies, outgoing agent addresses and caption proof. */
    private suspend fun EarlyPhotoFixture.admit(
        app: WhiteNoiseAppState,
        request: CollectionSendRequest,
    ) {
        val context = app.appContext
        val registry = app.attachmentCollections
        val reservation = registry.admissions.begin(account, group)
        try {
            val plan = planCollectionOperation(context, account, group, request, registry.now())
            val deadline = SharedReadDeadline(sender.providerReadTimeoutMs)
            val held = holdEarlyPhotos(context, plan, request, captureSharedPlaintextWrite(account), deadline)
            val result = app.admitCollectionOperation(request, held, app.mediaUploadSessionEpoch(), reservation)
            assertEquals(CollectionAdmissionResult.ADMITTED, result)
        } finally {
            registry.admissions.release(reservation)
        }
    }

    /** This pick won the race to store its native row before the early-send admission. */
    private fun EarlyPhotoFixture.earlyRow(slot: String) =
        MessageDraftAttachmentFfi(
            id = stagedPhotoAttachmentId(account, group, slot),
            fileName = "pick.png",
            mediaType = "image/png",
            plaintext = byteArrayOf(1),
            dim = null,
            thumbhash = null,
            durationSeconds = null,
            waveformSamples = emptyList(),
        )

    private companion object {
        const val RAW = "# Private launch\nSecond line"
        const val AGENT = "npub1original"
        const val ADDRESSED = "@$AGENT\n\n$RAW"
    }
}
