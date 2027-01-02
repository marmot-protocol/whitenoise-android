package dev.ipf.whitenoise.android.state

import android.content.Context
import android.hardware.biometrics.BiometricManager
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineRemoveReasonFfi
import dev.ipf.whitenoise.android.audio.ConversationDictationMode
import dev.ipf.whitenoise.android.audio.ConversationDictationTarget
import dev.ipf.whitenoise.android.audio.ConversationDictationTranslationChoice
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.InMemoryMessageDraftGateway
import dev.ipf.whitenoise.android.media.editor.MessageDraftMutationResult
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.translation.TranslationPreferences
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentAnswerDraft
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentAnswerRecipient
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import dev.ipf.whitenoise.android.ui.conversation.detachedStagedSends
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager

/** Verifies detached confirmed-reply dictation sends, retry token probing, and app lifecycle gates. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
internal class DetachedDictationSendLifecycleTest : ComposerExpansionDestructiveLifecycleFixture() {
    /** Dictation bypasses the keyboard, but must still wait for an option to finish addressing the draft. */
    @Test
    fun mountedDictationRefusesSendWhileAnAnswerIsPending() =
        runBlocking {
            val fixture = fixture()
            val appState = fixture.appState
            appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            val request = dictationRequest(appState, "typed")
            appState.retainedConversationStates.agentAnswerWrites(ACCOUNT_REF, GROUP_ID).track {
                assertFalse(appState.sendDictationTranscriptIfOriginUnchanged(request))
            }
            assertEquals(0, fixture.calls.send.get())
            assertEquals("typed", appState.draftFor(ACCOUNT_REF, GROUP_ID))
            assertTrue(appState.sendDictationTranscriptIfOriginUnchanged(request))
            assertEquals(1, fixture.calls.send.get())
        }

    /** A photo finishing during a mention lookup keeps the typed caption and the tapped answer together. */
    @Test
    fun attachmentOnlyChangeKeepsPendingAnswerButHydratedTextRetiresIt() =
        runBlocking {
            val fixture = fixture()
            val app = fixture.appState
            val controller = fixture.conversationController
            val typed = TextFieldValue("A & B")
            app.setDraft(ACCOUNT_REF, GROUP_ID, typed)
            val editor = ComposerTextState(typed, controller.agentAnswerWrites(), controller::captureAnswerDraft)
            val draft =
                AgentAnswerDraft(editor) { value, changed -> app.setDraft(ACCOUNT_REF, GROUP_ID, value, changed) }
            val photo =
                MessageDraftAttachmentFfi("p", "p.jpg", "image/jpeg", byteArrayOf(1), null, null, null, emptyList())
            val attach =
                AgentAnswerRecipient("npub1agent") {
                    val result = app.messageDraftRepository.addAttachment(ACCOUNT_REF, GROUP_ID, photo)
                    assertTrue(result is MessageDraftMutationResult.Success)
                    false
                }
            draft.insert("Yes", attach)
            val addressed = "@npub1agent A & B\nYes"
            assertEquals(addressed, app.draftFor(ACCOUNT_REF, GROUP_ID))
            val hydrate =
                AgentAnswerRecipient("npub1agent") {
                    app.draftStore.set(ACCOUNT_REF, GROUP_ID, TextFieldValue("merged share"))
                    true
                }
            draft.insert("Later", hydrate)
            assertEquals("merged share", app.draftFor(ACCOUNT_REF, GROUP_ID))
            assertEquals(addressed, editor.valueState.value.text)
        }

    /** Leaving the chat after Send on a confirmed reply still sends as that reply via process transport. */
    @Test
    fun detachedConfirmedReplyDictationSendsAsReplyViaProcessTransport() =
        runBlocking {
            val fixture = fixture(attachConversationController = false)
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            var pendingCallbacks = 0
            val request =
                dictationRequest(fixture.appState, "typed").copy(
                    replyToMessageIdHex = CONFIRMED_REPLY_MESSAGE_ID,
                    onPendingShown = { pendingCallbacks += 1 },
                )
            assertTrue(fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))
            assertEquals(1, fixture.calls.send.get())
            assertEquals(listOf(CONFIRMED_REPLY_MESSAGE_ID), fixture.calls.replyTargets)
            assertEquals(1, pendingCallbacks)
            assertTrue(fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID).isNullOrEmpty())
        }

    /** A reply to a message that was deleted meanwhile is refused, and the words stay in the draft. */
    @Test
    fun mountedReplyToADeletedMessageIsNotSent() =
        runBlocking {
            val fixture = fixture()
            val appState = fixture.appState
            val controller = fixture.conversationController
            appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            controller.replyingTo = timelineAppMessage(CONFIRMED_REPLY_MESSAGE_ID)
            val request =
                dictationRequest(appState, "typed").copy(replyToMessageIdHex = CONFIRMED_REPLY_MESSAGE_ID)
            val removal =
                TimelineMessageChangeFfi.Remove(CONFIRMED_REPLY_MESSAGE_ID, TimelineRemoveReasonFfi.entries.first())
            controller.applyTimelineChanges(listOf(removal))

            assertFalse(appState.sendDictationTranscriptIfOriginUnchanged(request))

            assertEquals(0, fixture.calls.send.get())
            assertEquals("typed", appState.draftFor(ACCOUNT_REF, GROUP_ID))
        }

    /**
     * The chat can learn of the deletion after the first check, while a photo is still being prepared or a mention
     * looked up. The second check sees only what the chat still knows then.
     */
    @Test
    fun replyThatTheChatKnowsAsDeletedAtHandoverIsNotSent() {
        for (withPhoto in listOf(true, false)) {
            runBlocking {
                val fixture = fixture()
                val appState = fixture.appState
                val controller = fixture.conversationController
                val change = TimelineRemoveReasonFfi.entries.first()
                val removal = TimelineMessageChangeFfi.Remove(CONFIRMED_REPLY_MESSAGE_ID, change)
                appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
                controller.replyingTo = timelineAppMessage(CONFIRMED_REPLY_MESSAGE_ID)
                var claims = 0
                var rejected = 0
                val request =
                    dictationRequest(appState, "typed").copy(
                        replyToMessageIdHex = CONFIRMED_REPLY_MESSAGE_ID,
                        reserveDispatch = {
                            if (!withPhoto) controller.applyTimelineChanges(listOf(removal))
                            true
                        },
                        beginDispatch = {
                            claims += 1
                            true
                        },
                        onDispatchRejectedBeforeTransport = { rejected += 1 },
                    )
                if (withPhoto) {
                    controller.stagedAttachmentSender =
                        StagedAttachmentSender(hasStaged = { true }, isBusy = { false }) { _, handover, onResult ->
                            controller.applyTimelineChanges(listOf(removal))
                            onResult(handover.claim())
                        }
                }

                assertFalse(appState.sendDictationTranscriptIfOriginUnchanged(request))

                assertEquals("photo=$withPhoto", 0, claims)
                assertEquals(1, rejected)
                assertEquals(0, fixture.calls.send.get())
                assertEquals("typed", appState.draftFor(ACCOUNT_REF, GROUP_ID))
            }
        }
    }

    /**
     * A reply chosen on the user's own message while that was being sent names it by its send token. The message then
     * gets its event ID and is deleted under that ID while a photo is prepared.
     */
    @Test
    fun replyChosenByItsSendTokenIsNotSentAfterThatMessageIsDeleted() {
        val token = "send-token"
        val row = hydratedRecord(CONFIRMED_REPLY_MESSAGE_ID, 10uL, "mine").copy(clientToken = token)
        val removal =
            TimelineMessageChangeFfi.Remove(CONFIRMED_REPLY_MESSAGE_ID, TimelineRemoveReasonFfi.entries.first())
        val deletions =
            mapOf<String, (ConversationController) -> Unit>(
                "row removed" to { it.applyTimelineChanges(listOf(removal)) },
                "row marked" to { it.upsertProjectedRecord(row.copy(deleted = true)) },
            )
        for ((name, delete) in deletions) {
            runBlocking {
                val fixture = fixture()
                val controller = fixture.conversationController
                fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
                controller.upsertProjectedRecord(row)
                controller.publishTimelineFromIndexes()
                controller.replyingTo = timelineAppMessage(token)
                var claimed: Boolean? = null
                controller.stagedAttachmentSender =
                    StagedAttachmentSender(hasStaged = { true }, isBusy = { false }) { _, handover, onResult ->
                        assertEquals(name, token, controller.replyingTo?.messageIdHex)
                        delete(controller)
                        controller.publishTimelineFromIndexes()
                        claimed = handover.claim()
                        onResult(claimed == true)
                    }
                val request = dictationRequest(fixture.appState, "typed").copy(replyToMessageIdHex = token)

                assertFalse(name, fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))

                assertEquals(name, false, claimed)
                assertEquals(0, fixture.calls.send.get())
                assertEquals("typed", fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID))
                assertNull(name, controller.replyingTo)
            }
        }
    }

    /** A chat that opens after Send began can already know that the replied-to message is gone. */
    @Test
    fun replyThatAReopenedChatKnowsAsDeletedIsNotSent() =
        runBlocking {
            val fixture = fixture(attachConversationController = false)
            val appState = fixture.appState
            val controller = fixture.conversationController
            val removal =
                TimelineMessageChangeFfi.Remove(CONFIRMED_REPLY_MESSAGE_ID, TimelineRemoveReasonFfi.entries.first())
            appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            controller.replyingTo = timelineAppMessage(CONFIRMED_REPLY_MESSAGE_ID)
            var rejected = 0
            val request =
                dictationRequest(appState, "typed").copy(
                    replyToMessageIdHex = CONFIRMED_REPLY_MESSAGE_ID,
                    onDispatchRejectedBeforeTransport = { rejected += 1 },
                )
            controller.applyTimelineChanges(listOf(removal))
            fixture.calls.onSelectedDraftRead = { appState.attachConversationController(controller) }

            assertFalse(appState.sendDictationTranscriptIfOriginUnchanged(request))

            assertEquals(0, fixture.calls.send.get())
            assertEquals(1, rejected)
            assertEquals("typed", appState.draftFor(ACCOUNT_REF, GROUP_ID))
        }

    /** The pending bubble consumed the quote before deletion. A later refusal must not put it back. */
    @Test
    fun mountedDictationRefusalAfterRemovalKeepsOnlyTheDraft() =
        runBlocking {
            val fixture = fixture(sendResult = { error("refused") })
            val app = fixture.appState
            val chat = fixture.conversationController
            app.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            chat.replyingTo = timelineAppMessage(CONFIRMED_REPLY_MESSAGE_ID)
            var pending = false
            val request =
                dictationRequest(app, "typed").copy(
                    replyToMessageIdHex = CONFIRMED_REPLY_MESSAGE_ID,
                    onPendingShown = {
                        pending = true
                        chat.noteMessagesGone(setOf(CONFIRMED_REPLY_MESSAGE_ID))
                    },
                )
            assertFalse(app.sendDictationTranscriptIfOriginUnchanged(request))
            assertTrue(pending)
            assertNull(chat.replyingTo)
            assertEquals("typed", app.draftFor(ACCOUNT_REF, GROUP_ID))
        }

    /** The user can send the same text after taking back an upload that never got an event ID. */
    @Test
    fun withdrawingAnUnadmittedUploadReleasesItsReplyOnlyOnSuccess() =
        runBlocking {
            val fixture = fixture()
            val chat = fixture.conversationController
            val pending = timelineAppMessage("upload-token")
            val key = "msg:upload-token"
            chat.optimisticMessages[key] = TimelineMessage(key, pending, MessageStatus.Pending)
            chat.optimisticSendPhases[key] = OptimisticSendPhase.WAITING
            chat.replyingTo = pending
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("retained"))
            assertTrue(chat.cancelOptimisticSendResult(pending, key) { false }.isFailure)
            assertEquals(pending, chat.replyingTo)
            assertTrue(chat.cancelOptimisticSendResult(pending, key).isSuccess)
            assertNull(chat.replyingTo)
            val draft = checkNotNull(fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID))
            assertEquals("retained", draft)
            chat.send(draft)
            assertEquals(1, fixture.calls.send.get())
            assertTrue(fixture.calls.replyTargets.isEmpty())
        }

    /** Preparing a photo updates the attachment list without superseding the edited caption or cursor. */
    @Test
    fun attachmentOnlySaveLetsTheRemovedEditReplaceTheOldCaption() =
        runBlocking {
            val drafts =
                MessageDraftRepository(
                    InMemoryMessageDraftGateway(),
                    EditorSessionStore(LifecycleEditorStrings),
                    kotlinx.coroutines.Dispatchers.Unconfined,
                )
            val fixture = fixture(drafts = drafts)
            val app = fixture.appState
            val chat = fixture.conversationController
            val prior = TextFieldValue("caption")
            val typed = TextFieldValue("revision", TextRange(3))
            app.setDraft(ACCOUNT_REF, GROUP_ID, prior)
            chat.beginMessageEdit(CONFIRMED_REPLY_MESSAGE_ID)
            val editor = ComposerTextState(prior, unsavedEdits = chat.unsavedEdits)
            editor.beginEdit(CONFIRMED_REPLY_MESSAGE_ID, "old")
            editor.updateValueFromUser(typed)
            val photo =
                MessageDraftAttachmentFfi("p", "p.jpg", "image/jpeg", byteArrayOf(1), null, null, null, emptyList())
            val saved = app.messageDraftRepository.addAttachment(ACCOUNT_REF, GROUP_ID, photo)
            assertTrue(saved is MessageDraftMutationResult.Success)
            chat.noteMessagesGone(setOf(CONFIRMED_REPLY_MESSAGE_ID))
            val kept = drafts.draft(ACCOUNT_REF, GROUP_ID).getOrThrow()
            assertEquals("p", kept?.mediaAttachments?.single()?.id)
            assertEquals(typed, editor.currentValue)
            assertEquals(typed, app.draftSnapshotFor(ACCOUNT_REF, GROUP_ID)?.textFieldValue)
        }

    /** A replied-to message that is only outside the loaded part of the chat is not lost. */
    @Test
    fun mountedReplyToAMessageOutsideTheWindowIsSent() =
        runBlocking {
            val fixture = fixture()
            val appState = fixture.appState
            appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            fixture.conversationController.replyingTo = timelineAppMessage(CONFIRMED_REPLY_MESSAGE_ID)
            val request =
                dictationRequest(appState, "typed").copy(replyToMessageIdHex = CONFIRMED_REPLY_MESSAGE_ID)

            assertTrue(appState.sendDictationTranscriptIfOriginUnchanged(request))

            assertEquals(listOf(CONFIRMED_REPLY_MESSAGE_ID), fixture.calls.replyTargets)
        }

    /** Detaching after the dispatch claim still delivers a confirmed reply via process transport. */
    @Test
    fun confirmedReplyDetachAfterDispatchClaimSendsAsReplyViaProcessTransport() =
        runBlocking {
            val fixture = fixture()
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            fixture.conversationController.replyingTo = timelineAppMessage(CONFIRMED_REPLY_MESSAGE_ID)
            val request =
                dictationRequest(fixture.appState, "typed").copy(
                    replyToMessageIdHex = CONFIRMED_REPLY_MESSAGE_ID,
                    reserveDispatch = {
                        fixture.appState.detachConversationController(fixture.conversationController)
                        true
                    },
                )
            assertTrue(fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))
            assertEquals(1, fixture.calls.send.get())
            assertEquals(listOf(CONFIRMED_REPLY_MESSAGE_ID), fixture.calls.replyTargets)
        }

    /** A stored draft targeting a different reply message rejects the detached reply before transport. */
    @Test
    fun detachedConfirmedReplyWithConflictingStoredDraftReplyRejectsBeforeTransport() =
        runBlocking {
            val fixture = fixture(attachConversationController = false)
            fixture.calls.selectedDraft =
                SelectedMessageDraftContentFfi(GROUP_ID, "", OTHER_CONFIRMED_REPLY_MESSAGE_ID, emptyList(), 1L, 1L)
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            var rejected = 0
            val request =
                dictationRequest(fixture.appState, "typed").copy(
                    replyToMessageIdHex = CONFIRMED_REPLY_MESSAGE_ID,
                    onDispatchRejectedBeforeTransport = { rejected += 1 },
                )
            assertFalse(fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))
            assertEquals(1, rejected)
            assertEquals(0, fixture.calls.send.get())
            assertTrue(fixture.calls.replyTargets.isEmpty())
            assertEquals("typed", fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID))
        }

    /** A newer draft written while a detached reply Send is in flight survives conditional draft clearing. */
    @Test
    fun newerDraftDuringDetachedConfirmedReplySendPreservesNewerText() =
        runBlocking {
            lateinit var appState: WhiteNoiseAppState
            val fixture =
                fixture(
                    attachConversationController = false,
                    sendResult = {
                        appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed later"))
                        successfulSendSummary()
                    },
                )
            appState = fixture.appState
            appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            val request =
                dictationRequest(appState, "typed").copy(replyToMessageIdHex = CONFIRMED_REPLY_MESSAGE_ID)
            assertTrue(appState.sendDictationTranscriptIfOriginUnchanged(request))
            assertEquals(1, fixture.calls.send.get())
            assertEquals(listOf(CONFIRMED_REPLY_MESSAGE_ID), fixture.calls.replyTargets)
            assertEquals("typed later", appState.draftFor(ACCOUNT_REF, GROUP_ID))
        }

    /** A detached Send with an unpublishable client-token reply never calls MDK and rejects before transport. */
    @Test
    fun detachedClientTokenReplyRejectsBeforeTransportWithoutSending() =
        runBlocking {
            val fixture = fixture(attachConversationController = false)
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            var rejected = 0
            val request =
                dictationRequest(fixture.appState, "typed").copy(
                    replyToMessageIdHex = REPLY_MESSAGE_ID,
                    onDispatchRejectedBeforeTransport = { rejected += 1 },
                )
            assertFalse(fixture.appState.sendDetachedDictationText(request))
            assertEquals(1, rejected)
            assertEquals(0, fixture.calls.send.get())
            assertEquals(0, fixture.calls.tokenSend.get())
            assertEquals("typed", fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID))
        }

    /** Retrying a detached Send after a transient failure still probes the existing token even if the draft changed. */
    @Test
    fun detachedDictationRetryProbesExistingTokenEvenAfterDraftReplyChanges() =
        runBlocking {
            val fixture = fixture(attachConversationController = false)
            fixture.calls.tokenSendTransportFailures = 1
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            val request = dictationRequest(fixture.appState, "typed")
            var attemptSeen = false
            fixture.calls.onTokenSendAttempt = {
                if (!attemptSeen) {
                    attemptSeen = true
                    fixture.calls.selectedDraft =
                        SelectedMessageDraftContentFfi(
                            GROUP_ID,
                            "",
                            OTHER_CONFIRMED_REPLY_MESSAGE_ID,
                            emptyList(),
                            2L,
                            2L,
                        )
                }
            }
            assertTrue(fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))
            assertEquals(2, fixture.calls.tokenSend.get())
            assertEquals(2, fixture.calls.localSendStatusReads.get())
        }

    /** Releases native retry ownership without sending to a newly selected agent. */
    @Test
    fun detachedDictationRetryDoesNotReadmitAfterTheTargetChanges() =
        runBlocking {
            val fixture = fixture(attachConversationController = false)
            val app = fixture.appState
            fixture.calls.tokenSendTransportFailures = 1
            app.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            val request = dictationRequest(app, "typed")
            fixture.calls.onTokenSendAttempt = {
                app.agentMessageTargetPreferences.updateTarget(ACCOUNT_REF, GROUP_ID, "a0".repeat(32))
            }
            assertFalse(app.sendDetachedDictationText(request))
            assertEquals(1, fixture.calls.tokenSend.get())
            assertEquals(2, fixture.calls.localSendStatusReads.get())
            assertEquals("typed", app.draftFor(ACCOUNT_REF, GROUP_ID))
        }

    /** The picker opens after the empty shelf check, while the final native draft read is outstanding. */
    @Test
    fun unsavedPickBeforeTheFirstTextClaimKeepsTheTranscript() =
        runBlocking {
            val fixture = fixture(attachConversationController = false)
            val app = fixture.appState
            app.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            val reading = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            fixture.calls.onSelectedDraftRead = {
                reading.complete(Unit)
                runBlocking { withTimeout(5_000L) { release.await() } }
            }
            var rejected = false
            val request = dictationRequest(app, "typed").copy(onDispatchRejectedBeforeTransport = { rejected = true })
            val result = async { app.sendDictationTranscriptIfOriginUnchanged(request) }
            try {
                withTimeout(5_000L) { reading.await() }
                app.detachedStagedSends.noteComposerShown(ACCOUNT_REF, GROUP_ID)
                app.detachedStagedSends.noteLeftUnstored(ACCOUNT_REF, GROUP_ID)
            } finally {
                release.complete(Unit)
            }

            assertFalse(result.await())
            assertTrue(rejected)
            assertEquals(0, fixture.calls.tokenSend.get())
            assertEquals("typed", app.draftFor(ACCOUNT_REF, GROUP_ID))
        }

    /** Existing token ownership survives later draft and recipient changes. */
    @Test
    fun detachedDictationRetryRecoversAdmittedSendAfterDraftAndTargetChange() =
        runBlocking {
            val fixture = fixture(attachConversationController = false)
            fixture.calls.tokenSendTransportFailures = 1
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            val request = dictationRequest(fixture.appState, "typed")
            var probeReads = 0
            fixture.calls.onTokenSendAttempt = {
                fixture.appState.detachedStagedSends.noteComposerShown(ACCOUNT_REF, GROUP_ID)
                fixture.appState.agentMessageTargetPreferences.updateTarget(ACCOUNT_REF, GROUP_ID, "a0".repeat(32))
                fixture.calls.selectedDraft =
                    SelectedMessageDraftContentFfi(
                        GROUP_ID,
                        "",
                        OTHER_CONFIRMED_REPLY_MESSAGE_ID,
                        emptyList(),
                        2L,
                        2L,
                    )
            }
            fixture.calls.localSendStatus = {
                probeReads += 1
                // First read (immediate recovery after TransportClosed) sees nothing; attempt 2 probe finds admitted.
                if (probeReads >= 2) LocalSendStatusFfi.Completed(successfulSendSummary()) else null
            }
            assertTrue(fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))
            assertEquals(1, fixture.calls.tokenSend.get())
            assertEquals(2, fixture.calls.localSendStatusReads.get())
        }

    /** Detached translation enforces privacy notice, unlocked state, runtime generation, and signed-in account. */
    @Test
    fun detachedDictationTranslationEnforcesNoticeRuntimeAndAccountGates() {
        val fixture = fixture(attachConversationController = false)
        val appState = fixture.appState
        val target =
            ConversationDictationTarget(
                accountRef = ACCOUNT_REF,
                groupIdHex = GROUP_ID,
                capturedDraft = TextFieldValue(""),
                capturedDraftRevision = 0L,
                mode = ConversationDictationMode.InApp,
            )
        val context = ApplicationProvider.getApplicationContext<Context>()
        val choice: ConversationDictationTranslationChoice = context.capturedDictationTranslationChoice()
        assertNull(appState.dictation.detachedDictationTranslation(target, choice)?.currentEpoch())

        val prefs = TranslationPreferences(context)
        prefs.acceptProviderNotice()

        val translation = appState.dictation.detachedDictationTranslation(target, choice)
        assertTrue(translation != null && translation.currentEpoch() != null)

        Shadow
            .extract<ShadowBiometricManager>(context.getSystemService(BiometricManager::class.java))
            .setCanAuthenticate(true)
        appState.suppression = appState.suppression.onForeground()
        appState.appLock.onAppForegrounded()
        appState.appLock.updateRequired(true)
        assertTrue(appState.appLock.screenVisible)
        assertNull(translation?.currentEpoch())
        assertNull(appState.dictation.detachedDictationTranslation(target, choice)?.currentEpoch())
        appState.appLock.markUnlockSucceeded(dismissRetainedVisibleConversation = false)
        assertFalse(appState.appLock.screenVisible)
        assertNull("Unlock must not reauthorize a previous Send", translation?.currentEpoch())
        val afterUnlock = checkNotNull(appState.dictation.detachedDictationTranslation(target, choice))
        assertTrue("A new Send may translate after unlock", afterUnlock.currentEpoch() != null)

        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setRuntimeGeneration", Int::class.java)
            .apply { isAccessible = true }
            .invoke(appState, appState.runtimeGeneration + 1)
        assertNull(afterUnlock.currentEpoch())

        val signedOutState =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(LifecycleDraftPersistence),
                accountIdHexResolver = { ACCOUNT_ID },
                accounts = listOf(account().copy(signedOut = true)),
                activeAccountRef = ACCOUNT_REF,
                messageDraftRepository = draftRepository(failDelete = false),
            )
        assertNull(signedOutState.dictation.detachedDictationTranslation(target, choice)?.currentEpoch())
        val otherAccount = target.copy(accountRef = "other-account")
        assertNull(appState.dictation.detachedDictationTranslation(otherAccount, choice)?.currentEpoch())
    }
}
