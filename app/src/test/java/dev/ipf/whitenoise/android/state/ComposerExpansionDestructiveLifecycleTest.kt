package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.Looper
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.AppGroupEncryptedMediaComponentFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupMlsStateFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppProtocolProfileFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.GroupDetailsFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupManagementStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.GroupMutationResultFfi
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.marmotkit.MessageDraftFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.MessageDraftSummaryFfi
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.SelectedMessageDraftAttachmentFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.marmotkit.SelectedMessageDraftFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest
import dev.ipf.whitenoise.android.audio.VoiceDraftStore
import dev.ipf.whitenoise.android.audio.VoiceNoteKey
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.EditorStringStore
import dev.ipf.whitenoise.android.media.editor.MessageDraftGateway
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.ui.conversation.media.AudioTranscriptPhase
import dev.ipf.whitenoise.android.ui.conversation.media.AudioTranscriptUi
import dev.ipf.whitenoise.android.ui.conversation.media.VoiceTranscriptionScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resumeWithException

/** Verifies retained composer geometry follows real leave and local-delete commit boundaries. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@Suppress("LargeClass") // The lifecycle tests share one native proxy and seeded-controller fixture.
class ComposerExpansionDestructiveLifecycleTest {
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
            assertNull(fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID))
            assertEquals(
                other,
                fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, OTHER_GROUP),
            )
        }

    @Test
    fun detachedNonReplyDictationSendUsesTheProcessTransport() =
        runBlocking {
            val fixture = fixture(attachConversationController = false)
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            var pendingCallbacks = 0
            val request =
                dictationRequest(fixture.appState, "typed").copy(
                    onPendingShown = { pendingCallbacks += 1 },
                )
            retainExpansion(fixture.appState, draftGeneration = request.expectedDraftRevision)

            assertTrue(fixture.appState.sendDictationTranscriptIfOriginUnchanged(request))

            assertEquals(1, fixture.calls.send.get())
            assertEquals(1, pendingCallbacks)
            assertTrue(fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID).isNullOrEmpty())
            assertNull(fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID))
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
            assertEquals(
                retained,
                fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID),
            )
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
                assertEquals(
                    retained,
                    fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID),
                )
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
                dictationRequest(fixture.appState, typed).copy(
                    onDispatchRejectedBeforeTransport = { rejections += 1 },
                )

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
            assertEquals(
                retained,
                fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID),
            )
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
                assertEquals(
                    retained,
                    fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID),
                )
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
            assertEquals(
                retained,
                fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID),
            )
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
            assertEquals(
                retained,
                fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID),
            )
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
            assertEquals(
                retained,
                fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID),
            )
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
            assertEquals(
                retained,
                fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID),
            )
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
            assertNull(fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID))
            assertEquals(
                other,
                fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, OTHER_GROUP),
            )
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
            val request =
                dictationRequest(fixture.appState, "typed").copy(onPendingShown = { pendingCallbacks += 1 })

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

    private fun dictationRequest(
        appState: WhiteNoiseAppState,
        text: String = "",
    ) = ConversationDictationSendRequest(
        accountRef = ACCOUNT_REF,
        groupIdHex = GROUP_ID,
        expectedDraftRevision = appState.composerDraftGeneration(ACCOUNT_REF, GROUP_ID),
        expectedDraftText = text,
        payload = "$text spoken".trim(),
    )

    private fun successfulSendSummary() =
        SendSummaryFfi(
            published = 1u,
            messageIds = listOf("dictation-commit"),
            acceptDisposition = SendAcceptDispositionFfi.PUBLISHED,
            maintenanceDisposition = SendMaintenanceDispositionFfi.READY,
        )

    @Test
    fun successfulChatListLeaveClearsOnlyTheRemovedConversationGeometry() =
        runBlocking {
            val fixture = fixture()
            val retained = retainExpansion(fixture.appState, GROUP_ID)
            val other = retainExpansion(fixture.appState, OTHER_GROUP)
            val controller = fixture.seededChatsController()
            try {
                assertEquals(
                    retained,
                    fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID),
                )
                assertTrue(controller.leaveGroup(GROUP_ID))

                assertEquals(1, fixture.calls.leave.get())
                assertNull(fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID))
                assertEquals(
                    other,
                    fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, OTHER_GROUP),
                )
            } finally {
                controller.onCleared()
            }
        }

    @Test
    fun acceptedLeavePreservesTranscriptsUntilMembershipSettles() =
        runBlocking {
            for (fromChats in listOf(false, true)) {
                val fixture = fixture(leaveConfirmed = false)
                val chats = fixture.seededChatsController()
                fixture.appState.attachChatsController(chats)
                val cache = fixture.appState.receivedVoiceTranscripts
                val transcript = AudioTranscriptUi(AudioTranscriptPhase.COMPLETE, "Cached words")
                val scope = VoiceTranscriptionScope(cache, ACCOUNT_REF, automatic = false, group = GROUP_ID)
                scope.storeResult("recording", transcript)
                scope.setShown("message", true)
                try {
                    val accepted =
                        if (fromChats) chats.leaveGroup(GROUP_ID) else fixture.conversationController.leaveGroup()
                    assertTrue(accepted)
                    assertEquals(1, fixture.calls.leave.get())
                    fixture.conversationController.refreshMembers()
                    assertTrue(fixture.conversationController.membersVerified)
                    assertEquals(SelfMembershipFfi.LEFT, fixture.conversationController.group.selfMembership)
                    assertTrue(scope.active)
                    val pending =
                        fixture.groupRecord.copy(
                            selfMembership = SelfMembershipFfi.LEFT,
                            leaveRequestPending = true,
                            leaveRequestedAtMs = 1uL,
                            leaveBlocked = true,
                        )
                    chats.foldGroupRecordForTest(pending)
                    assertTrue(scope.active)
                    chats.foldGroupRecordForTest(fixture.groupRecord)
                    assertEquals(transcript, scope.result("recording"))
                    assertTrue(scope.shown("message"))

                    chats.foldGroupRecordForTest(
                        pending.copy(leaveRequestPending = false, leaveRequestedAtMs = null, leaveBlocked = false),
                    )
                    assertFalse(scope.active)
                    val reopened = VoiceTranscriptionScope(cache, ACCOUNT_REF, automatic = false, group = GROUP_ID)
                    assertNull(reopened.result("recording"))
                    assertFalse(reopened.shown("message"))
                } finally {
                    fixture.appState.attachChatsController(null)
                    chats.onCleared()
                    fixture.conversationController.onCleared()
                }
            }
        }

    @Test
    fun failedChatListLeaveRetainsTheConversationGeometry() =
        runBlocking {
            val fixture = fixture(failLeave = true)
            val retained = retainExpansion(fixture.appState, GROUP_ID)
            val controller = fixture.seededChatsController()
            try {
                assertFalse(controller.leaveGroup(GROUP_ID))

                assertEquals(1, fixture.calls.leave.get())
                assertEquals(
                    retained,
                    fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID),
                )
            } finally {
                controller.onCleared()
            }
        }

    /** A committed local delete clears the removed chat's composer geometry and voice draft only. */
    @Test
    fun successfulLocalDeleteClearsOnlyTheRemovedConversationGeometry() =
        runWithMainLoop {
            val fixture = fixture()
            val retained = retainExpansion(fixture.appState, GROUP_ID)
            val other = retainExpansion(fixture.appState, OTHER_GROUP)
            val removedTake = saveVoiceDraft(GROUP_ID)
            val retainedTake = saveVoiceDraft(OTHER_GROUP)
            val controller = fixture.seededChatsController()
            try {
                assertEquals(
                    retained,
                    fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID),
                )
                assertTrue(controller.deleteGroupLocalFromChatList(GROUP_ID, notify = false))
                shadowOf(Looper.getMainLooper()).idle()

                assertEquals(1, fixture.calls.delete.get())
                assertFalse(removedTake.exists())
                assertTrue(retainedTake.isFile)
                assertNull(fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID))
                assertEquals(
                    other,
                    fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, OTHER_GROUP),
                )
            } finally {
                controller.onCleared()
            }
        }

    /** A failed native delete preserves both the composer geometry and the saved take. */
    @Test
    fun failedLocalDeleteRetainsTheConversationGeometry() =
        runWithMainLoop {
            val fixture = fixture(failDelete = true)
            val retainedTake = saveVoiceDraft(GROUP_ID)
            val retained = retainExpansion(fixture.appState, GROUP_ID)
            val controller = fixture.seededChatsController()
            try {
                assertFalse(controller.deleteGroupLocalFromChatList(GROUP_ID, notify = false))
                assertTrue(retainedTake.isFile)

                assertEquals(1, fixture.calls.delete.get())
                assertEquals(
                    retained,
                    fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID),
                )
            } finally {
                controller.onCleared()
            }
        }

    /** An account-wide group update purges the exact evicted chat even with no mounted conversation. */
    @Test
    fun projectedEvictionPurgesADetachedVoiceDraft() {
        val fixture = fixture(attachConversationController = false)
        val evictedTake = saveVoiceDraft(GROUP_ID)
        val retainedTake = saveVoiceDraft(OTHER_GROUP)
        val chats = fixture.seededChatsController()
        try {
            chats.foldGroup(group().copy(selfMembership = SelfMembershipFfi.REMOVED))
            // The purge deletes on IO and then finishes on Main, so the looper is idled until it lands.
            val deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos()
            while (evictedTake.exists() && System.nanoTime() < deadline) {
                Thread.sleep(1L)
                shadowOf(Looper.getMainLooper()).idle()
            }
            assertFalse(evictedTake.exists())
            assertTrue(retainedTake.isFile)
        } finally {
            chats.onCleared()
        }
    }

    /** Confirmed eviction purges only its chat even when another profile is selected during the native read. */
    @Test
    fun runtimeEvictionPurgesAfterNativeReadback() =
        runBlocking {
            val inactive = "inactive-account"
            val cases =
                listOf(
                    inactive to SelfMembershipFfi.MEMBER,
                    inactive to SelfMembershipFfi.REMOVED,
                    ACCOUNT_REF to SelfMembershipFfi.REMOVED,
                )
            for ((account, membership) in cases) {
                val take = saveVoiceDraft(GROUP_ID, account = account)
                val retainedTake = saveVoiceDraft(OTHER_GROUP, account = account)
                val fixture =
                    fixture(
                        attachConversationController = false,
                        groupRecord = group().copy(selfMembership = membership),
                    )
                val appState = fixture.appState
                val selection = appState.accountSwitchHandoff
                fixture.calls.onChatListRow = { selection.beginRequest("another-profile") }
                appState.reconcileCaptureEviction(VoiceNoteKey(account, GROUP_ID), appState.marmot())

                assertEquals(1, fixture.calls.chatListRow.get())
                assertEquals(membership == SelfMembershipFfi.MEMBER, take.isFile)
                assertTrue(retainedTake.isFile)
            }
        }

    /** A failed first lookup leaves the take alone and durably asks the process owner to read membership again. */
    @Test
    fun firstEvictionReadFailureQueuesARecheck() =
        runBlocking {
            val take = saveVoiceDraft(GROUP_ID)
            val fixture = fixture(attachConversationController = false)
            val appState = fixture.appState
            val key = VoiceNoteKey(ACCOUNT_REF, GROUP_ID)
            fixture.calls.onChatListRow = { throw MarmotKitException.TransportClosed() }

            appState.reconcileCaptureEviction(key, appState.marmot())

            assertEquals(1, fixture.calls.chatListRow.get())
            assertTrue(take.isFile)
            val context = ApplicationProvider.getApplicationContext<Context>()
            val journal = VoiceDraftEvictionJournal(context.noBackupFilesDir.resolve("voice-draft-evictions"))
            assertEquals(mapOf(key to false), journal.pending())
        }

    /** An absence read interrupted by a new take cannot give an old local-delete journal authority over it. */
    @Test(timeout = 10_000)
    fun localDeleteReplayPreservesACaptureCreatedDuringAbsenceRead() =
        runWithMainLoop {
            saveVoiceDraft(GROUP_ID)
            val fixture = fixture(attachConversationController = false, missingProjection = MissingProjection.JOINED)
            val appState = fixture.appState
            val key = VoiceNoteKey(ACCOUNT_REF, GROUP_ID)
            val cache = appState.receivedVoiceTranscripts
            val removedTranscript = VoiceTranscriptionScope(cache, ACCOUNT_REF, automatic = false, group = GROUP_ID)
            val otherTranscript = VoiceTranscriptionScope(cache, ACCOUNT_REF, automatic = false, group = OTHER_GROUP)
            removedTranscript.storeResult("recording", AudioTranscriptUi(AudioTranscriptPhase.COMPLETE, "Cached words"))
            val journal = appState.localGroupDeleteCleanupJournal
            val intent = PendingLocalGroupDeleteCleanup(ACCOUNT_REF, GROUP_ID, emptyList(), emptySet())
            journal.stage(intent)
            val reading = CompletableDeferred<Unit>()
            val finishRead = CountDownLatch(1)
            fixture.calls.onChatListRow = {
                reading.complete(Unit)
                finishRead.await()
            }
            val readback = launch { appState.reconcilePendingLocalGroupDeleteCleanups() }
            val replacement =
                try {
                    reading.await()
                    saveVoiceDraft(GROUP_ID).also { appState.voiceNotes.bind(key) { true } }
                } finally {
                    finishRead.countDown()
                }
            readback.join()

            assertEquals(1, fixture.calls.chatListRow.get())
            assertFalse(removedTranscript.active)
            assertTrue(otherTranscript.active)
            assertTrue(replacement.isFile)
            assertEquals(replacement, appState.awaitRestoredVoiceDraft(key))
            assertEquals(intent, journal.find(ACCOUNT_REF, GROUP_ID))
        }

    /** A confirmed delete defers client cleanup for a replacement take while native readback is unavailable. */
    @Test
    fun localDeleteCommitPreservesAReplacementVoiceTake() =
        runBlocking {
            saveVoiceDraft(GROUP_ID)
            val fixture = fixture(attachConversationController = false)
            val appState = fixture.appState
            val key = VoiceNoteKey(ACCOUNT_REF, GROUP_ID)
            val cache = appState.receivedVoiceTranscripts
            val removedTranscript = VoiceTranscriptionScope(cache, ACCOUNT_REF, automatic = false, group = GROUP_ID)
            val otherTranscript = VoiceTranscriptionScope(cache, ACCOUNT_REF, automatic = false, group = OTHER_GROUP)
            removedTranscript.storeResult("recording", AudioTranscriptUi(AudioTranscriptPhase.COMPLETE, "Cached words"))
            lateinit var replacement: File
            val cleanupComplete =
                appState.deleteChatGroupLocalWithRecovery(
                    LocalGroupRemovalRequest(ACCOUNT_REF, GROUP_ID, forgetProtocol = false),
                    isCurrent = { true },
                    readinessBudget = LocalGroupDeleteReadinessBudget(),
                    onNativeCommitted = {
                        fixture.calls.onChatListRow = { throw MarmotKitException.TransportClosed() }
                        replacement = saveVoiceDraft(GROUP_ID)
                        appState.voiceNotes.bind(key) { true }
                    },
                )

            assertEquals(1, fixture.calls.delete.get())
            assertFalse(cleanupComplete)
            assertFalse(removedTranscript.active)
            assertTrue(otherTranscript.active)
            assertTrue(replacement.isFile)
            assertEquals(replacement, appState.awaitRestoredVoiceDraft(key))
            assertTrue(appState.localGroupDeleteCleanupJournal.hasPending())
        }

    /** A failed voice purge during Delete cannot make the removed take appear after rejoin and restart. */
    @Test
    fun deletedVoiceDraftStaysRetired() = runWithMainLoop { assertRemovedTakeRetired(forgetProtocol = false) }

    /** Forget shares the same durable retirement as Delete. */
    @Test
    fun forgottenVoiceDraftStaysRetired() = runWithMainLoop { assertRemovedTakeRetired(forgetProtocol = true) }

    /**
     * Runs a removal test with Main dispatched on its own blocking loop. Voice draft file work resumes on Main, which
     * the paused Robolectric looper would not run while the test thread blocks.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun runWithMainLoop(block: suspend CoroutineScope.() -> Unit) =
        runBlocking {
            Dispatchers.setMain(coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)
            try {
                block()
            } finally {
                Dispatchers.resetMain()
            }
        }

    /** Runs Main work queued on the blocking loop, then idles the Robolectric looper for [millis]. */
    private suspend fun settleMain(millis: Long = 20L) {
        delay(millis)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis))
    }

    /** Blocks both filesystem operations while leaving the independent retirement journal writable. */
    private suspend fun assertRemovedTakeRetired(forgetProtocol: Boolean) {
        val take = saveVoiceDraft(GROUP_ID)
        val directory = checkNotNull(take.parentFile)
        val accountDirectory = checkNotNull(directory.parentFile)
        val original = fixture(attachConversationController = false)
        val appState = original.appState
        val key = VoiceNoteKey(ACCOUNT_REF, GROUP_ID)
        assertTrue(directory.setWritable(false))
        try {
            assertTrue(accountDirectory.setWritable(false))
            val cleanupComplete =
                appState.deleteChatGroupLocalWithRecovery(
                    LocalGroupRemovalRequest(ACCOUNT_REF, GROUP_ID, forgetProtocol),
                    isCurrent = { true },
                    readinessBudget = LocalGroupDeleteReadinessBudget(),
                    onNativeCommitted = {},
                )
            assertEquals(listOf(if (forgetProtocol) "forget" else "delete"), original.calls.order)
            assertTrue(take.isFile)

            val restarted = fixture(attachConversationController = false).appState
            val rejoined = restarted.marmotIo { chatListRow(ACCOUNT_REF, GROUP_ID) }
            assertEquals(SelfMembershipFfi.MEMBER, rejoined?.selfMembership)
            restarted.reconcilePendingLocalGroupDeleteCleanups()
            restarted.voiceNotes.bind(key) { true }
            // The fence is checked before recovery starts, so no recovery is pending that could publish later.
            assertFalse(restarted.voiceNotes.hasCaptureOrDraft(key))
            assertNull(restarted.voiceNotes.draft(key))
            assertTrue(take.isFile)
            assertTrue(restarted.voiceDraftEvictions.contains(key))
            assertTrue(cleanupComplete)
            assertFalse(restarted.localGroupDeleteCleanupJournal.hasPending())
        } finally {
            val accountRestored = accountDirectory.setWritable(true)
            val chatRestored = directory.setWritable(true)
            assertTrue(accountRestored && chatRestored)
        }
    }

    /** A detached eviction keeps its retry when the filesystem rejects both deletion and isolation. */
    @Test
    fun failedEvictionPurgeIsRetried() =
        runBlocking {
            val take = saveVoiceDraft(GROUP_ID)
            val directory = checkNotNull(take.parentFile)
            val accountDirectory = checkNotNull(directory.parentFile)
            val fixture =
                fixture(
                    attachConversationController = false,
                    groupRecord = group().copy(selfMembership = SelfMembershipFfi.REMOVED),
                )
            val appState = fixture.appState
            val key = VoiceNoteKey(ACCOUNT_REF, GROUP_ID)
            val runtime = appState.marmot()
            assertTrue(directory.setWritable(false))
            try {
                assertTrue(accountDirectory.setWritable(false))
                appState.reconcileCaptureEviction(key, runtime)
                assertTrue(take.isFile)
                assertNull(appState.voiceNotes.draft(key))
                assertTrue(appState.voiceDraftEvictions.contains(key))
            } finally {
                val accountRestored = accountDirectory.setWritable(true)
                val chatRestored = directory.setWritable(true)
                assertTrue(accountRestored && chatRestored)
            }

            appState.reconcileCaptureEviction(key, runtime)

            assertFalse(directory.exists())
            assertFalse(appState.voiceDraftEvictions.contains(key))
        }

    /** A take saved after a native eviction read begins cannot be removed by that older result. */
    @Test(timeout = 10_000)
    fun evictionReadbackPreservesANewerVoiceDraft() =
        runBlocking {
            saveVoiceDraft(GROUP_ID)
            val fixture =
                fixture(
                    attachConversationController = false,
                    groupRecord = group().copy(selfMembership = SelfMembershipFfi.REMOVED),
                )
            val appState = fixture.appState
            val key = VoiceNoteKey(ACCOUNT_REF, GROUP_ID)
            val reading = CompletableDeferred<Unit>()
            val finishRead = CountDownLatch(1)
            fixture.calls.onChatListRow = {
                reading.complete(Unit)
                finishRead.await()
            }
            val readback = launch { appState.reconcileCaptureEviction(key, appState.marmot()) }
            val replacement =
                try {
                    reading.await()
                    saveVoiceDraft(GROUP_ID).also { appState.voiceNotes.bind(key) { true } }
                } finally {
                    finishRead.countDown()
                }
            readback.join()

            assertTrue(replacement.isFile)
            assertEquals(replacement, appState.awaitRestoredVoiceDraft(key))
            assertTrue(appState.voiceDraftEvictions.contains(key))
        }

    /** Idles the main looper until the first bind's off-main recovery publishes the chat's draft, and returns it. */
    private suspend fun WhiteNoiseAppState.awaitRestoredVoiceDraft(key: VoiceNoteKey): File =
        withTimeout(5_000L) {
            var draft = voiceNotes.draft(key)
            while (draft == null) {
                delay(1L)
                shadowOf(Looper.getMainLooper()).idle()
                draft = voiceNotes.draft(key)
            }
            draft.file
        }

    /** Seeds a finished take using the actual private voice draft format. */
    private fun saveVoiceDraft(
        groupIdHex: String,
        account: String = ACCOUNT_REF,
    ): File {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = VoiceDraftStore(context.noBackupFilesDir.resolve("voice-drafts"))
        val key = VoiceNoteKey(account, groupIdHex)
        val capture = store.recordingDirectory(key).resolve("voice-fixture.m4a").apply { writeText("audio") }
        return checkNotNull(store.commit(key, capture, 2_000L, stopReason = null)).file
    }

    @Test(timeout = 10_000)
    fun closedTransportRetriesLocalDeleteAndCleansUpOnce() =
        runWithMainLoop {
            val fixture = fixture(deleteTransportFailures = 1)
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("keep until commit"))
            // The test blocks Robolectric's main thread during deletion, so finish its queued draft write first.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
            retainExpansion(fixture.appState, GROUP_ID)
            val controller = fixture.seededChatsController()
            try {
                assertTrue(controller.deleteGroupLocalFromChatList(GROUP_ID, notify = false))
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
                assertEquals(2, fixture.calls.delete.get())
                assertEquals(2, fixture.calls.chatListRow.get())
                assertTrue(controller.items.none { it.group.groupIdHex == GROUP_ID })
                assertNull(fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID))
                assertTrue(fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID).isNullOrEmpty())
            } finally {
                controller.onCleared()
            }
        }

    @Test(timeout = 10_000)
    fun committedLocalDeleteWithLostResponseDoesNotRepeatWipe() =
        runWithMainLoop {
            val fixture = fixture(deleteTransportFailures = 1, commitBeforeTransportFailure = true)
            val controller = fixture.seededChatsController()
            try {
                assertTrue(controller.deleteGroupLocalFromChatList(GROUP_ID, notify = false))
                settleMain()
                assertEquals(1, fixture.calls.delete.get())
                assertEquals(2, fixture.calls.chatListRow.get())
                assertTrue(controller.items.none { it.group.groupIdHex == GROUP_ID })
            } finally {
                controller.onCleared()
            }
        }

    @Test(timeout = 10_000)
    fun committedLocalDeleteStillClearsLocalArtifactsWhenNativeDraftCleanupFails() =
        runWithMainLoop {
            val fixture = fixture(failDraftDelete = true)
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("remove locally"))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
            retainExpansion(fixture.appState, GROUP_ID)
            val controller = fixture.seededChatsController()
            try {
                assertTrue(controller.deleteGroupLocalFromChatList(GROUP_ID, notify = false))
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
                assertEquals(1, fixture.calls.delete.get())
                assertTrue(controller.items.none { it.group.groupIdHex == GROUP_ID })
                assertTrue(fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID).isNullOrEmpty())
                assertNull(fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID))
            } finally {
                controller.onCleared()
            }
        }

    @Test(timeout = 10_000)
    fun exhaustedClosedTransportRestoresRowDraftAndGeometry() =
        runBlocking {
            val fixture = fixture(deleteTransportFailures = IDEMPOTENT_RUNTIME_MUTATION_RETRY_ATTEMPTS)
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("still drafting"))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
            val retained = retainExpansion(fixture.appState, GROUP_ID)
            val controller = fixture.seededChatsController()
            try {
                assertFalse(controller.deleteGroupLocalFromChatList(GROUP_ID, notify = false))
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
                assertEquals(IDEMPOTENT_RUNTIME_MUTATION_RETRY_ATTEMPTS, fixture.calls.delete.get())
                assertEquals(1, controller.items.count { it.group.groupIdHex == GROUP_ID })
                assertEquals("still drafting", fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID))
                assertEquals(
                    retained,
                    fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID),
                )
            } finally {
                controller.onCleared()
            }
        }

    /** An explicit departure completes before local deletion is admitted. */
    @Test
    fun leaveAndDeleteWaitsForLeaveBeforeDeleting() =
        runWithMainLoop {
            val fixture = fixture()
            val controller = fixture.seededChatsController()
            try {
                assertTrue(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertEquals(listOf("leave", "delete"), fixture.calls.order)
            } finally {
                controller.onCleared()
            }
        }

    /** A rejected departure must never delete history. */
    @Test
    fun rejectedLeaveAndDeletePreservesLocalData() =
        runWithMainLoop {
            val fixture = fixture(failLeave = true)
            val retained = retainExpansion(fixture.appState)
            val controller = fixture.seededChatsController()
            try {
                assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertEquals(listOf("leave"), fixture.calls.order)
                assertEquals(
                    retained,
                    fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID),
                )
            } finally {
                controller.onCleared()
            }
        }

    /** Cleanup failure is not complete deletion and does not undo or replay departure. */
    @Test
    fun leaveAndDeleteReportsIncompleteCleanup() =
        runWithMainLoop {
            val fixture = fixture(failDelete = true)
            val controller = fixture.seededChatsController()
            try {
                assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertEquals(listOf("leave", "delete"), fixture.calls.order)
                assertEquals(1, fixture.calls.leave.get())
                assertTrue(controller.items.single().removedFromGroup(ACCOUNT_ID))
            } finally {
                controller.onCleared()
            }
        }

    /** A request still awaiting native departure confirmation keeps local history. */
    @Test
    fun unconfirmedLeaveNeverDeletesHistory() =
        runWithMainLoop {
            val fixture = fixture(leaveConfirmed = false)
            val controller = fixture.seededChatsController()
            try {
                assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertEquals(listOf("leave"), fixture.calls.order)
                assertEquals(0, fixture.calls.delete.get())
                assertEquals(
                    AppText.Resource(dev.ipf.whitenoise.android.R.string.toast_leave_not_confirmed_history_kept),
                    fixture.appState.transientNotice?.title,
                )
            } finally {
                controller.onCleared()
            }
        }

    /** Native LEFT is provisional while the blocked leave can still be cancelled. */
    @Test
    fun blockedLeaveCannotAdmitHistoryDeletion() =
        runWithMainLoop {
            val fixture =
                fixture(
                    groupRecord =
                        group().copy(
                            selfMembership = SelfMembershipFfi.LEFT,
                            leaveRequestPending = true,
                            leaveRequestedAtMs = 1uL,
                            leaveBlocked = true,
                        ),
                )
            val retained = retainExpansion(fixture.appState)
            val controller = fixture.seededChatsController()
            try {
                assertTrue(runCatching { controller.prepareChatListDeparture(GROUP_ID) }.isFailure)
                assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertTrue(fixture.calls.order.isEmpty())
                assertEquals(
                    retained,
                    fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID),
                )
            } finally {
                controller.onCleared()
            }
        }

    /** The last member resets native state rather than retaining a joined group behind local deletion. */
    @Test
    fun soleMemberDepartureForgetsProtocolState() =
        runWithMainLoop {
            val fixture = fixture(soleMember = true, groupRecord = group().copy(admins = listOf(ACCOUNT_ID)))
            val controller = fixture.seededChatsController()
            try {
                assertTrue(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertEquals(listOf("forget"), fixture.calls.order)
                assertEquals(0, fixture.calls.leave.get())
                assertEquals(0, fixture.calls.delete.get())
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
                assertTrue(controller.items.isEmpty())
            } finally {
                controller.onCleared()
            }
        }

    /** A shared group must retain an administrator before departure can begin. */
    @Test
    fun soleAdminOfSharedGroupCannotLeaveAndDelete() =
        runWithMainLoop {
            val fixture = fixture(groupRecord = group().copy(admins = listOf(ACCOUNT_ID)))
            val controller = fixture.seededChatsController()
            try {
                assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertTrue(fixture.calls.order.isEmpty())
                assertEquals(0, fixture.calls.leave.get())
                assertEquals(0, fixture.calls.delete.get())
                assertFalse(controller.items.isEmpty())
            } finally {
                controller.onCleared()
            }
        }

    /** Rebinding after departure must not retarget cleanup to a successor account. */
    @Test
    fun retiredControllerNeverAdmitsDeletionAfterLeave() =
        runWithMainLoop {
            lateinit var controller: ChatsController
            val fixture = fixture(leaveResultHook = { controller.onCleared() })
            controller = fixture.seededChatsController()
            assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
            assertEquals(listOf("leave"), fixture.calls.order)
            assertEquals(0, fixture.calls.delete.get())
        }

    @Test
    fun failedAuthoritativeRosterNeverMutatesEvenWhenCachedMembersExist() =
        runWithMainLoop {
            val fixture = fixture(failRosterRead = true)
            val controller = fixture.seededChatsController()
            try {
                assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertTrue(fixture.calls.order.isEmpty())
                assertFalse(controller.items.isEmpty())
            } finally {
                controller.onCleared()
            }
        }

    @Test
    fun administratorWithAnotherAdminDemotesBeforeLeavingAndDeleting() =
        runWithMainLoop {
            val fixture = fixture(groupRecord = group().copy(admins = listOf(ACCOUNT_ID, PEER_ID)))
            val controller = fixture.seededChatsController()
            try {
                assertTrue(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertEquals(listOf("demote", "leave", "delete"), fixture.calls.order)
            } finally {
                controller.onCleared()
            }
        }

    @Test
    fun acceptedHandoverAndDemotionAreNotRepeatedAfterRejectedLeave() =
        runWithMainLoop {
            val fixture = fixture(failLeave = true, groupRecord = group().copy(admins = listOf(ACCOUNT_ID)))
            val controller = fixture.seededChatsController()
            try {
                val candidate = controller.prepareChatListDeparture(GROUP_ID).single()
                assertFalse(controller.transferAdminThenDeleteFromChatList(GROUP_ID, candidate))
                assertEquals(listOf("promote", "demote", "leave"), fixture.calls.order)
                assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertEquals(listOf("promote", "demote", "leave", "leave"), fixture.calls.order)
                assertEquals(0, fixture.calls.delete.get())
            } finally {
                controller.onCleared()
            }
        }

    @Test
    fun staleAdministratorSuccessorCannotBeGrantedOrDeleted() =
        runBlocking {
            val fixture = fixture(groupRecord = group().copy(admins = listOf(ACCOUNT_ID)))
            val controller = fixture.seededChatsController()
            try {
                val stale = AppGroupMemberRecordFfi(memberIdHex = "departed-member", account = null, local = false)
                assertFalse(controller.transferAdminThenDeleteFromChatList(GROUP_ID, stale))
                assertTrue(fixture.calls.order.isEmpty())
            } finally {
                controller.onCleared()
            }
        }

    @Test
    fun missingProjectionStillLeavesJoinedNativeGroupBeforeDeleting() =
        runWithMainLoop {
            val fixture = fixture(missingProjection = MissingProjection.JOINED)
            val controller = fixture.seededChatsController()
            try {
                assertTrue(controller.prepareChatListDeparture(GROUP_ID).isEmpty())
                assertTrue(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertEquals(listOf("leave", "delete"), fixture.calls.order)
            } finally {
                controller.onCleared()
            }
        }

    @Test
    fun missingProjectionStillRequiresAdministratorHandover() =
        runWithMainLoop {
            val fixture =
                fixture(
                    missingProjection = MissingProjection.JOINED,
                    groupRecord = group().copy(admins = listOf(ACCOUNT_ID)),
                )
            val controller = fixture.seededChatsController()
            try {
                val candidate = controller.prepareChatListDeparture(GROUP_ID).single()
                assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertTrue(fixture.calls.order.isEmpty())
                assertTrue(controller.transferAdminThenDeleteFromChatList(GROUP_ID, candidate))
                assertEquals(listOf("promote", "demote", "leave", "delete"), fixture.calls.order)
            } finally {
                controller.onCleared()
            }
        }

    @Test
    fun missingProjectionWithUnavailableRosterPreservesHistory() =
        runWithMainLoop {
            val fixture = fixture(missingProjection = MissingProjection.JOINED, failRosterRead = true)
            val controller = fixture.seededChatsController()
            try {
                assertTrue(runCatching { controller.prepareChatListDeparture(GROUP_ID) }.isFailure)
                assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertTrue(fixture.calls.order.isEmpty())
            } finally {
                controller.onCleared()
            }
        }

    @Test
    fun exactNativeAbsenceAllowsCleanupWithoutRepeatedLeave() =
        runWithMainLoop {
            val fixture = fixture(missingProjection = MissingProjection.UNKNOWN_GROUP)
            val controller = fixture.seededChatsController()
            try {
                assertTrue(controller.prepareChatListDeparture(GROUP_ID).isEmpty())
                assertTrue(controller.leaveAndDeleteFromChatList(GROUP_ID))
                // Exact native absence retires the projection without replaying a destructive command.
                assertTrue(fixture.calls.order.isEmpty())
                settleMain()
                assertTrue(controller.items.isEmpty())
                assertFalse(fixture.appState.localGroupDeleteCleanupJournal.hasPending())
            } finally {
                controller.onCleared()
            }
        }

    @Test
    fun unknownGroupForAnotherTargetNeverAuthorizesDeletion() =
        runWithMainLoop {
            val fixture = fixture(missingProjection = MissingProjection.WRONG_GROUP)
            val controller = fixture.seededChatsController()
            try {
                assertTrue(runCatching { controller.prepareChatListDeparture(GROUP_ID) }.isFailure)
                assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertTrue(fixture.calls.order.isEmpty())
            } finally {
                controller.onCleared()
            }
        }

    private enum class MissingProjection {
        NONE,
        JOINED,
        UNKNOWN_GROUP,
        WRONG_GROUP,
        ;

        val returnsUnknownGroup get() = this == UNKNOWN_GROUP || this == WRONG_GROUP
    }

    /** Creates one isolated app/runtime pair with controllable native leave and delete commits. */
    private fun fixture(
        failLeave: Boolean = false,
        failDelete: Boolean = false,
        deleteTransportFailures: Int = 0,
        commitBeforeTransportFailure: Boolean = false,
        failDraftDelete: Boolean = false,
        failRosterRead: Boolean = false,
        sendResult: () -> SendSummaryFfi = ::successfulSendSummary,
        attachConversationController: Boolean = true,
        leaveConfirmed: Boolean = true,
        soleMember: Boolean = false,
        leaveResultHook: () -> Unit = {},
        groupRecord: AppGroupRecordFfi = group(),
        missingProjection: MissingProjection = MissingProjection.NONE,
    ): LifecycleFixture {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appState =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(LifecycleDraftPersistence),
                accountIdHexResolver = { ACCOUNT_ID },
                accounts = listOf(account()),
                activeAccountRef = ACCOUNT_REF,
                messageDraftRepository = draftRepository(failDraftDelete),
            )
        val calls = LifecycleCalls()
        val marmot =
            lifecycleMarmot(
                failLeave,
                failDelete,
                deleteTransportFailures,
                commitBeforeTransportFailure,
                calls,
                sendResult,
                leaveConfirmed,
                soleMember,
                leaveResultHook,
                groupRecord,
                failRosterRead,
                missingProjection,
            )
        WhiteNoiseAppState::class.java
            .getDeclaredField("marmotRuntime")
            .apply { isAccessible = true }
            .set(appState, AppMarmotRuntime(rootPath = "test", marmot = marmot))
        val conversationController = ConversationController(appState = appState, initialGroup = groupRecord)
        if (attachConversationController) appState.attachConversationController(conversationController)
        return LifecycleFixture(appState, calls, conversationController, groupRecord)
    }

    /** Retains one manual expansion and returns the exact value expected after a failed commit. */
    private fun retainExpansion(
        appState: WhiteNoiseAppState,
        groupIdHex: String = GROUP_ID,
        draftGeneration: Long = 1L,
    ): RetainedComposerExpansion =
        RetainedComposerExpansion(RetainedComposerExpansionMode.Manual, 240f).also { preference ->
            appState.composerExpansionStateRetention.update(
                accountRef = ACCOUNT_REF,
                groupIdHex = groupIdHex,
                preference = preference,
                draftGeneration = draftGeneration,
            )
        }

    /**
     * Implements only the native lifecycle calls exercised by these production controller paths,
     * one scripted branch per Marmot call the send path makes.
     */
    @Suppress("UNCHECKED_CAST", "CyclomaticComplexMethod")
    private fun lifecycleMarmot(
        failLeave: Boolean,
        failDelete: Boolean,
        deleteTransportFailures: Int,
        commitBeforeTransportFailure: Boolean,
        calls: LifecycleCalls,
        sendResult: () -> SendSummaryFfi,
        leaveConfirmed: Boolean,
        soleMember: Boolean,
        leaveResultHook: () -> Unit,
        groupRecord: AppGroupRecordFfi,
        failRosterRead: Boolean,
        missingProjection: MissingProjection,
    ): MarmotInterface {
        var localGroupPresent = true
        var left = false
        val projection = LifecycleGroupProjection(groupRecord, soleMember, failRosterRead, missingProjection)
        return Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, arguments ->
            when (method.name.substringBefore('-')) {
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                "selectedMessageDraft" -> SelectedMessageDraftFfi(emptyDraftRevision, calls.selectedDraft)
                "localSendStatus" -> calls.localSendStatusReads.incrementAndGet().let { null }
                "sendTextWithClientToken" -> tokenTextSend(arguments, calls, sendResult)
                "sendText" -> calls.legacySend.incrementAndGet().let { countedSendResult(calls, sendResult) }
                "groupMembers" -> if (soleMember) members().take(1) else members()
                "groupRoster" -> lifecycleGroupRoster(groupRecord, calls.leave.get() > 0)
                "groupDetails", "promoteAdminDetailed", "selfDemoteAdminDetailed", "groupManagementState" ->
                    lifecycleAdminCommand(method.name.substringBefore('-'), projection, calls, arguments)
                "listMedia" -> emptyList<Any>()
                "catchUpAccounts" -> Unit
                "chatListRow" -> lifecycleProjectionRow(projection, calls, localGroupPresent, left, arguments)
                "chatList" -> readLifecycleChatRows(calls, localGroupPresent, left)
                "leaveGroup" -> {
                    calls.order.add("leave")
                    calls.leave.incrementAndGet()
                    if (failLeave) {
                        failNativeCall(arguments, IllegalStateException("leave rejected"))
                    } else {
                        left = leaveConfirmed
                        leaveResultHook()
                        successfulSendSummary().copy(messageIds = listOf("leave-commit"))
                    }
                }
                "deleteGroupLocal" -> {
                    calls.order.add("delete")
                    val attempt = calls.delete.incrementAndGet()
                    if (failDelete) {
                        failNativeCall(arguments, IllegalStateException("delete rejected"))
                    } else if (attempt <= deleteTransportFailures) {
                        if (commitBeforeTransportFailure) localGroupPresent = false
                        failNativeCall(arguments, MarmotKitException.TransportClosed())
                    } else {
                        localGroupPresent = false
                        true
                    }
                }
                "forgetGroupLocal" -> {
                    calls.order.add("forget")
                    localGroupPresent = false
                    true
                }
                "toString" -> "ComposerExpansionLifecycleMarmotFake"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === arguments?.firstOrNull()
                else -> throw UnsupportedOperationException("Unexpected Marmot call: ${method.name}")
            }
        } as MarmotInterface
    }

    private fun lifecycleGroupRoster(
        group: AppGroupRecordFfi,
        leaveAccepted: Boolean,
    ) = conversationTimelineGroupRoster().copy(
        groupIdHex = group.groupIdHex,
        selfMembership = if (leaveAccepted) SelfMembershipFfi.LEFT else group.selfMembership,
    )

    private fun readLifecycleChatRows(
        calls: LifecycleCalls,
        present: Boolean,
        left: Boolean,
    ): List<ChatListRowFfi> {
        calls.chatList.incrementAndGet()
        return lifecycleChatRows(present, left)
    }

    private class LifecycleGroupProjection(
        var group: AppGroupRecordFfi,
        val soleMember: Boolean,
        val failRosterRead: Boolean,
        val missing: MissingProjection,
    )

    private fun lifecycleAdminCommand(
        method: String,
        projection: LifecycleGroupProjection,
        calls: LifecycleCalls,
        arguments: Array<out Any?>?,
    ): Any =
        when (method) {
            "groupManagementState" -> lifecycleGroupMutation(projection.group, projection.soleMember).managementState
            "groupDetails" -> {
                if (projection.missing.returnsUnknownGroup) {
                    val target = if (projection.missing == MissingProjection.UNKNOWN_GROUP) GROUP_ID else OTHER_GROUP
                    failNativeCall(arguments, MarmotKitException.UnknownGroup(target))
                } else if (projection.failRosterRead) {
                    failNativeCall(arguments, IllegalStateException("roster unavailable"))
                } else {
                    lifecycleGroupDetails(projection.group, projection.soleMember)
                }
            }
            "promoteAdminDetailed" -> {
                calls.order.add("promote")
                projection.group = projection.group.copy(admins = projection.group.admins + (arguments!![2] as String))
                lifecycleGroupMutation(projection.group, projection.soleMember)
            }
            else -> {
                calls.order.add("demote")
                projection.group =
                    projection.group.copy(
                        admins = projection.group.admins.filterNot { it == ACCOUNT_ID },
                    )
                lifecycleGroupMutation(projection.group, projection.soleMember)
            }
        }

    private fun lifecycleProjectionRow(
        projection: LifecycleGroupProjection,
        calls: LifecycleCalls,
        present: Boolean,
        left: Boolean,
        arguments: Array<out Any?>?,
    ): ChatListRowFfi? {
        calls.chatListRow.incrementAndGet()
        calls.onChatListRow()
        return if (projection.missing != MissingProjection.NONE && !left) {
            null
        } else {
            lifecycleChatRows(present, left)
                .firstOrNull { it.groupIdHex == arguments?.get(1) }
                ?.copy(
                    selfMembership = if (left) SelfMembershipFfi.LEFT else projection.group.selfMembership,
                    leaveRequestPending = projection.group.leaveRequestPending,
                    leaveRequestedAtMs = projection.group.leaveRequestedAtMs,
                    leaveBlocked = projection.group.leaveBlocked,
                )
        }
    }

    private fun acceptedTextSend(
        arguments: Array<out Any?>?,
        summary: SendSummaryFfi,
    ): LocalSendAcceptanceFfi =
        LocalSendAcceptanceFfi(
            clientToken = arguments!![3] as String,
            messageIdHex = summary.messageIds.single(),
        )

    /** Scripts token admissions: the configured leading attempts close the transport, later ones are accepted. */
    private fun tokenTextSend(
        arguments: Array<out Any?>?,
        calls: LifecycleCalls,
        sendResult: () -> SendSummaryFfi,
    ): Any {
        calls.sendTokens += arguments!![3] as String
        return if (calls.tokenSend.incrementAndGet() <= calls.tokenSendTransportFailures) {
            failNativeCall(arguments, MarmotKitException.TransportClosed())
        } else {
            acceptedTextSend(arguments, countedSendResult(calls, sendResult))
        }
    }

    private fun countedSendResult(
        calls: LifecycleCalls,
        sendResult: () -> SendSummaryFfi,
    ): SendSummaryFfi {
        calls.send.incrementAndGet()
        return sendResult()
    }

    /** Completes one reflected suspend call with the requested native failure. */
    @Suppress("UNCHECKED_CAST")
    private fun failNativeCall(
        arguments: Array<out Any?>?,
        failure: Throwable,
    ): Any {
        (arguments!!.last() as Continuation<Any?>).resumeWithException(failure)
        return COROUTINE_SUSPENDED
    }

    private fun lifecycleChatRows(
        present: Boolean,
        left: Boolean,
    ): List<ChatListRowFfi> =
        if (present) {
            listOf(groupRow().copy(selfMembership = if (left) SelfMembershipFfi.LEFT else SelfMembershipFfi.MEMBER))
        } else {
            emptyList()
        }

    /** Creates a signed-in local account matching the self member returned by the native fixture. */
    private fun account() =
        AccountSummaryFfi(
            label = ACCOUNT_REF,
            accountIdHex = ACCOUNT_ID,
            localSigning = true,
            externalSigning = false,
            signedOut = false,
            running = true,
            unlinked = false,
        )

    private fun lifecycleGroupMutation(
        group: AppGroupRecordFfi,
        soleMember: Boolean,
    ) = GroupMutationResultFfi(
        summary = successfulSendSummary(),
        details = lifecycleGroupDetails(group, soleMember),
        managementState =
            GroupManagementStateFfi(
                myAccountIdHex = ACCOUNT_ID,
                isSelfAdmin = ACCOUNT_ID in group.admins,
                isLastAdmin = group.admins == listOf(ACCOUNT_ID),
                canInvite = ACCOUNT_ID in group.admins,
                canLeave = ACCOUNT_ID !in group.admins,
                requiresSelfDemoteBeforeLeave = ACCOUNT_ID in group.admins,
                leaveRequestPending = false,
                leaveRequestedAtMs = null,
                leaveBlocked = false,
                canCancelLeave = false,
                lifecycleState = GroupLifecycleStateFfi.STABLE,
                disbandingEnabled = false,
                disbanding = false,
                canEnableDisbanding = false,
                canDisband = false,
                disbandingBlockers = emptyList(),
                disbandRequest = null,
                memberActions = emptyList(),
            ),
    )

    /** Authoritative native details agree on roles, local identity and MLS member count. */
    private fun lifecycleGroupDetails(
        groupRecord: AppGroupRecordFfi,
        soleMember: Boolean,
    ): GroupDetailsFfi {
        val roster = if (soleMember) members().take(1) else members()
        return GroupDetailsFfi(
            group = groupRecord,
            members =
                roster.map { member ->
                    GroupMemberDetailsFfi(
                        memberIdHex = member.memberIdHex,
                        account = member.account,
                        local = member.local,
                        isAdmin = member.memberIdHex in groupRecord.admins,
                        isSelf = member.memberIdHex == ACCOUNT_ID,
                        npub = "npub-${member.memberIdHex}",
                        displayName = null,
                    )
                },
            mlsState =
                AppGroupMlsStateFfi(
                    groupIdHex = GROUP_ID,
                    protocolProfile = AppProtocolProfileFfi.LEGACY,
                    lifecycleState = GroupLifecycleStateFfi.STABLE,
                    epoch = 0uL,
                    memberCount = roster.size.toUInt(),
                    unrecoverable = false,
                    requiredAppComponents = emptyList(),
                    disbandingEnabled = false,
                    disbanding = false,
                    disbandingBlockers = emptyList(),
                    disbandRequest = null,
                ),
        )
    }

    /** Supplies a non-sole-member roster so leave uses the real remote commit path. */
    private fun members() =
        listOf(
            AppGroupMemberRecordFfi(memberIdHex = ACCOUNT_ID, account = ACCOUNT_REF, local = true),
            AppGroupMemberRecordFfi(memberIdHex = PEER_ID, account = null, local = false),
        )

    /** Wraps an injected repository whose successful draft delete cannot invoke Marmot. */
    private fun draftRepository(failDelete: Boolean = false) =
        MessageDraftRepository(
            gateway =
                if (failDelete) {
                    object : MessageDraftGateway by EmptyDraftGateway {
                        override fun read(
                            accountRef: String,
                            groupIdHex: String,
                        ): MessageDraftFfi =
                            EmptyDraftGateway.save(
                                accountRef,
                                groupIdHex,
                                "persisted draft",
                                null,
                                emptyList(),
                            )

                        override fun delete(
                            accountRef: String,
                            groupIdHex: String,
                        ): Unit = throw IllegalStateException("draft deletion rejected")
                    }
                } else {
                    EmptyDraftGateway
                },
            editorSessions = EditorSessionStore(LifecycleEditorStrings),
            ioDispatcher = Dispatchers.Unconfined,
        )

    /** Holds the production state and seeds one real chat-list controller route. */
    private class LifecycleFixture(
        val appState: WhiteNoiseAppState,
        val calls: LifecycleCalls,
        val conversationController: ConversationController,
        val groupRecord: AppGroupRecordFfi,
    ) {
        /** Seeds the actual chat-list projection required by its leave and delete actions. */
        fun seededChatsController(): ChatsController =
            ChatsController(
                appState = appState,
                initialAccountRef = ACCOUNT_REF,
                memberSnapshotLoader = { _, _ -> emptyList() },
            ).also { controller ->
                controller.setChatListVisible(false)
                controller.applyChatListRow(groupRow())
                controller.applyLocalGroupUpdate(groupRecord)
                controller.setChatListVisible(true)
            }
    }

    /** Counts authoritative native mutations so false results cannot pass via an earlier guard. */
    private class LifecycleCalls {
        var selectedDraft: SelectedMessageDraftContentFfi? = null
        var onChatListRow: () -> Unit = {}
        val order = mutableListOf<String>()
        val send = AtomicInteger()
        val tokenSend = AtomicInteger()
        val legacySend = AtomicInteger()
        var tokenSendTransportFailures = 0
        val sendTokens = mutableListOf<String>()
        val localSendStatusReads = AtomicInteger()
        val leave = AtomicInteger()
        val delete = AtomicInteger()
        val chatList = AtomicInteger()
        val chatListRow = AtomicInteger()
    }

    private companion object {
        const val ACCOUNT_REF = "account-a"
        val ACCOUNT_ID = "a1".repeat(32)
        val PEER_ID = "b2".repeat(32)
        const val GROUP_ID = "group-a"
        const val OTHER_GROUP = "group-b"
        const val REPLY_MESSAGE_ID = "reply-message"

        /** Builds the one stable group used by both leave and delete controller routes. */
        fun group() =
            AppGroupRecordFfi(
                selfMembership = SelfMembershipFfi.MEMBER,
                groupIdHex = GROUP_ID,
                protocolProfile = AppProtocolProfileFfi.LEGACY,
                profilePresent = false,
                endpoint = "endpoint",
                name = "Group",
                description = "",
                admins = listOf(PEER_ID),
                relays = emptyList(),
                nostrGroupIdHex = "nostr-group",
                avatarUrl = null,
                avatarDim = null,
                avatarThumbhash = null,
                imageHashHex = null,
                encryptedMedia = encryptedMedia(),
                archived = false,
                pendingConfirmation = false,
                unrecoverable = false,
                welcomerAccountIdHex = null,
                viaWelcomeMessageIdHex = null,
                disappearingMessageSecs = 0uL,
                leaveRequestPending = false,
                leaveRequestedAtMs = null,
                leaveBlocked = false,
                disbanding = false,
                disbanded = false,
                disbandRequest = null,
            )

        /** Mirrors the stable row consumed by the production chat-list mutation methods. */
        fun groupRow() =
            ChatListRowFfi(
                selfMembership = SelfMembershipFfi.MEMBER,
                unreadMentionCount = 0uL,
                unreadMention = false,
                groupIdHex = GROUP_ID,
                archived = false,
                pendingConfirmation = false,
                title = "Group",
                groupName = "Group",
                avatarUrl = null,
                avatar = null,
                lastMessage = null,
                unreadCount = 0uL,
                hasUnread = false,
                firstUnreadMessageIdHex = null,
                lastReadMessageIdHex = null,
                lastReadTimelineAt = null,
                conversationCreatedAt = 1uL,
                activitySortAt = 1uL,
                updatedAt = 1uL,
                leaveRequestPending = false,
                leaveRequestedAtMs = null,
                leaveBlocked = false,
                manuallyMarkedUnread = false,
                conversationKind = ChatConversationKindFfi.GROUP,
                muted = false,
                mutedUntilMs = null,
                pinned = false,
                pinnedPosition = null,
                lifecycleState = GroupLifecycleStateFfi.STABLE,
                disbanding = false,
                disbandRequest = null,
            )

        /** Supplies the encrypted-media component required by current group records. */
        fun encryptedMedia() =
            AppGroupEncryptedMediaComponentFfi(
                componentId = 0x8008u,
                component = "marmot.group.encrypted-media.v1",
                required = true,
                version = EncryptedMediaVersionFfi.V1,
                mediaFormat = "encrypted-media-v1",
                allowedLocatorKinds = listOf("blossom-v1"),
                defaultBlobEndpoints =
                    listOf(
                        AppBlobEndpointFfi(
                            locatorKind = "blossom-v1",
                            baseUrl = "https://blossom.example",
                        ),
                    ),
            )
    }
}

