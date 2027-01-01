package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SelectedMessageDraftAttachmentFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.whitenoise.android.ui.conversation.EarlyPhotoFixture
import dev.ipf.whitenoise.android.ui.conversation.awaitUntil
import dev.ipf.whitenoise.android.ui.conversation.draftText
import dev.ipf.whitenoise.android.ui.conversation.earlyPhotoConversation
import dev.ipf.whitenoise.android.ui.conversation.preparedComposer
import dev.ipf.whitenoise.android.ui.conversation.restoreCollectionOperations
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Exercises native ownership and the journal across a translated caption's failed send and Retry. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MountedCaptionAdmissionTest {
    /** The engine accepted the token, then lost both the result and the confirming read. */
    @Test
    fun uncertainAcceptanceOnlyRetriesTheOriginalToken() {
        var admitted = false
        var offline = true
        val probes = mutableListOf<String>()
        val engine =
            nativeBoundary { method, args ->
                check(method == "localSendStatus")
                probes += args.last() as String
                if (!admitted) return@nativeBoundary null
                check(!offline)
                LocalSendStatusFfi.EngineOwned("ab".repeat(32))
            }
        earlyPhotoConversation(runtime = AppMarmotRuntime("test", engine)) { fixture ->
            val row = fixture.installRow()
            row.admissionDispatched = true
            val failure =
                runCatching {
                    engine.admitPreparedSelection(fixture.account, fixture.group, row, TOKEN) {
                        admitted = true
                        throw MarmotKitException.TransportClosed()
                    }
                }.exceptionOrNull()
            assertTrue(admitted && failure?.suppressed?.size == 1)
            val recovery = requireNotNull(row.prepareForRetry(fixture.controller, TOKEN, requireNotNull(failure)))
            awaitUntil("recovery status check") { recovery.isCompleted }
            assertEquals(listOf(TOKEN, TOKEN, TOKEN), probes)
            assertEquals("", fixture.draftText)
            offline = false
            val recovered =
                engine.admitPreparedSelection(fixture.account, fixture.group, row, TOKEN) {
                    error("Retry must not publish twice")
                }
            assertEquals(listOf("ab".repeat(32)), recovered.messageIds)
            assertEquals(listOf(TOKEN, TOKEN, TOKEN, TOKEN), probes)
        }
    }

    /** A successful lookup proving no admission lets the failed row return the original words. */
    @Test
    fun confirmedMissRestoresOriginal() =
        earlyPhotoConversation { fixture ->
            val row = fixture.installRow()
            val engine =
                nativeBoundary { method, _ ->
                    check(method == "localSendStatus")
                    null
                }
            row.admissionDispatched = true
            val failure =
                runCatching {
                    engine.admitPreparedSelection(fixture.account, fixture.group, row, TOKEN) {
                        throw MarmotKitException.TransportClosed()
                    }
                }.exceptionOrNull()
            row.prepareForRetry(fixture.controller, TOKEN, requireNotNull(failure))
            awaitUntil("confirmed miss") { fixture.draftText == ORIGINAL }
        }

    /** An attachment removal between capture and write must not consume the one restoration. */
    @Test
    fun attachmentRemovalBeforeWriteRecapturesDraft() =
        earlyPhotoConversation { fixture ->
            fixture.preparedComposer(this, 1)
            val row = fixture.installRow()
            val captured = requireNotNull(fixture.controller.tappedDraft())
            val file = fixture.draftRows.single()
            fixture.state.messageDraftRepository.removeAttachment(fixture.account, fixture.group, file.id)
            val afterRemoval = fixture.state.composerDraftGeneration(fixture.account, fixture.group)
            assertTrue(afterRemoval > captured.generation.value)
            val token = requireNotNull(row.dictatedCaption?.restoreDraft(fixture.state, captured))
            assertTrue(token.generation.value > afterRemoval)
            assertEquals(ORIGINAL, fixture.draftText)
            assertTrue(fixture.draftRows.isEmpty())
        }

    /** A later file save advances the general revision without taking the returned text from Retry. */
    @Test
    fun attachmentOnlySaveKeepsTextOwnership() =
        earlyPhotoConversation { fixture ->
            fixture.preparedComposer(this, 1)
            val row = fixture.installRow()
            val token = requireNotNull(row.dictatedCaption?.restoreDraft(fixture.state))
            assertEquals(ORIGINAL, fixture.draftText)
            val file = fixture.draftRows.single()
            fixture.state.messageDraftRepository.removeAttachment(fixture.account, fixture.group, file.id)
            assertTrue(fixture.state.composerDraftGeneration(fixture.account, fixture.group) > token.generation.value)
            fixture.controller.bindRestoredCaption(TOKEN, row, token)
            fixture.controller.completeDurableAcceptance(TOKEN)
            assertEquals("", fixture.draftText)
        }

    /** A process stop after Retry acceptance leaves cleanup to the on-disk record. */
    @Test
    fun restartClearsOnlyOriginalSave() = reopenAfterRetry(edit = false)

    /** An identical text saved later is still a different draft. */
    @Test
    fun restartPreservesLaterSave() = reopenAfterRetry(edit = true)

    /** A provider URI has no native file ID, but its restored text still belongs to Retry. */
    @Test
    fun providerRestartClearsOriginal() = reopenAfterRetry(edit = false, provider = true)

    /** A later identical text save after sending a provider document is a new draft. */
    @Test
    fun providerRestartPreservesLaterSave() = reopenAfterRetry(edit = true, provider = true)

    /** Restore only the pre-admission journal record into a new app over the same native draft. */
    private fun reopenAfterRetry(
        edit: Boolean,
        provider: Boolean = false,
    ) {
        val file =
            SelectedMessageDraftAttachmentFfi("file", "a.bin", MIME, 3uL, null, null, null, emptyList(), true)
        val files = if (provider) emptyList() else listOf(file)
        val draft = SelectedMessageDraftContentFfi("group", ORIGINAL, null, files, 1L, 1L)
        val engine = DraftUploadEngine(draft)
        val runtime = AppMarmotRuntime("test", engine.marmot)
        earlyPhotoConversation(runtime = runtime) { fixture ->
            val row = fixture.installRow(provider)
            row.prepareForRetry(fixture.controller, TOKEN, IllegalStateException())
            awaitUntil("caption recovery") { fixture.draftText == ORIGINAL }
            val journal = AttachmentCollectionJournal(fixture.state.appContext.noBackupFilesDir)
            var captured: AttachmentCollectionOperation? = null
            engine.onAdmission = { captured = journal.read(fixture.account, fixture.group).single() }
            engine.refuseDraftCleanup = true
            fixture.controller.admitRetainedMedia(fixture.account, emptyList(), row, TOKEN)
            assertEquals(TRANSLATED, engine.admittedCaption)
            awaitAttachmentCollectionJournal()
            assertEquals(TOKEN, captured?.sentCaption?.clientToken)
            assertTrue(journal.write(requireNotNull(captured)))
        }
        engine.refuseDraftCleanup = false
        if (edit) engine.saveText(ORIGINAL)
        earlyPhotoConversation(runtime = runtime) { fixture ->
            fixture.state.restoreCollectionOperations(fixture.account, fixture.group, readable = { false })
            awaitAttachmentCollectionJournal()
            if (edit) {
                assertEquals(draft.copy(mediaAttachments = emptyList()), engine.current)
            } else {
                assertNull(engine.current)
            }
        }
    }

    /** Install the retained row with the same account, reservation and cleanup callback as a mounted send. */
    private fun EarlyPhotoFixture.installRow(provider: Boolean = false): RetainedMediaUpload {
        val stored = if (provider) null else DraftStoredFile("file", 3L)
        val body = if (provider) byteArrayOf(1, 2, 3) else byteArrayOf()
        val pick = PendingAttachment(body, MIME, "a.bin", draftFile = stored)
        val row = RetainedMediaUpload(listOf(pick), TRANSLATED)
        row.draftHandling = RetainedDraftHandling.COMPOSER_SELECTION
        row.draftSendClearToken = controller.tappedDraft()
        val reserved = state.composerDraftGeneration(account, group)
        row.dictatedCaption = MountedDictatedCaption(account, group, reserved, ORIGINAL)
        controller.retainedMediaUploads.put(TOKEN, row)
        controller.durableAcceptanceCallbacks[TOKEN] = {}
        return row
    }

    private companion object {
        const val MIME = "application/octet-stream"
        const val TOKEN = "retry-token"
        const val ORIGINAL = "spoken"
        const val TRANSLATED = "traduit"
    }
}
