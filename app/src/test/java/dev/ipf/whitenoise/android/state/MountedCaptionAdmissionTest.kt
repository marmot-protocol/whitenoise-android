package dev.ipf.whitenoise.android.state

import android.app.KeyguardManager
import android.hardware.biometrics.BiometricManager
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SelectedMessageDraftAttachmentFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest
import dev.ipf.whitenoise.android.ui.conversation.EarlyPhotoFixture
import dev.ipf.whitenoise.android.ui.conversation.awaitUntil
import dev.ipf.whitenoise.android.ui.conversation.draftText
import dev.ipf.whitenoise.android.ui.conversation.earlyPhotoConversation
import dev.ipf.whitenoise.android.ui.conversation.preparedComposer
import dev.ipf.whitenoise.android.ui.conversation.restoreCollectionOperations
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager
import org.robolectric.shadows.ShadowKeyguardManager
import androidx.biometric.BiometricManager as AndroidxBiometricManager

/** Exercises native ownership and the journal across a translated caption's failed send and Retry. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MountedCaptionAdmissionTest {
    /** The foreground editor resumes after confirmed credential removal, while notifications stay blocked. */
    @Test
    @Config(shadows = [ScriptedBiometricManagerShadow::class])
    fun unavailableCredentialAdmitsOnlyTheForegroundEditor() =
        earlyPhotoConversation { fixture ->
            fixture.state.setAppInForeground(true)
            enableLock(fixture)
            val lock = fixture.state.appLock
            val recovery = fixture.failRow()
            testScheduler.runCurrent()
            assertTrue(recovery.isActive)
            assertEquals("", fixture.draftText)
            val keyguard = fixture.state.appContext.getSystemService(KeyguardManager::class.java)
            Shadow.extract<ShadowKeyguardManager>(keyguard).setIsDeviceSecure(false)
            try {
                ScriptedBiometricManagerShadow.overrideStatus = AndroidxBiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED
                lock.refreshCredentialAvailability()
                awaitUntil("credential removal") { !lock.credentialAvailable && lock.foregroundWorkAllowed }
                assertTrue(!lock.notificationActionsAllowed)
                awaitUntil("foreground recovery") { recovery.isCompleted }
                assertEquals(ORIGINAL, fixture.draftText)
            } finally {
                ScriptedBiometricManagerShadow.overrideStatus = null
            }
        }

    /** Returning within grace admits the editor without another unlock or pending credential decision. */
    @Test
    fun foregroundEvaluationWakesRecovery() = checkAdmissionWakeup(foreground = true)

    /** A background credential check can grant grace while the row is already waiting. */
    @Test
    fun verifiedBackgroundGraceWakesRecovery() = checkAdmissionWakeup(foreground = false)

    /** Authentication ended while away. Only the later lifecycle decision may wake this failed row. */
    private fun checkAdmissionWakeup(foreground: Boolean) =
        earlyPhotoConversation { fixture ->
            enableLock(fixture)
            val lock = fixture.state.appLock
            lock.updateDelay(AppLockDelay.OneMinute)
            lock.sessions.clear()
            lock.markUnlockSucceeded(dismissRetainedVisibleConversation = false)
            assertTrue(!fixture.state.appInForeground && !lock.notificationActionsAllowed)
            val recovery = fixture.failRow()
            testScheduler.runCurrent()
            assertTrue(recovery.isActive)
            assertEquals("", fixture.draftText)
            if (foreground) {
                fixture.state.setAppInForeground(true)
                assertTrue(lock.foregroundWorkAllowed)
            } else {
                lock.onAppBackgrounded()
                lock.activeProbeJob.get()?.join()
                assertTrue(lock.notificationActionsAllowed && !lock.foregroundWorkAllowed)
            }
            awaitUntil("admission wakes recovery") { recovery.isCompleted }
            assertEquals(ORIGINAL, fixture.draftText)
        }

    /** Start the prompt with a known credential, before choosing how admission will settle. */
    private fun TestScope.enableLock(fixture: EarlyPhotoFixture) {
        val manager = fixture.state.appContext.getSystemService(BiometricManager::class.java)
        Shadow.extract<ShadowBiometricManager>(manager).setCanAuthenticate(true)
        fixture.state.appLock.updateRequired(true)
        awaitUntil("lock shown") { fixture.state.appLock.screenVisible }
    }

    /** Fail before admission and expose completion so the test can distinguish waiting from lost words. */
    private fun EarlyPhotoFixture.failRow(): Job {
        val row = installRow()
        return requireNotNull(row.prepareForRetry(controller, TOKEN, IllegalStateException()))
    }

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

    /** Finishing an older text send must leave the empty caption's recovery available. */
    @Test
    fun earlierTextAcceptanceKeepsCaptionFailureRecovery() =
        earlyPhotoConversation { fixture ->
            val state = fixture.state
            state.setDraft(fixture.account, fixture.group, TextFieldValue("Earlier text"))
            val earlier = requireNotNull(state.captureDraftForSend(fixture.account, fixture.group))
            assertTrue(state.composerDraftExpansionBridge.hideForPendingSend(earlier))
            val reservation = state.composerDraftGeneration(fixture.account, fixture.group)
            val waiting = CompletableDeferred<Unit>()
            val allow = CompletableDeferred<Boolean>()
            lateinit var row: RetainedMediaUpload
            var claims = 0
            var restorations = 0
            val request =
                ConversationDictationSendRequest(fixture.account, fixture.group, reservation, "", ORIGINAL)
                    .translated(TRANSLATED)
                    .copy(
                        awaitDispatchAdmission = {
                            waiting.complete(Unit)
                            allow.await()
                        },
                        beginDispatch = {
                            claims++
                            true
                        },
                        onDraftRestored = { restorations++ },
                    )
            val sender =
                StagedAttachmentSender(hasStaged = { true }, isBusy = { false }) { _, handover, onResult ->
                    launch {
                        val accepted = handover.claimAfterAdmission { true }
                        if (accepted) {
                            row = fixture.installRow()
                            row.dictatedCaption = handover.dictatedCaption
                        }
                        onResult(accepted)
                    }
                }
            val send = async { sender.sendDictation(request) }
            waiting.await()
            assertEquals(0, claims)
            allow.complete(true)
            assertTrue(send.await())
            assertEquals(1, claims)
            assertNull(row.draftSendClearToken?.recoveryDraft)
            state.clearDraftAfterSuccessfulSend(earlier, textOnly = true)
            assertTrue(state.composerDraftGeneration(fixture.account, fixture.group) > reservation)

            val recovery = requireNotNull(row.prepareForRetry(fixture.controller, TOKEN, IllegalStateException()))
            awaitUntil("caption recovery completes") { recovery.isCompleted }
            assertEquals(ORIGINAL, fixture.draftText)
            assertEquals(1, restorations)
            assertEquals(TRANSLATED, row.caption)
            assertEquals(
                ORIGINAL,
                row.draftSendClearToken
                    ?.recoveryDraft
                    ?.textFieldValue
                    ?.text,
            )
            fixture.controller.completeDurableAcceptance(TOKEN)
            assertEquals("", fixture.draftText)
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
