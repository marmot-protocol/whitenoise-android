package dev.ipf.whitenoise.android.state

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SelectedMessageDraftAttachmentFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Verifies detached dictation sends and retained composer geometry across their dispatch and commit boundaries. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
internal class ComposerExpansionDestructiveLifecycleTest : ComposerExpansionDestructiveLifecycleFixture() {
    private fun LifecycleFixture.seedTyped(text: String = "typed"): ConversationDictationSendRequest {
        appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue(text))
        return dictationRequest(appState, text)
    }

    @Suppress("MaxLineLength") // ktlint keeps this one-line body; detekt caps lines at 120.
    private suspend fun LifecycleFixture.send(req: ConversationDictationSendRequest) = appState.sendDictationTranscriptIfOriginUnchanged(req)

    private fun LifecycleFixture.draft() = appState.draftFor(ACCOUNT_REF, GROUP_ID)

    private fun LifecycleFixture.sends() = calls.send.get()

    private suspend fun LifecycleFixture.assertRejectedPreservingDraftAndExpansion(
        request: ConversationDictationSendRequest,
        expectedSends: Int? = 0,
        expectedDraft: String = "typed",
        draftGeneration: Long = request.expectedDraftRevision,
    ) {
        val retained = retainExpansion(appState, draftGeneration = draftGeneration)
        assertFalse(send(request))
        if (expectedSends != null) assertEquals(expectedSends, sends())
        assertEquals(expectedDraft, draft())
        assertEquals(retained, expansion(GROUP_ID))
    }

    @Test
    fun acceptedDictationSendClearsOnlyItsOriginDraftAndGeometry() =
        runBlocking {
            val fixture = fixture()
            val request = fixture.seedTyped()
            retainExpansion(fixture.appState, draftGeneration = request.expectedDraftRevision)
            val other = retainExpansion(fixture.appState, OTHER_GROUP)
            assertTrue(fixture.send(request))
            assertEquals(1, fixture.sends())
            assertTrue(fixture.draft().isNullOrEmpty())
            assertNull(fixture.expansion(GROUP_ID))
            assertEquals(other, fixture.expansion(OTHER_GROUP))
        }

    @Test
    fun detachedNonReplyDictationSendUsesTheProcessTransport() =
        runBlocking {
            val fixture = fixture(attachConversationController = false)
            var pendingCallbacks = 0
            val request = fixture.seedTyped().copy(onPendingShown = { pendingCallbacks += 1 })
            retainExpansion(fixture.appState, draftGeneration = request.expectedDraftRevision)
            assertTrue(fixture.send(request))
            assertEquals(1, fixture.sends())
            assertEquals(1, pendingCallbacks)
            assertTrue(fixture.draft().isNullOrEmpty())
            assertNull(fixture.expansion(GROUP_ID))
        }

    @Test
    fun detachedDictationWithStagedMediaRejectsBeforeTransport() =
        runBlocking {
            val fixture = fixture(attachConversationController = false)
            val none = emptyList<Double>()
            val pic = SelectedMessageDraftAttachmentFfi("photo", "photo.jpg", "image/jpeg", 1uL, null, null, null, none)
            fixture.calls.selectedDraft = SelectedMessageDraftContentFfi(GROUP_ID, "", null, listOf(pic), 1L, 1L)
            var rejected = 0
            val request = fixture.seedTyped().copy(onDispatchRejectedBeforeTransport = { rejected++ })
            assertFalse(fixture.send(request))
            assertEquals(1, rejected)
            assertEquals(0, fixture.sends())
            assertEquals("typed", fixture.draft())
        }

    @Test
    fun detachedDictationReleasesAtDurableLocalAdmission() =
        runBlocking {
            val fixture = fixture(attachConversationController = false)
            val settled = mutableListOf<Boolean>()
            val request = fixture.seedTyped().copy(onTextSendSettled = { settled += it })
            assertTrue(fixture.send(request))
            assertEquals(1, fixture.calls.tokenSend.get())
            assertEquals(0, fixture.calls.legacySend.get())
            assertEquals(listOf(true), settled)
        }

    @Test
    fun detachedDictationRetryReusesItsTokenAndProbesFirst() =
        runBlocking {
            val fixture = fixture(attachConversationController = false)
            fixture.calls.tokenSendTransportFailures = 1
            val settled = mutableListOf<Boolean>()
            val request = fixture.seedTyped().copy(onTextSendSettled = { settled += it })
            assertTrue(fixture.send(request))
            assertEquals(2, fixture.calls.tokenSend.get())
            val tokens = fixture.calls.sendTokens
            assertEquals(listOf(tokens.first(), tokens.first()), tokens)
            assertEquals(2, fixture.calls.localSendStatusReads.get())
            assertEquals(0, fixture.calls.legacySend.get())
            assertEquals(listOf(true), settled)
            assertTrue(fixture.draft().isNullOrEmpty())
        }

    @Test
    fun detachedNativeFailureStillRetainsDraftWithoutPendingCallback() =
        runBlocking {
            val fixture = fixture(sendResult = { error("native refusal") }, attachConversationController = false)
            var pending = 0
            val request = fixture.seedTyped().copy(onPendingShown = { pending += 1 })
            val retained = retainExpansion(fixture.appState, draftGeneration = request.expectedDraftRevision)
            assertTrue(runCatching { fixture.send(request) }.isFailure)
            assertEquals(1, fixture.sends())
            assertEquals(0, pending)
            assertEquals("typed", fixture.draft())
            assertEquals(retained, fixture.expansion(GROUP_ID))
        }

    @Test
    fun editOpenedBeforeOrDuringClaimRejectsDictationWithoutChangingTheEditor() =
        runBlocking {
            for (editBeforeClaim in listOf(true, false)) {
                val fixture = fixture()
                var claims = 0
                var rejections = 0
                val request =
                    fixture.seedTyped().copy(
                        beginDispatch = {
                            claims += 1
                            fixture.conversationController.editingMessageId = REPLY_MESSAGE_ID
                            true
                        },
                        onDispatchRejectedBeforeTransport = { rejections += 1 },
                    )
                if (editBeforeClaim) fixture.conversationController.editingMessageId = REPLY_MESSAGE_ID
                fixture.assertRejectedPreservingDraftAndExpansion(request)
                assertEquals(if (editBeforeClaim) 0 else 1, claims)
                assertEquals(if (editBeforeClaim) 0 else 1, rejections)
                assertEquals(REPLY_MESSAGE_ID, fixture.conversationController.editingMessageId)
            }
        }

    @Test
    fun mountedGuardRefusalReleasesClaimButPostPendingFailureDoesNot() =
        runBlocking {
            for (guardRefusal in listOf(true, false)) {
                val grp = group().copy(unrecoverable = guardRefusal)
                val fixture = fixture(groupRecord = grp, sendResult = { error("native refusal") })
                var rejections = 0
                var pending = 0
                val request =
                    fixture.seedTyped().copy(
                        onDispatchRejectedBeforeTransport = { rejections += 1 },
                        onPendingShown = { pending += 1 },
                    )
                assertFalse(fixture.send(request))
                assertEquals(if (guardRefusal) 1 else 0, rejections)
                assertEquals(if (guardRefusal) 0 else 1, pending)
                assertEquals(if (guardRefusal) 0 else 1, fixture.sends())
            }
        }

    @Test
    fun detachedOverLimitDictationIsRefusedBeforeTransport() =
        runBlocking {
            val fixture = fixture(attachConversationController = false)
            val typed = "a".repeat(8_000)
            var rejections = 0
            val request = fixture.seedTyped(typed).copy(onDispatchRejectedBeforeTransport = { rejections += 1 })
            assertFalse(fixture.send(request))
            assertEquals(0, fixture.sends())
            assertEquals(1, rejections)
            assertEquals(typed, fixture.draft())
            assertEquals(AppText.Resource(R.string.toast_message_too_long), fixture.appState.toast?.title)
        }

    @Test
    fun detachedNonReplyStaleDraftNeverClaimsOrSends() =
        runBlocking {
            val fixture = fixture(attachConversationController = false)
            val request = dictationRequest(fixture.appState)
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("newer"))
            var dispatchClaims = 0
            val staleRequest = request.copy(beginDispatch = { true.also { dispatchClaims += 1 } })
            assertFalse(fixture.send(staleRequest))
            assertEquals(0, dispatchClaims)
            assertEquals(0, fixture.sends())
            assertEquals("newer", fixture.draft())
        }

    @Test
    fun detachedReplyDictationDoesNotSendWithoutItsComposerContext() =
        runBlocking {
            val fixture = fixture(attachConversationController = false)
            var dispatchClaims = 0
            val request =
                fixture.seedTyped().copy(
                    replyToMessageIdHex = REPLY_MESSAGE_ID,
                    beginDispatch = { true.also { dispatchClaims += 1 } },
                )
            assertFalse(fixture.send(request))
            assertEquals(0, dispatchClaims)
            assertEquals(0, fixture.sends())
            assertEquals("typed", fixture.draft())
        }

    @Test
    fun nonReplyDetachAfterDispatchClaimUsesTheProcessTransport() =
        runBlocking {
            val fixture = fixture()
            val request =
                fixture.seedTyped().copy(
                    beginDispatch = {
                        fixture.appState.detachConversationController(fixture.conversationController)
                        true
                    },
                )
            assertTrue(fixture.send(request))
            assertEquals(1, fixture.sends())
        }

    private suspend fun LifecycleFixture.assertClaimRejected(
        replyId: String? = null,
        checkExpansion: Boolean = true,
        onClaim: () -> Unit,
    ) {
        var claims = 0
        var rejections = 0
        val request =
            seedTyped().copy(
                replyToMessageIdHex = replyId,
                beginDispatch = {
                    claims += 1
                    onClaim()
                    true
                },
                onDispatchRejectedBeforeTransport = { rejections += 1 },
            )
        if (checkExpansion) {
            assertRejectedPreservingDraftAndExpansion(request)
        } else {
            assertFalse(send(request))
            assertEquals(0, sends())
            assertEquals("typed", draft())
        }
        assertEquals(1, claims)
        assertEquals(1, rejections)
    }

    @Test
    fun replyDetachAfterDispatchClaimRejectsStandaloneDelivery() =
        runBlocking {
            val fixture = fixture()
            fixture.conversationController.replyingTo = timelineAppMessage(REPLY_MESSAGE_ID)
            fixture.assertClaimRejected(replyId = REPLY_MESSAGE_ID) {
                fixture.appState.detachConversationController(fixture.conversationController)
            }
        }

    @Test
    fun replacementWithoutTheCapturedReplyRejectsDispatchWhileTheOldComposerIsStillMounted() =
        runBlocking {
            val fixture = fixture()
            val replacement = ConversationController(appState = fixture.appState, initialGroup = group())
            fixture.conversationController.replyingTo = timelineAppMessage(REPLY_MESSAGE_ID)
            try {
                fixture.assertClaimRejected(replyId = REPLY_MESSAGE_ID, checkExpansion = false) {
                    fixture.appState.attachConversationController(replacement)
                }
            } finally {
                fixture.appState.detachConversationController(replacement)
                replacement.onCleared()
            }
        }

    @Test
    fun replyComposerMountedAfterDispatchClaimRejectsTheNonReplySend() =
        runBlocking {
            val fixture = fixture(attachConversationController = false)
            fixture.conversationController.replyingTo = timelineAppMessage(REPLY_MESSAGE_ID)
            try {
                fixture.assertClaimRejected {
                    fixture.appState.attachConversationController(fixture.conversationController)
                }
            } finally {
                fixture.appState.detachConversationController(fixture.conversationController)
            }
        }

    @Test
    fun terminallyRejectedDictationSendRestoresDraftAndGeometry() =
        runBlocking {
            val fixture = fixture(sendResult = { throw MarmotKitException.Publish("relay rejected event") })
            fixture.assertRejectedPreservingDraftAndExpansion(fixture.seedTyped(), expectedSends = 1)
        }

    @Test
    fun unexpectedDictationSendFailureRestoresDraftAndGeometry() =
        runBlocking {
            val fixture = fixture(sendResult = { throw IllegalStateException("send rejected") })
            fixture.assertRejectedPreservingDraftAndExpansion(fixture.seedTyped(), expectedSends = null)
        }

    @Test
    fun staleDictationOriginNeverDispatchesOrClearsGeometry() =
        runBlocking {
            val fixture = fixture()
            val request = dictationRequest(fixture.appState)
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("newer"))
            val gen = fixture.appState.composerDraftGeneration(ACCOUNT_REF, GROUP_ID)
            fixture.assertRejectedPreservingDraftAndExpansion(request, expectedDraft = "newer", draftGeneration = gen)
        }

    @Test
    fun cancelledDispatchNeverSendsOrClearsGeometry() =
        runBlocking {
            val fixture = fixture()
            fixture.assertRejectedPreservingDraftAndExpansion(fixture.seedTyped().copy(beginDispatch = { false }))
        }

    @Test
    fun acceptedDictationSendAdvancesTheDraftFenceWithoutCreatingGeometry() =
        runBlocking {
            val fixture = fixture()
            val request = fixture.seedTyped()
            val other = retainExpansion(fixture.appState, OTHER_GROUP)
            assertTrue(fixture.send(request))
            assertTrue(fixture.appState.composerDraftGeneration(ACCOUNT_REF, GROUP_ID) > request.expectedDraftRevision)
            assertTrue(fixture.draft().isNullOrEmpty())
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
            assertTrue(fixture.send(request))
            assertEquals(1, fixture.sends())
            assertEquals("newer", fixture.draft())
            assertNull(appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID))
        }

    @Test
    fun newerResizeDuringDictationSendPreservesTheNewGeometry() =
        runBlocking {
            lateinit var appState: WhiteNoiseAppState
            val newer = RetainedComposerExpansion(RetainedComposerExpansionMode.Manual, 320f)
            val fixture =
                fixture(sendResult = {
                    val gen = appState.composerDraftGeneration(ACCOUNT_REF, GROUP_ID)
                    appState.composerExpansionStateRetention.update(ACCOUNT_REF, GROUP_ID, newer, gen)
                    successfulSendSummary()
                })
            appState = fixture.appState
            val request = dictationRequest(appState)
            retainExpansion(appState, draftGeneration = request.expectedDraftRevision)
            assertTrue(fixture.send(request))
            assertEquals(1, fixture.sends())
            assertTrue(fixture.draft().isNullOrEmpty())
            assertEquals(newer, appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID))
        }

    @Test
    fun dictationSendWithStagedAttachmentsCarriesThemAndNeverSendsTextOnly() =
        runBlocking {
            val fixture = fixture()
            val captions = mutableListOf<String>()
            fixture.conversationController.stagedAttachmentSender =
                StagedAttachmentSender(hasStaged = { true }, isBusy = { false }) { caption, onResult ->
                    captions += caption
                    onResult(true)
                }
            var pendingCallbacks = 0
            val request = fixture.seedTyped().copy(onPendingShown = { pendingCallbacks += 1 })
            assertTrue(fixture.send(request))
            assertEquals(listOf("typed spoken"), captions)
            assertEquals(0, fixture.sends())
            assertEquals(1, pendingCallbacks)
        }

    @Test
    fun dictationSendRefusedByTheAttachmentShelfNeverFallsBackToTextOnly() =
        runBlocking {
            val fixture = fixture()
            var dispatches = 0
            fixture.conversationController.stagedAttachmentSender =
                StagedAttachmentSender(hasStaged = { true }, isBusy = { true }) { _, _ -> dispatches += 1 }
            var releasedClaims = 0
            val request =
                fixture.seedTyped().copy(
                    onPendingShown = { error("nothing was published") },
                    onDispatchRejectedBeforeTransport = { releasedClaims += 1 },
                )
            assertFalse(fixture.send(request))
            assertEquals(0, dispatches)
            assertEquals(0, fixture.sends())
            assertEquals(1, releasedClaims)
            assertEquals("typed", fixture.draft())
        }

    @Test
    fun dictationSendWithAnEmptyShelfStaysOnTheTextPath() =
        runBlocking {
            val fixture = fixture()
            fixture.conversationController.stagedAttachmentSender =
                StagedAttachmentSender(hasStaged = { false }, isBusy = { false }) { _, _ -> error("empty shelf") }
            assertTrue(fixture.send(fixture.seedTyped()))
            assertEquals(1, fixture.sends())
        }
}
