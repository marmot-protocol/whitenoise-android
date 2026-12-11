package dev.ipf.whitenoise.android.state

import android.content.Context
import android.hardware.biometrics.BiometricManager
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SelectedMessageDraftAttachmentFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationMode
import dev.ipf.whitenoise.android.audio.ConversationDictationTarget
import dev.ipf.whitenoise.android.audio.ConversationDictationTranslationChoice
import dev.ipf.whitenoise.android.translation.TranslationPreferences
import kotlinx.coroutines.runBlocking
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

/** Verifies detached dictation sends and retained composer geometry across their dispatch and commit boundaries. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
internal class ComposerExpansionDestructiveLifecycleTest : ComposerExpansionDestructiveLifecycleFixture() {
    @Test
    fun acceptedDictationSendClearsOnlyItsOriginDraftAndGeometry() =
        runBlocking {
            val fixture = fixture()
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            val request = dictationRequest(fixture.appState, "typed")
            retainExpansion(fixture.appState, draftGeneration = request.expectedDraftRevision)
            val other = retainExpansion(fixture.appState, OTHER_GROUP)
            assertTrue(fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))
            assertEquals(1, fixture.calls.send.get())
            assertTrue(fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID).isNullOrEmpty())
            assertNull(fixture.expansion(GROUP_ID))
            assertEquals(other, fixture.expansion(OTHER_GROUP))
        }

    @Test
    fun detachedNonReplyDictationSendUsesTheProcessTransport() =
        runBlocking {
            val fixture = fixture(attachConversationController = false)
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            var pendingCallbacks = 0
            val request = dictationRequest(fixture.appState, "typed").copy(onPendingShown = { pendingCallbacks += 1 })
            retainExpansion(fixture.appState, draftGeneration = request.expectedDraftRevision)
            assertTrue(fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))
            assertEquals(1, fixture.calls.send.get())
            assertEquals(1, pendingCallbacks)
            assertTrue(fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID).isNullOrEmpty())
            assertNull(fixture.expansion(GROUP_ID))
        }

    /** With staged media, a detached Send releases its claim before transport so the transcript can be kept. */
    @Test
    fun detachedDictationWithStagedMediaRejectsBeforeTransport() =
        runBlocking {
            val fixture = fixture(attachConversationController = false)
            val photo =
                SelectedMessageDraftAttachmentFfi(
                    "photo",
                    "photo.jpg",
                    "image/jpeg",
                    1uL,
                    null,
                    null,
                    null,
                    emptyList(),
                )
            fixture.calls.selectedDraft = SelectedMessageDraftContentFfi(GROUP_ID, "", null, listOf(photo), 1L, 1L)
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            var rejected = 0
            val request =
                dictationRequest(fixture.appState, "typed").copy(onDispatchRejectedBeforeTransport = { rejected++ })
            assertFalse(fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))
            assertEquals(1, rejected)
            assertEquals(0, fixture.calls.send.get())
            assertEquals("typed", fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID))
        }

    /**
     * A detached Send hands off at MDK's durable local admission, not relay publication, so the dictation
     * controls release with the pending row. It never uses the relay-blocking legacy send.
     */
    @Test
    fun detachedDictationReleasesAtDurableLocalAdmission() =
        runBlocking {
            val fixture = fixture(attachConversationController = false)
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            val settled = mutableListOf<Boolean>()
            val request = dictationRequest(fixture.appState, "typed").copy(onTextSendSettled = { settled += it })
            assertTrue(fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))
            assertEquals(1, fixture.calls.tokenSend.get())
            assertEquals(0, fixture.calls.legacySend.get())
            assertEquals(listOf(true), settled)
        }

    /** A retried detached admission reuses its token and asks MDK about it first, so it never sends twice. */
    @Test
    fun detachedDictationRetryReusesItsTokenAndProbesFirst() =
        runBlocking {
            val fixture = fixture(attachConversationController = false)
            fixture.calls.tokenSendTransportFailures = 1
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            val settled = mutableListOf<Boolean>()
            val request = dictationRequest(fixture.appState, "typed").copy(onTextSendSettled = { settled += it })
            assertTrue(fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))
            assertEquals(2, fixture.calls.tokenSend.get())
            val tokens = fixture.calls.sendTokens
            assertEquals(listOf(tokens.first(), tokens.first()), tokens)
            // One recovery read after the closed transport, one probe before the second admission.
            assertEquals(2, fixture.calls.localSendStatusReads.get())
            assertEquals(0, fixture.calls.legacySend.get())
            assertEquals(listOf(true), settled)
            assertTrue(fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID).isNullOrEmpty())
        }

    @Test
    fun detachedNativeFailureStillRetainsDraftWithoutPendingCallback() =
        runBlocking {
            val fixture = fixture(sendResult = { error("native refusal") }, attachConversationController = false)
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            var pending = 0
            val request = dictationRequest(fixture.appState, "typed").copy(onPendingShown = { pending += 1 })
            val retained = retainExpansion(fixture.appState, draftGeneration = request.expectedDraftRevision)
            assertTrue(runCatching { fixture.appState.sendDictationTranscriptIfOriginUnchanged(request) }.isFailure)
            assertEquals(1, fixture.calls.send.get())
            assertEquals(0, pending)
            assertEquals("typed", fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID))
            assertEquals(retained, fixture.expansion(GROUP_ID))
        }

    @Test
    fun editOpenedBeforeOrDuringClaimRejectsDictationWithoutChangingTheEditor() =
        runBlocking {
            for (editBeforeClaim in listOf(true, false)) {
                val fixture = fixture()
                fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
                var claims = 0
                var rejections = 0
                val request =
                    dictationRequest(fixture.appState, "typed").copy(
                        beginDispatch = {
                            claims += 1
                            fixture.conversationController.editingMessageId = REPLY_MESSAGE_ID
                            true
                        },
                        onDispatchRejectedBeforeTransport = { rejections += 1 },
                    )
                if (editBeforeClaim) fixture.conversationController.editingMessageId = REPLY_MESSAGE_ID
                val retained = retainExpansion(fixture.appState, draftGeneration = request.expectedDraftRevision)
                assertFalse(fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))
                assertEquals(if (editBeforeClaim) 0 else 1, claims)
                assertEquals(if (editBeforeClaim) 0 else 1, rejections)
                assertEquals(0, fixture.calls.send.get())
                assertEquals(REPLY_MESSAGE_ID, fixture.conversationController.editingMessageId)
                assertEquals("typed", fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID))
                assertEquals(retained, fixture.expansion(GROUP_ID))
            }
        }

    @Test
    fun mountedGuardRefusalReleasesClaimButPostPendingFailureDoesNot() =
        runBlocking {
            for (guardRefusal in listOf(true, false)) {
                val fixture =
                    fixture(
                        groupRecord = group().copy(unrecoverable = guardRefusal),
                        sendResult = { error("native refusal") },
                    )
                fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
                var rejections = 0
                var pending = 0
                val request =
                    dictationRequest(fixture.appState, "typed").copy(
                        onDispatchRejectedBeforeTransport = { rejections += 1 },
                        onPendingShown = { pending += 1 },
                    )
                assertFalse(fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))
                assertEquals(if (guardRefusal) 1 else 0, rejections)
                assertEquals(if (guardRefusal) 0 else 1, pending)
                assertEquals(if (guardRefusal) 0 else 1, fixture.calls.send.get())
            }
        }

    /** An over-limit dictation sent with no conversation open is refused and its draft kept. */
    @Test
    fun detachedOverLimitDictationIsRefusedBeforeTransport() =
        runBlocking {
            val fixture = fixture(attachConversationController = false)
            val typed = "a".repeat(8_000)
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue(typed))
            var rejections = 0
            val request =
                dictationRequest(fixture.appState, typed).copy(onDispatchRejectedBeforeTransport = { rejections += 1 })
            assertFalse(fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))
            assertEquals(0, fixture.calls.send.get())
            assertEquals(1, rejections)
            assertEquals(typed, fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID))
            assertEquals(AppText.Resource(R.string.toast_message_too_long), fixture.appState.toast?.title)
        }

    @Test
    fun detachedNonReplyStaleDraftNeverClaimsOrSends() =
        runBlocking {
            val fixture = fixture(attachConversationController = false)
            val request = dictationRequest(fixture.appState)
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("newer"))
            var dispatchClaims = 0
            val staleRequest =
                request.copy(
                    beginDispatch = {
                        dispatchClaims += 1
                        true
                    },
                )
            assertFalse(fixture.appState.sendDictationTranscriptIfOriginUnchanged(staleRequest))
            assertEquals(0, dispatchClaims)
            assertEquals(0, fixture.calls.send.get())
            assertEquals("newer", fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID))
        }

    @Test
    fun detachedReplyDictationDoesNotSendWithoutItsComposerContext() =
        runBlocking {
            val fixture = fixture(attachConversationController = false)
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            var dispatchClaims = 0
            val request =
                dictationRequest(fixture.appState, "typed").copy(
                    replyToMessageIdHex = REPLY_MESSAGE_ID,
                    beginDispatch = {
                        dispatchClaims += 1
                        true
                    },
                )
            assertFalse(fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))
            assertEquals(0, dispatchClaims)
            assertEquals(0, fixture.calls.send.get())
            assertEquals("typed", fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID))
        }

    @Test
    fun nonReplyDetachAfterDispatchClaimUsesTheProcessTransport() =
        runBlocking {
            val fixture = fixture()
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            val request =
                dictationRequest(fixture.appState, "typed").copy(
                    beginDispatch = {
                        fixture.appState.detachConversationController(fixture.conversationController)
                        true
                    },
                )
            assertTrue(fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))
            assertEquals(1, fixture.calls.send.get())
        }

    @Test
    fun replyDetachAfterDispatchClaimRejectsStandaloneDelivery() =
        runBlocking {
            val fixture = fixture()
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            fixture.conversationController.replyingTo = timelineAppMessage(REPLY_MESSAGE_ID)
            var dispatchClaims = 0
            var preTransportRejections = 0
            val request =
                dictationRequest(fixture.appState, "typed").copy(
                    replyToMessageIdHex = REPLY_MESSAGE_ID,
                    beginDispatch = {
                        dispatchClaims += 1
                        fixture.appState.detachConversationController(fixture.conversationController)
                        true
                    },
                    onDispatchRejectedBeforeTransport = { preTransportRejections += 1 },
                )
            val retained = retainExpansion(fixture.appState, draftGeneration = request.expectedDraftRevision)
            assertFalse(fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))
            assertEquals(1, dispatchClaims)
            assertEquals(1, preTransportRejections)
            assertEquals(0, fixture.calls.send.get())
            assertEquals("typed", fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID))
            assertEquals(retained, fixture.expansion(GROUP_ID))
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

    @Test
    fun confirmedReplyDetachAfterDispatchClaimSendsAsReplyViaProcessTransport() =
        runBlocking {
            val fixture = fixture()
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            fixture.conversationController.replyingTo = timelineAppMessage(CONFIRMED_REPLY_MESSAGE_ID)
            val request =
                dictationRequest(fixture.appState, "typed").copy(
                    replyToMessageIdHex = CONFIRMED_REPLY_MESSAGE_ID,
                    beginDispatch = {
                        fixture.appState.detachConversationController(fixture.conversationController)
                        true
                    },
                )
            assertTrue(fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))
            assertEquals(1, fixture.calls.send.get())
            assertEquals(listOf(CONFIRMED_REPLY_MESSAGE_ID), fixture.calls.replyTargets)
        }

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
                        SelectedMessageDraftContentFfi(GROUP_ID, "", OTHER_CONFIRMED_REPLY_MESSAGE_ID, emptyList(), 2L, 2L)
                }
            }
            assertTrue(fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))
            assertEquals(2, fixture.calls.tokenSend.get())
            assertEquals(2, fixture.calls.localSendStatusReads.get())
        }

    /** Detached translation enforces privacy notice, unlocked state, runtime generation, and active account. */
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
        val choice = ConversationDictationTranslationChoice("de")
        // Unaccepted privacy notice fails closed.
        assertNull(appState.dictation.detachedDictationTranslation(target, choice))

        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = TranslationPreferences(context)
        prefs.acceptProviderNotice()
        prefs.close()

        val translation = appState.dictation.detachedDictationTranslation(target, choice)
        assertTrue(translation != null && translation.currentEpoch() != null)

        // Locking the app fails closed immediately until unlocked again.
        Shadow
            .extract<ShadowBiometricManager>(context.getSystemService(BiometricManager::class.java))
            .setCanAuthenticate(true)
        appState.appLock.updateRequired(true)
        assertTrue(appState.appLock.screenVisible)
        assertNull(translation?.currentEpoch())
        assertNull(appState.dictation.detachedDictationTranslation(target, choice))
        appState.appLock.markUnlockSucceeded(dismissRetainedVisibleConversation = false)
        assertFalse(appState.appLock.screenVisible)
        assertTrue(translation?.currentEpoch() != null)

        // Runtime generation change invalidates the epoch immediately.
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setRuntimeGeneration", Int::class.java)
            .apply { isAccessible = true }
            .invoke(appState, appState.runtimeGeneration + 1)
        assertNull(translation?.currentEpoch())

        // Signed-out account fails closed even when present in accounts.
        val signedOutState =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(LifecycleDraftPersistence),
                accountIdHexResolver = { ACCOUNT_ID },
                accounts = listOf(account().copy(signedOut = true)),
                activeAccountRef = ACCOUNT_REF,
                messageDraftRepository = draftRepository(failDelete = false),
            )
        assertNull(signedOutState.dictation.detachedDictationTranslation(target, choice))

        // Unknown account fails closed.
        assertNull(appState.dictation.detachedDictationTranslation(target.copy(accountRef = "other-account"), choice))
    }

    @Test
    fun replacementWithoutTheCapturedReplyRejectsDispatchWhileTheOldComposerIsStillMounted() =
        runBlocking {
            val fixture = fixture()
            val replacement = ConversationController(appState = fixture.appState, initialGroup = group())
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            fixture.conversationController.replyingTo = timelineAppMessage(REPLY_MESSAGE_ID)
            var dispatchClaims = 0
            var preTransportRejections = 0
            val request =
                dictationRequest(fixture.appState, "typed").copy(
                    replyToMessageIdHex = REPLY_MESSAGE_ID,
                    beginDispatch = {
                        dispatchClaims += 1
                        fixture.appState.attachConversationController(replacement)
                        true
                    },
                    onDispatchRejectedBeforeTransport = { preTransportRejections += 1 },
                )
            try {
                assertFalse(fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))
                assertEquals(1, dispatchClaims)
                assertEquals(1, preTransportRejections)
                assertEquals(0, fixture.calls.send.get())
                assertEquals("typed", fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID))
            } finally {
                fixture.appState.detachConversationController(replacement)
                replacement.onCleared()
            }
        }

    @Test
    fun replyComposerMountedAfterDispatchClaimRejectsTheNonReplySend() =
        runBlocking {
            val fixture = fixture(attachConversationController = false)
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            fixture.conversationController.replyingTo = timelineAppMessage(REPLY_MESSAGE_ID)
            var dispatchClaims = 0
            var preTransportRejections = 0
            val request =
                dictationRequest(fixture.appState, "typed").copy(
                    beginDispatch = {
                        dispatchClaims += 1
                        fixture.appState.attachConversationController(fixture.conversationController)
                        true
                    },
                    onDispatchRejectedBeforeTransport = { preTransportRejections += 1 },
                )
            val retained = retainExpansion(fixture.appState, draftGeneration = request.expectedDraftRevision)
            try {
                assertFalse(fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))
                assertEquals(1, dispatchClaims)
                assertEquals(1, preTransportRejections)
                assertEquals(0, fixture.calls.send.get())
                assertEquals("typed", fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID))
                assertEquals(retained, fixture.expansion(GROUP_ID))
            } finally {
                fixture.appState.detachConversationController(fixture.conversationController)
            }
        }

    @Test
    fun terminallyRejectedDictationSendRestoresDraftAndGeometry() =
        runBlocking {
            val fixture = fixture(sendResult = { throw MarmotKitException.Publish("relay rejected event") })
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            val request = dictationRequest(fixture.appState, "typed")
            val retained = retainExpansion(fixture.appState, draftGeneration = request.expectedDraftRevision)
            assertFalse(fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))
            assertEquals(1, fixture.calls.send.get())
            assertEquals("typed", fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID))
            assertEquals(retained, fixture.expansion(GROUP_ID))
        }

    @Test
    fun unexpectedDictationSendFailureRestoresDraftAndGeometry() =
        runBlocking {
            val fixture = fixture(sendResult = { throw IllegalStateException("send rejected") })
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            val request = dictationRequest(fixture.appState, "typed")
            val retained = retainExpansion(fixture.appState, draftGeneration = request.expectedDraftRevision)
            assertFalse(fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))
            assertEquals("typed", fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID))
            assertEquals(retained, fixture.expansion(GROUP_ID))
        }

    @Test
    fun staleDictationOriginNeverDispatchesOrClearsGeometry() =
        runBlocking {
            val fixture = fixture()
            val request = dictationRequest(fixture.appState)
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("newer"))
            val retained =
                retainExpansion(
                    fixture.appState,
                    draftGeneration = fixture.appState.composerDraftGeneration(ACCOUNT_REF, GROUP_ID),
                )
            assertFalse(fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))
            assertEquals(0, fixture.calls.send.get())
            assertEquals("newer", fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID))
            assertEquals(retained, fixture.expansion(GROUP_ID))
        }

    @Test
    fun cancelledDispatchNeverSendsOrClearsGeometry() =
        runBlocking {
            val fixture = fixture()
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            val request = dictationRequest(fixture.appState, "typed").copy(beginDispatch = { false })
            val retained = retainExpansion(fixture.appState, draftGeneration = request.expectedDraftRevision)
            assertFalse(fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))
            assertEquals(0, fixture.calls.send.get())
            assertEquals("typed", fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID))
            assertEquals(retained, fixture.expansion(GROUP_ID))
        }

    @Test
    fun acceptedDictationSendAdvancesTheDraftFenceWithoutCreatingGeometry() =
        runBlocking {
            val fixture = fixture()
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            val request = dictationRequest(fixture.appState, "typed")
            val other = retainExpansion(fixture.appState, OTHER_GROUP)
            assertTrue(fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))
            assertTrue(fixture.appState.composerDraftGeneration(ACCOUNT_REF, GROUP_ID) > request.expectedDraftRevision)
            assertTrue(fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID).isNullOrEmpty())
            assertNull(fixture.expansion(GROUP_ID))
            assertEquals(other, fixture.expansion(OTHER_GROUP))
        }

    @Test
    fun newerDraftDuringDictationSendPreservesTextAfterTheOptimisticGeometryClear() =
        runBlocking {
            lateinit var appState: WhiteNoiseAppState
            val fixture =
                fixture(sendResult = {
                    appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("newer"))
                    successfulSendSummary()
                })
            appState = fixture.appState
            val request = dictationRequest(appState)
            retainExpansion(appState, draftGeneration = request.expectedDraftRevision)
            assertTrue(appState.sendDictationTranscriptIfOriginUnchanged(request))
            assertEquals(1, fixture.calls.send.get())
            assertEquals("newer", appState.draftFor(ACCOUNT_REF, GROUP_ID))
            assertNull(appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID))
        }

    @Test
    fun newerResizeDuringDictationSendPreservesTheNewGeometry() =
        runBlocking {
            lateinit var appState: WhiteNoiseAppState
            val newer = RetainedComposerExpansion(RetainedComposerExpansionMode.Manual, 320f)
            val fixture =
                fixture(sendResult = {
                    appState.composerExpansionStateRetention.update(
                        ACCOUNT_REF,
                        GROUP_ID,
                        newer,
                        appState.composerDraftGeneration(ACCOUNT_REF, GROUP_ID),
                    )
                    successfulSendSummary()
                })
            appState = fixture.appState
            val request = dictationRequest(appState)
            retainExpansion(appState, draftGeneration = request.expectedDraftRevision)
            assertTrue(appState.sendDictationTranscriptIfOriginUnchanged(request))
            assertEquals(1, fixture.calls.send.get())
            assertTrue(appState.draftFor(ACCOUNT_REF, GROUP_ID).isNullOrEmpty())
            assertEquals(newer, appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID))
        }

    /** Dictation Send with attachments on the shelf goes through the composer's attachment send, not a text send. */
    @Test
    fun dictationSendWithStagedAttachmentsCarriesThemAndNeverSendsTextOnly() =
        runBlocking {
            val fixture = fixture()
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            val captions = mutableListOf<String>()
            fixture.conversationController.stagedAttachmentSender =
                StagedAttachmentSender(hasStaged = { true }, isBusy = { false }) { caption, onResult ->
                    captions += caption
                    onResult(true)
                }
            var pendingCallbacks = 0
            val request = dictationRequest(fixture.appState, "typed").copy(onPendingShown = { pendingCallbacks += 1 })
            assertTrue(fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))
            assertEquals(listOf("typed spoken"), captions)
            assertEquals(0, fixture.calls.send.get())
            assertEquals(1, pendingCallbacks)
        }

    /** A busy shelf publishes nothing and releases the claim, so the transcript returns to the draft. */
    @Test
    fun dictationSendRefusedByTheAttachmentShelfNeverFallsBackToTextOnly() =
        runBlocking {
            val fixture = fixture()
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            var dispatches = 0
            fixture.conversationController.stagedAttachmentSender =
                StagedAttachmentSender(hasStaged = { true }, isBusy = { true }) { _, _ -> dispatches += 1 }
            var releasedClaims = 0
            val request =
                dictationRequest(fixture.appState, "typed").copy(
                    onPendingShown = { error("nothing was published") },
                    onDispatchRejectedBeforeTransport = { releasedClaims += 1 },
                )
            assertFalse(fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))
            assertEquals(0, dispatches)
            assertEquals(0, fixture.calls.send.get())
            assertEquals(1, releasedClaims)
            assertEquals("typed", fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID))
        }

    /** A registered but empty shelf leaves dictation on its ordinary text send. */
    @Test
    fun dictationSendWithAnEmptyShelfStaysOnTheTextPath() =
        runBlocking {
            val fixture = fixture()
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            fixture.conversationController.stagedAttachmentSender =
                StagedAttachmentSender(hasStaged = { false }, isBusy = { false }) { _, _ -> error("empty shelf") }
            val request = dictationRequest(fixture.appState, "typed")
            assertTrue(fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))
            assertEquals(1, fixture.calls.send.get())
        }
}
