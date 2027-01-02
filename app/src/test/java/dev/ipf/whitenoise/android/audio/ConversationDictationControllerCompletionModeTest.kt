package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@Suppress("LargeClass") // Kept from ConversationDictationControllerTest: these cases share one controller harness.
class ConversationDictationControllerCompletionModeTest : ConversationDictationControllerHarness() {
    /** A composer edit made while speaking is part of the Send, never a reason to block it. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun explicitSendWithAChangedDraftSendsTheEditedComposer() =
        runTest {
            val sent = mutableListOf<String>()
            var notices = 0
            val f =
                fixture(
                    draft = TextFieldValue("Draft"),
                    targetValidationScope = this,
                    onSendBlocked = { notices++ },
                    sendTranscriptIfOriginUnchanged = { request ->
                        sent += request.payload
                        true
                    },
                )
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            f.controller.send()
            f.edit(key(), TextFieldValue("New draft"))
            f.platform.listener.onResult("recognized words")
            advanceUntilIdle()
            assertEquals(0, notices)
            assertTrue(f.controller.state is ConversationDictationState.Idle)
            assertEquals(listOf("New draft recognized words"), sent)
            assertEquals("", f.drafts.getValue(key()).text)
        }

    /** Explicit choices replace each other while the same recognition tail is pending. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun latestExplicitModeOwnsPendingRecognition() =
        runTest {
            for (sendLast in listOf(false, true)) {
                val sent = mutableListOf<String>()
                val f =
                    fixture(
                        draft = TextFieldValue("Draft", TextRange(5)),
                        targetValidationScope = this,
                        sendTranscriptIfOriginUnchanged = { request ->
                            request.beginDispatch().also { if (it) sent += request.payload }
                        },
                    )
                f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
                f.controller.send()
                assertTrue(f.controller.completionActionsEnabled)
                f.controller.paste()
                if (sendLast) f.controller.send()
                f.platform.listener.onResult("tail")
                advanceUntilIdle()
                assertEquals(if (sendLast) listOf("Draft tail") else emptyList<String>(), sent)
                assertEquals(if (sendLast) "" else "Draft tail", f.drafts.getValue(key()).text)
            }
        }

    /** A replaced explicit Send's asynchronous answer cannot reject an accepted Paste. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun explicitPasteRetiresExplicitSendValidation() =
        runTest {
            val validation = CompletableDeferred<ConversationDictationTargetValidation>()
            var sends = 0
            val f =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    targetValidationScope = this,
                    targetValidator = { _, _ -> validation.await() },
                    sendTranscriptIfOriginUnchanged = {
                        sends++
                        true
                    },
                )
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            runCurrent()
            f.controller.send()
            f.platform.listener.onResult("tail")
            runCurrent()
            f.controller.paste()
            assertEquals("Draft tail", f.drafts.getValue(key()).text)
            validation.complete(ConversationDictationTargetValidation.DefinitelyRemoved)
            advanceUntilIdle()
            assertEquals(0, sends)
            assertEquals("Draft tail", f.drafts.getValue(key()).text)
        }

    /** Repeated taps on the selected Send spinner reuse its held membership probe. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun repeatedSendReusesPendingValidation() =
        runTest {
            val validation = CompletableDeferred<ConversationDictationTargetValidation>()
            var checks = 0
            var sends = 0
            val f =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    targetValidationScope = this,
                    targetValidator = { _, _ ->
                        checks++
                        validation.await()
                    },
                    sendTranscriptIfOriginUnchanged = { request ->
                        request.beginDispatch().also { if (it) sends++ }
                    },
                )
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            runCurrent()
            f.controller.send()
            f.platform.listener.onResult("tail")
            runCurrent()
            repeat(20) { f.controller.send() }
            runCurrent()
            assertEquals(1, checks)
            validation.complete(ConversationDictationTargetValidation.Available)
            advanceUntilIdle()
            assertEquals(1, sends)
        }

    /** Normal Paste waits for the exact host-deferred write and never chooses Send. */
    @Test
    fun pasteDuringLockCompletesExactlyOnceAfterUnlock() {
        var locked = false
        var sends = 0
        val f =
            fixture(
                draft = TextFieldValue("Draft", TextRange(5)),
                appLocked = { locked },
                sendTranscriptIfOriginUnchanged = {
                    sends++
                    true
                },
            )
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        f.controller.paste()
        locked = true
        f.platform.listener.onResult("accepted")
        assertEquals(0, f.writes)
        assertEquals(
            ConversationDictationFailure.DraftWriteDeferred,
            (f.controller.state as ConversationDictationState.Failed).reason,
        )
        f.controller.onAppForegrounded()
        assertEquals(0, f.writes)
        locked = false
        f.controller.onAppForegrounded()
        assertEquals("Draft accepted", f.drafts.getValue(key()).text)
        assertEquals(1, f.writes)
        assertEquals(ConversationDictationState.Idle, f.controller.state)
        f.controller.onAppForegrounded()
        assertEquals(1, f.writes)
        assertEquals(0, sends)
    }