/** Empty draft gateway keeps lifecycle tests focused on group commit ordering. */
private object EmptyDraftGateway : MessageDraftGateway {
    /** Reports no MDK draft before group removal. */
    override fun read(
        accountRef: String,
        groupIdHex: String,
    ): MessageDraftFfi? = null

    /** Echoes a requested draft for interface completeness; lifecycle tests never call this path. */
    override fun save(
        accountRef: String,
        groupIdHex: String,
        content: String,
        replyToMessageIdHex: String?,
        mediaAttachments: List<MessageDraftAttachmentFfi>,
    ) = MessageDraftFfi(
        groupIdHex = groupIdHex,
        content = content,
        replyToMessageIdHex = replyToMessageIdHex,
        mediaAttachments = mediaAttachments,
        createdAtMs = 0L,
        updatedAtMs = 0L,
    )

    /** Accepts the production pre-removal draft cleanup. */
    override fun delete(
        accountRef: String,
        groupIdHex: String,
    ) = Unit

    /** Reports no draft summaries outside the removed conversation. */
    override fun summaries(accountRef: String): List<MessageDraftSummaryFfi> = emptyList()
}

/** Empty in-memory persistence avoids test coupling to encrypted editor storage. */
private object LifecycleEditorStrings : EditorStringStore {
    /** Starts without any retained editor sessions. */
    override fun readAll(): Map<String, String> = emptyMap()

    /** Accepts the empty replacement set used during lifecycle cleanup. */
    override fun replaceAll(values: Map<String, String>): Boolean = true

    /** Clears the already-empty fixture store. */
    override fun clear() = Unit
}

/** Empty legacy persistence keeps this lifecycle suite independent of disk state. */
private object LifecycleDraftPersistence : DraftPersistence {
    /** Starts without legacy lifecycle drafts. */
    override fun read(): Map<String, String> = emptyMap()

    /** Ignores legacy writes while the in-memory draft store remains observable. */
    override fun write(
        key: String,
        value: String?,
    ) = Unit
}

/** MDK 0.10.0 sends read the selected draft first; these cases have none, so the direct send path is taken. */
private val emptyDraftRevision: MessageDraftRevisionFfi by lazy {
    val unsafeClass = Class.forName("sun.misc.Unsafe")
    val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
    val unsafe = field.get(null)
    unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, MessageDraftRevisionFfi::class.java)
        as MessageDraftRevisionFfi
}