    @Test
    fun lockedPasteToADeletedReplyKeepsItsDraftRevision() {
        for (editedDuringLock in listOf(false, true)) {
            var locked = false
            var deleted = false
            val f =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    appLocked = { locked },
                    targetReplyDeleted = { it == REPLY_MESSAGE_ID && deleted },
                )
            val draft = f.drafts.getValue(key())
            f.controller.requestStart(ACCOUNT, GROUP, draft, replyToMessageIdHex = REPLY_MESSAGE_ID)
            f.controller.paste()
            locked = true
            deleted = true
            f.platform.listener.onResult("accepted")
            val failed = f.controller.state as ConversationDictationState.Failed
            assertEquals(ConversationDictationFailure.DraftWriteDeferred, failed.reason)
            assertEquals(null, failed.target.replyToMessageIdHex)
            if (editedDuringLock) f.edit(key(), TextFieldValue("New draft"))
            assertEquals(0, f.writes)

            locked = false
            f.controller.onAppForegrounded()
            f.controller.onAppForegrounded()

            assertEquals(if (editedDuringLock) "New draft" else "Draft accepted", f.drafts.getValue(key()).text)
            assertEquals(if (editedDuringLock) 0 else 1, f.writes)
        }
    }

    /** A throwing deferred retry retains the transcript without a second write or Send. */
    @Test
    fun lockedPasteRetryThrowRetainsTextWithoutFallback() {
        var locked = false
        var attempts = 0
        var sends = 0
        val f =
            fixture(
                draft = TextFieldValue("Draft", TextRange(5)),
                appLocked = { locked },
                allowDraftWrite = {
                    attempts++
                    error("write refused by host")
                },
                sendTranscriptIfOriginUnchanged = {
                    sends++
                    true
                },
            )
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        f.controller.paste()
        locked = true
        f.platform.listener.onResult("accepted")
        assertEquals(0, attempts)
        locked = false
        f.controller.onAppForegrounded()
        val failed = f.controller.state as ConversationDictationState.Failed
        assertEquals(ConversationDictationFailure.DraftWriteRefused, failed.cause)
        assertEquals(ConversationDictationFailure.Unknown, failed.reason)
        assertEquals("accepted", failed.retainedTranscript)
        assertEquals("Draft", f.drafts.getValue(key()).text)
        assertEquals(1, attempts)
        assertEquals(0, f.writes)
        repeat(2) { f.controller.onAppForegrounded() }
        assertEquals(1, attempts)
        assertEquals(0, sends)
    }

    /** Unlock cannot replace a newer editor revision with the captured deferred value. */
    @Test
    fun lockedPasteRetryPreservesInterveningEditorRevision() {
        var locked = false
        var attempts = 0
        var sends = 0
        val f =
            fixture(
                draft = TextFieldValue("Draft", TextRange(5)),
                appLocked = { locked },
                allowDraftWrite = {
                    attempts++
                    true
                },
                sendTranscriptIfOriginUnchanged = {
                    sends++
                    true
                },
            )
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        f.controller.paste()
        locked = true
        f.platform.listener.onResult("accepted")
        f.edit(key(), TextFieldValue("New editor text"))
        locked = false
        f.controller.onAppForegrounded()
        val failed = f.controller.state as ConversationDictationState.Failed
        assertEquals(ConversationDictationFailure.DraftWriteRefused, failed.cause)
        assertEquals(true, failed.draftSuperseded)
        assertEquals("accepted", failed.retainedTranscript)
        repeat(2) { f.controller.onAppForegrounded() }
        assertEquals("New editor text", f.drafts.getValue(key()).text)
        assertEquals(0, attempts)
        assertEquals(0, f.writes)
        assertEquals(0, sends)
    }

    /** Authoritative removal is a retained failure, not a promise that unlocking will fix it. */
    @Test
    fun lockedPasteRetryRejectsRemovedOriginWithoutWriting() {
        var locked = false
        var available = true
        var attempts = 0
        var sends = 0
        val f =
            fixture(
                draft = TextFieldValue("Draft", TextRange(5)),
                appLocked = { locked },
                targetAvailable = { available },
                allowDraftWrite = {
                    attempts++
                    true
                },
                sendTranscriptIfOriginUnchanged = {
                    sends++
                    true
                },
            )
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        f.controller.paste()
        locked = true
        f.platform.listener.onResult("accepted")
        available = false
        locked = false
        f.controller.onAppForegrounded()
        val failed = f.controller.state as ConversationDictationState.Failed
        assertEquals(ConversationDictationFailure.DraftWriteRefused, failed.cause)
        assertEquals(ConversationDictationFailure.Unknown, failed.reason)
        assertEquals("accepted", failed.retainedTranscript)
        repeat(2) { f.controller.onAppForegrounded() }
        assertEquals("Draft", f.drafts.getValue(key()).text)
        assertEquals(0, attempts)
        assertEquals(0, f.writes)
        assertEquals(0, sends)
    }

    /** An unlocked CAS refusal stays a real failure, rather than a claim that the host is locked. */
    @Test
    fun pasteRefusalDoesNotClaimHostDeferral() {
        val f = fixture(draft = TextFieldValue("Draft"), allowDraftWrite = { false })
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        f.controller.paste()
        f.platform.listener.onResult("accepted")
        assertEquals(
            ConversationDictationFailure.Unknown,
            (f.controller.state as ConversationDictationState.Failed).reason,
        )
        assertEquals(0, f.writes)
    }

    /** The production app-lock write fence defers recovery and unlock writes it exactly once. */
    @Test
    fun focusInterruptionDefersDraftWriteUntilAppUnlock() {
        for (pendingAudio in listOf(false, true)) {
            var locked = false
            var evaluatingUnlock = false
            val f =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    appLocked = { locked },
                    appUnlockEvaluationPending = { evaluatingUnlock },
                )
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            f.platform.listener.onResult("accepted")
            f.scheduler.advanceBy(500L)
            f.platform.pendingCallerAudio = pendingAudio
            locked = true
            f.controller.interruptForAudioFocusLoss()
            assertEquals("Draft", f.drafts.getValue(key()).text)
            assertEquals(0, f.writes)
            assertTrue(f.controller.hasUnrecoveredTranscript)
            if (pendingAudio) assertTrue(f.platform.pendingCallerAudio)
            f.controller.onAppForegrounded()
            assertEquals(0, f.writes)
            locked = false
            evaluatingUnlock = true
            f.controller.onAppForegrounded()
            assertEquals(0, f.writes)
            evaluatingUnlock = false
            f.controller.onAppForegrounded()
            assertEquals("Draft accepted", f.drafts.getValue(key()).text)
            assertEquals(1, f.writes)
            f.controller.onAppForegrounded()
            assertEquals(1, f.writes)
            if (pendingAudio) assertTrue(f.platform.pendingCallerAudio)
        }
    }

    /** Lock defers restoration of an admitted but rejected send without replaying transport. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun appLockDefersRejectedSendRestorationWithoutSendingAgain() =
        runTest {
            var locked = false
            var sends = 0
            val f =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    appLocked = { locked },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        sends++
                        assertTrue(request.reserveDispatch())
                        locked = true
                        request.onDispatchRejectedBeforeTransport()
                        request.onDispatchRejectedBeforeTransport()
                        false
                    },
                )
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            f.controller.send()
            f.platform.listener.onResult("tail")
            advanceUntilIdle()
            assertEquals("", f.drafts.getValue(key()).text)
            assertEquals(1, sends)
            locked = false
            f.controller.onAppForegrounded()
            assertEquals("Draft tail", f.drafts.getValue(key()).text)
            f.controller.onAppForegrounded()
            assertEquals(1, sends)
        }

    /** Deferring restoration never overwrites an editor revision created after the admitted clear. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun appLockDeferredRejectedSendPreservesNewerEditorRevision() =
        runTest {
            var locked = false
            var sends = 0
            val f =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    appLocked = { locked },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        sends++
                        assertTrue(request.reserveDispatch())
                        locked = true
                        request.onDispatchRejectedBeforeTransport()
                        request.onDispatchRejectedBeforeTransport()
                        false
                    },
                )
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            f.controller.send()
            f.platform.listener.onResult("tail")
            advanceUntilIdle()
            f.edit(key(), TextFieldValue("New edit", TextRange(8)))
            locked = false
            f.controller.onAppForegrounded()
            assertEquals("New edit Draft tail", f.drafts.getValue(key()).text)
            f.controller.onAppForegrounded()
            assertEquals("New edit Draft tail", f.drafts.getValue(key()).text)
            assertEquals(1, sends)
        }

    /** Focus loss and surrender use the controller's preserving path, never its Cancel action. */
    @Test
    fun focusInterruptionPreservesAcceptedTextAndRejectsLateCallbacks() {
        for (surrender in listOf(false, true)) {
            var sends = 0
            var captureClosures = 0
            val f =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    onAfterAudioCapture = { captureClosures++ },
                    sendTranscriptIfOriginUnchanged = {
                        sends++
                        true
                    },
                )
            var onChange: (Int) -> Unit = {}
            var onSurrender: () -> Unit = {}
            val lease =
                ConversationDictationAudioFocusLease(
                    requestFocus = { change, surrenderCallback ->
                        onChange = change
                        onSurrender = surrenderCallback
                        true
                    },
                    abandonFocus = {},
                    postToMain = { it() },
                    endCapture = f.controller::interruptForAudioFocusLoss,
                )
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            f.platform.listener.onResult("accepted")
            f.scheduler.advanceBy(500L)
            val playback = idleDictationPlaybackHandoff()
            val handoff =
                dev.ipf.whitenoise.android.state
                    .ConversationDictationMediaHandoff(playback, lease)
            handoff.beforeRecognition(requireNotNull(f.controller.state.target).copy(pauseOtherAudio = true))
            val capture = f.platform.session
            val closuresBeforeInterruption = captureClosures
            if (surrender) onSurrender() else onChange(android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
            assertTrue(capture.destroyed)
            assertTrue(captureClosures > closuresBeforeInterruption)
            assertTrue(capture.cancelled)
            assertFalse(f.controller.ownsMicrophone)
            assertEquals("Draft accepted", f.drafts.getValue(key()).text)
            val notice = f.controller.state as ConversationDictationState.Failed
            assertEquals(ConversationDictationFailure.Interrupted, notice.reason)
            assertTrue(notice.draftRecovered)
            assertTrue(notice.recognitionIncomplete)
            val writesAfterInterruption = f.writes
            assertEquals(0, sends)
            onChange(android.media.AudioManager.AUDIOFOCUS_LOSS)
            assertEquals("notice must not append saved text twice", writesAfterInterruption, f.writes)
            assertEquals("Draft accepted", f.drafts.getValue(key()).text)
            handoff.afterAudioCapture()
        }
    }

    /** Focus lease tests use the real handoff with idle playback and no resumable audio. */
    private fun idleDictationPlaybackHandoff() =
        dev.ipf.whitenoise.android.state.ConversationDictationPlaybackHandoff(
            ttsState = {
                dev.ipf.whitenoise.android.audio.tts.TtsState
                    .Idle()
            },
            ttsGeneration = { 0L },
            pauseTts = {},
            resumeTts = {},
            pauseVoice = { null },
            resumeVoice = { false },
        )

    /** Empty, microphone-free focus interruption still tells the user why dictation stopped. */
    @Test
    fun focusInterruptionWithoutTextOrPcmPublishesInterruptedNotice() {
        val f = fixture(draft = TextFieldValue("Draft"))
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        assertFalse(f.platform.pendingCallerAudio)
        f.controller.interruptForAudioFocusLoss()
        val notice = f.controller.state as ConversationDictationState.Failed
        assertEquals(ConversationDictationFailure.Interrupted, notice.reason)
        assertTrue(notice.recognitionIncomplete)
        assertEquals("Draft", f.drafts.getValue(key()).text)
        assertEquals(0, f.writes)
        assertFalse(f.controller.ownsMicrophone)
    }

    /** An unavailable original target cannot receive interruption text through another owner. */
    @Test
    fun focusInterruptionRespectsUnavailableOriginalTargetAndConcurrentDraft() {
        for (available in listOf(false, true)) {
            var targetAvailable = true
            var sends = 0
            val f =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    targetAvailable = { targetAvailable },
                    sendTranscriptIfOriginUnchanged = {
                        sends++
                        true
                    },
                )
            f.drafts[OTHER_ACCOUNT to OTHER_GROUP] = TextFieldValue("Other draft")
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            f.platform.listener.onResult("accepted")
            f.scheduler.advanceBy(500L)
            f.edit(key(), TextFieldValue("New draft", TextRange(9)))
            targetAvailable = available
            f.controller.interruptForAudioFocusLoss()
            assertEquals(if (available) "New draft accepted" else "New draft", f.drafts.getValue(key()).text)
            assertEquals("Other draft", f.drafts.getValue(OTHER_ACCOUNT to OTHER_GROUP).text)
            assertEquals(0, sends)
            if (!available) {
                val failed = f.controller.state as ConversationDictationState.Failed
                assertEquals(ConversationDictationFailure.Interrupted, failed.cause ?: failed.reason)
                assertEquals("accepted", failed.retainedTranscript)
                assertEquals(ACCOUNT, failed.target.accountRef)
                assertEquals(GROUP, failed.target.groupIdHex)
            }
        }
    }

    /** Unrecognized captured audio is recovery work even when accepted text is empty. */
    @Test
    fun focusInterruptionRetainsAudioWithoutAcceptedTranscript() {
        val f = fixture(draft = TextFieldValue("Draft"))
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        f.platform.pendingCallerAudio = true
        f.controller.interruptForAudioFocusLoss()
        assertTrue(f.platform.pendingCallerAudio)
        assertEquals("Draft", f.drafts.getValue(key()).text)
        assertTrue(f.controller.canRetryComposerAudio(f.controller.composerAccess(ACCOUNT, GROUP)))
    }

    /** A button press while the automatic endpoint drains its tail owns delivery, not the default. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun explicitSendOverridesAutomaticPasteWhileTailIsProcessing() =
        runTest {
            val sent = mutableListOf<String>()
            val platform =
                FakePlatform().apply {
                    pendingCallerAudio = true
                    capturedSilenceMillis = 0L
                }
            val active =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    platform = platform,
                    finishAfterSilenceMillis = { 3_000L },
                    silenceDeliveryMode = { ConversationDictationDeliveryMode.PasteIntoDraft },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        request.beginDispatch().also { if (it) sent += request.payload }
                    },
                )
            active.controller.requestStart(ACCOUNT, GROUP, active.drafts.getValue(key()))
            platform.capturedSilenceMillis = 3_000L
            active.scheduler.advanceBy(3_000L)
            assertTrue(active.controller.completionActionsEnabled)
            active.controller.send()
            platform.pendingCallerAudio = false
            platform.listener.onResult("final tail")
            advanceUntilIdle()
            assertEquals(listOf("Draft final tail"), sent)
            assertEquals("", active.drafts.getValue(key()).text)
        }

    /** A deliberate Paste must also override automatic Send before dispatch is claimed. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun explicitPasteOverridesAutomaticSendWhileTailIsProcessing() =
        runTest {
            var sends = 0
            val platform =
                FakePlatform().apply {
                    pendingCallerAudio = true
                    capturedSilenceMillis = 0L
                }
            val active =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    platform = platform,
                    finishAfterSilenceMillis = { 3_000L },
                    silenceDeliveryMode = { ConversationDictationDeliveryMode.SendOnFinish },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = {
                        sends += 1
                        true
                    },
                )
            active.controller.requestStart(ACCOUNT, GROUP, active.drafts.getValue(key()))
            platform.capturedSilenceMillis = 3_000L
            active.scheduler.advanceBy(3_000L)
            active.controller.paste()
            platform.pendingCallerAudio = false
            platform.listener.onResult("final tail")
            advanceUntilIdle()
            assertEquals(0, sends)
            assertEquals("Draft final tail", active.drafts.getValue(key()).text)
        }

    /** Explicit Paste completes locally while the automatic Send's membership probe is pending. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun explicitPasteOverridesAutomaticSendDuringAuthoritativeValidation() =
        runTest {
            val validation = CompletableDeferred<ConversationDictationTargetValidation>()
            var sends = 0
            var checks = 0
            val active =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    finishAfterSilenceMillis = { 3_000L },
                    silenceDeliveryMode = { ConversationDictationDeliveryMode.SendOnFinish },
                    targetValidationScope = this,
                    targetValidator = { _, _ ->
                        checks++
                        validation.await()
                    },
                    sendTranscriptIfOriginUnchanged = {
                        sends++
                        true
                    },
                )
            active.controller.requestStart(ACCOUNT, GROUP, active.drafts.getValue(key()))
            runCurrent()
            active.platform.listener.onResult("dictated")
            active.scheduler.advanceBy(3_000L)
            runCurrent()
            assertEquals(1, checks)
            assertTrue(active.controller.completionActionsEnabled)
            active.controller.paste()
            assertEquals("Draft dictated", active.drafts.getValue(key()).text)
            validation.complete(ConversationDictationTargetValidation.Indeterminate)
            advanceUntilIdle()
            assertEquals(0, sends)
            assertTrue(active.controller.state is ConversationDictationState.Idle)
            assertEquals("Draft dictated", active.drafts.getValue(key()).text)
        }

    /** A destroyed service's old membership probe cannot dispatch a replacement logical session. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun staleValidationCannotDispatchReplacementAfterServiceDeath() =
        runTest {
            val original = CompletableDeferred<ConversationDictationTargetValidation>()
            val retried = CompletableDeferred<ConversationDictationTargetValidation>()
            var checks = 0
            var sends = 0
            val active =
                fixture(
                    draft = TextFieldValue(""),
                    targetValidationScope = this,
                    targetValidator = { _, _ ->
                        if (checks++ == 0) original.await() else retried.await()
                    },
                    sendTranscriptIfOriginUnchanged = {
                        sends++
                        it.beginDispatch()
                    },
                )
            active.controller.requestStart(ACCOUNT, GROUP, active.drafts.getValue(key()))
            active.controller.send()
            active.platform.listener.onResult("dictated")
            runCurrent()
            val token = requireNotNull(active.controller.notificationSessionToken)
            active.controller.onDurableServiceDestroyed(token)
            assertTrue(active.controller.state is ConversationDictationState.Idle)
            active.controller.requestStart(ACCOUNT, GROUP, active.drafts.getValue(key()))
            active.scheduler.runDelay(500L)
            active.controller.send()
            active.platform.listener.onResult("new text")
            runCurrent()
            assertEquals(2, checks)
            original.complete(ConversationDictationTargetValidation.Available)
            runCurrent()
            assertEquals(0, sends)
            assertTrue(active.controller.state is ConversationDictationState.Processing)
            retried.complete(ConversationDictationTargetValidation.Available)
            advanceUntilIdle()
            assertEquals(1, sends)
            assertTrue(active.controller.state is ConversationDictationState.Idle)
        }

    @Test
    fun refusedReplyStartDoesNotPublishAnActiveSession() {
        ShadowLog.clear()
        DictationDiagnostics.activeSession = 0
        val active = fixture(draft = TextFieldValue(""), targetReplyAvailable = { false })
        assertFalse(
            active.controller.requestStart(
                ACCOUNT,
                GROUP,
                active.drafts.getValue(key()),
                replyToMessageIdHex = REPLY_MESSAGE_ID,
            ),
        )
        assertEquals(0L, DictationDiagnostics.activeSession)
        assertTrue(ShadowLog.getLogsForTag("WNDictation").none { it.msg.contains("event=session_started") })
    }

    @Test
    fun visibilityTraceEmitsOnlyOriginTransitions() {
        val active = fixture(draft = TextFieldValue(""))
        active.controller.requestStart(ACCOUNT, GROUP, active.drafts.getValue(key()))
        ShadowLog.clear()
        val lifecycle = DictationDiagnosticLifecycle()
        lifecycle.originVisibility({ active.controller }) { true }
        lifecycle.originVisibility({ active.controller }) { true }
        lifecycle.originVisibility({ active.controller }) { false }
        val entries = ShadowLog.getLogsForTag("WNDictation").mapNotNull { DictationDiagnosticSchema.fields(it.msg) }
        val changes = entries.filter { it["event"] == "origin_visibility" }
        assertEquals(listOf(true, false), changes.map { it["visible"] })
        assertTrue(changes.all { it["session"] == 1L })
    }

    @Test
    fun lateInternalCaptureClosureIsNotARejectedProviderCallback() {
        val active = fixture(draft = TextFieldValue(""), platform = FakePlatform(deferCaptureCompletion = true))
        active.controller.requestStart(ACCOUNT, GROUP, active.drafts.getValue(key()))
        active.platform.listener.onReady()
        val session = active.platform.session
        active.controller.stop()
        active.platform.listener.onResult("captured")
        ShadowLog.clear()
        session.completeCapture()
        assertTrue(ShadowLog.getLogsForTag("WNDictation").none { it.msg.contains("event=callback_rejected") })
    }

    @Test
    fun idleVisibilityHooksDoNotInitializeTheController() {
        DictationDiagnostics.activeSession = 0
        val lifecycle = DictationDiagnosticLifecycle()
        lifecycle.originVisibility({ error("Idle controller must remain lazy") }) { true }
        lifecycle.foreground { error("Idle controller must remain lazy") }
    }

    @Test
    fun processingBackgroundAndServiceLossHaveCorrelatedCausalDiagnostics() {
        ShadowLog.clear()
        val active = fixture(draft = TextFieldValue("PRIVATE_DRAFT"))
        active.controller.requestStart(ACCOUNT, GROUP, active.drafts.getValue(key()))
        active.platform.listener.onReady()
        active.controller.stop()
        active.controller.onAppBackgrounded()
        assertTrue(active.controller.state is ConversationDictationState.Processing)
        active.controller.onDurableServiceDestroyed(requireNotNull(active.controller.notificationSessionToken))
        val logs = ShadowLog.getLogsForTag("WNDictation").joinToString("\n") { it.msg }
        assertTrue(
            logs.contains(
                "event=app_visibility foreground=false durable=true phase=Processing outcome=continued session=1",
            ),
        )
        assertTrue(logs.contains("event=session_abort reason=service_destroyed accepted=true"))
        assertTrue(logs.contains("event=state_changed session=1 from=Processing to=Idle"))
        val retained = ShadowLog.getLogsForTag("WNDictation").mapNotNull { DictationDiagnosticSchema.fields(it.msg) }
        assertTrue(
            retained.any {
                it["event"] == "app_visibility" && it["phase"] == "Processing" && it["outcome"] == "continued"
            },
        )
        assertTrue(retained.any { it["event"] == "foreground_service_start" && it["requested"] == true })
        assertFalse(logs.contains("PRIVATE_DRAFT"))
        assertFalse(logs.contains(ACCOUNT))
        assertFalse(logs.contains(GROUP))
    }

    @Test
    fun processingTimeoutTraceNamesItsDeadlineAndRecoveryCause() {
        ShadowLog.clear()
        val active = fixture(draft = TextFieldValue(""))
        active.controller.requestStart(ACCOUNT, GROUP, active.drafts.getValue(key()))
        active.platform.listener.onReady()
        active.controller.stop()
        active.scheduler.runDelay(20_000L)
        val logs = ShadowLog.getLogsForTag("WNDictation").joinToString("\n") { it.msg }
        assertTrue(logs.contains("event=watchdog_fired session=1 phase=processing accepted=true"))
        assertTrue(logs.contains("event=failure_recovery failure=TimedOut"))
        assertTrue(active.controller.state is ConversationDictationState.Failed)
    }

    /** Distinguishes an audio-drain timeout from a rejected callback in diagnostic outcomes. */
    @Test
    fun callerAudioDrainAndStaleCallbackHaveDistinctDiagnosticOutcomes() {
        ShadowLog.clear()
        val active = fixture(draft = TextFieldValue(""))
        active.platform.pendingCallerAudio = true
        active.controller.requestStart(ACCOUNT, GROUP, active.drafts.getValue(key()))
        val stale = active.platform.listener
        active.platform.listener.onResult("PRIVATE_SPEECH")
        active.scheduler.runDelay(500L)
        active.controller.paste()
        active.scheduler.advanceBy(90_000L)
        active.controller.retry()
        active.scheduler.runDelay(500L)
        active.platform.listener.onReady()
        active.scheduler.runDelay(90_000L)
        stale.onResult("PRIVATE_STALE")
        val logs = ShadowLog.getLogsForTag("WNDictation").joinToString("\n") { it.msg }
        assertTrue(logs.contains("event=watchdog_fired session=1 phase=caller_audio_drain"))
        assertTrue(logs.contains("event=callback_rejected callback_session=1"))
        assertFalse(logs.contains("PRIVATE_"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun unacceptedSendRecoversTranscriptAndKeepsCapturedReply() =
        runTest {
            var dispatched: ConversationDictationSendRequest? = null
            val fixture =
                fixture(
                    draft = TextFieldValue("typed", TextRange(5)),
                    targetReplyAvailable = { true },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = {
                        dispatched = it
                        false
                    },
                )

            fixture.controller.requestStart(
                ACCOUNT,
                GROUP,
                fixture.drafts.getValue(key()),
                replyToMessageIdHex = REPLY_MESSAGE_ID,
            )
            assertEquals(
                REPLY_MESSAGE_ID,
                fixture.controller.state.target
                    ?.replyToMessageIdHex,
            )
            fixture.controller.send()
            fixture.platform.listener.onResult("reply by voice")
            advanceUntilIdle()

            assertEquals(REPLY_MESSAGE_ID, dispatched?.replyToMessageIdHex)
            assertEquals("typed reply by voice", fixture.drafts.getValue(key()).text)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        }

    @Test
    fun changedReplyIdentityRecoversTextWithoutChangingReplyOrigin() {
        var replyAvailable = true
        val fixture =
            fixture(
                draft = TextFieldValue("Keep", TextRange(4)),
                targetReplyAvailable = { replyAvailable },
            )
        fixture.controller.requestStart(
            ACCOUNT,
            GROUP,
            fixture.drafts.getValue(key()),
            replyToMessageIdHex = REPLY_MESSAGE_ID,
        )
        replyAvailable = false

        fixture.controller.paste()
        fixture.platform.listener.onResult("must remain a reply")

        assertEquals("Keep must remain a reply", fixture.drafts.getValue(key()).text)
        assertEquals(1, fixture.writes)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
    }

    @Test
    fun detachedReplyPasteRecoversTextWithoutLosingReplyFailure() {
        var replyAvailable: Boolean? = true
        val fixture =
            fixture(
                draft = TextFieldValue("Keep", TextRange(4)),
                targetReplyAvailable = { replyAvailable },
            )
        fixture.controller.requestStart(
            ACCOUNT,
            GROUP,
            fixture.drafts.getValue(key()),
            replyToMessageIdHex = REPLY_MESSAGE_ID,
        )
        replyAvailable = null

        fixture.controller.paste()
        fixture.platform.listener.onResult("must remain a reply")

        assertEquals("Keep must remain a reply", fixture.drafts.getValue(key()).text)
        assertEquals(1, fixture.writes)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
    }

    @Test
    fun nonReplyPasteRecoversTextWithoutRetargetingItsSend() {
        var replyMatches = true
        val fixture =
            fixture(
                draft = TextFieldValue("Keep", TextRange(4)),
                targetReplyAvailable = { replyMatches },
            )
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        replyMatches = false

        fixture.controller.paste()
        fixture.platform.listener.onResult("must remain standalone")

        assertEquals("Keep must remain standalone", fixture.drafts.getValue(key()).text)
        assertEquals(1, fixture.writes)
        assertEquals(
            null,
            fixture.controller.state.target
                ?.replyToMessageIdHex,
        )
    }
}
