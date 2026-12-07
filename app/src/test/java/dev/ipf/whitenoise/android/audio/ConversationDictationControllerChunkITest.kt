package dev.ipf.whitenoise.android.audio

import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Looper
import android.speech.SpeechRecognizer
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.ui.conversation.composer.ConversationDictationRecovery
import dev.ipf.whitenoise.android.ui.conversation.composer.dictationFailureAction
import dev.ipf.whitenoise.android.ui.conversation.composer.dictationFailureRecovery
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationControllerChunkITest : ConversationDictationControllerHarness() {
    /** Provider segment processing is still capture; only an accepted completion action owns a button spinner. */
    @Test
    fun providerSegmentProcessingAcceptsSendWithoutPretendingToPaste() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onReady()
        fixture.platform.listener.onEndOfSpeech()

        assertTrue(fixture.controller.captureInProgress)
        assertEquals(null, fixture.controller.processingDeliveryMode)

        fixture.controller.send()

        assertFalse(fixture.controller.captureInProgress)
        assertEquals(ConversationDictationDeliveryMode.SendOnFinish, fixture.controller.processingDeliveryMode)
    }

    /** An accepted completion action owns one continuous spinner while queued caller audio drains. */
    @Test
    fun sendSpinnerSurvivesStartingListeningAndProcessingAcrossQueuedChunks() {
        val platform = FakePlatform().apply { pendingCallerAudio = true }
        val fixture = fixture(draft = TextFieldValue(""), platform = platform)
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.controller.send()

        platform.listener.onResult("first")
        assertTrue(fixture.controller.state is ConversationDictationState.Starting)
        assertEquals(ConversationDictationDeliveryMode.SendOnFinish, fixture.controller.processingDeliveryMode)

        fixture.scheduler.runDelay(50L)
        platform.listener.onReady()
        assertTrue(fixture.controller.state is ConversationDictationState.Listening)
        assertEquals(ConversationDictationDeliveryMode.SendOnFinish, fixture.controller.processingDeliveryMode)

        platform.listener.onEndOfSpeech()
        assertTrue(fixture.controller.state is ConversationDictationState.Processing)
        assertEquals(ConversationDictationDeliveryMode.SendOnFinish, fixture.controller.processingDeliveryMode)

        platform.pendingCallerAudio = false
        platform.listener.onResult("second")
        assertEquals("first second", fixture.drafts.getValue(key()).text)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        assertEquals(null, fixture.controller.processingDeliveryMode)
    }

    @Test
    fun firstCompletionChoiceWinsAndDoesNotLeakIntoTheNextSession() {
        var sendCalls = 0
        val fixture =
            fixture(
                draft = TextFieldValue(""),
                sendTranscriptIfOriginUnchanged = {
                    sendCalls += 1
                    true
                },
            )
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.controller.paste()
        fixture.controller.send()
        fixture.platform.listener.onResult("first")
        assertEquals("first", fixture.drafts.getValue(key()).text)
        assertEquals(0, sendCalls)

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.scheduler.runDelay(500L)
        fixture.controller.send()
        fixture.controller.paste()
        fixture.platform.listener.onResult("second")
        // No delivery scope exists: preserve the chosen Send without performing the later rejected Paste.
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        assertEquals("first second", fixture.drafts.getValue(key()).text)
        fixture.controller.dismissFailure()
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.scheduler.runDelay(500L)
        fixture.controller.paste()
        fixture.controller.send()
        fixture.platform.listener.onResult("third")
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        assertEquals("first second third", fixture.drafts.getValue(key()).text)
        assertEquals(0, sendCalls)
    }

    /** Explicit Send wins over the stored paste preference and retains the immutable-origin gate. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sendActionOverridesStoredPastePreference() =
        runTest {
            val sent = mutableListOf<String>()
            val fixture =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        sent += request.payload
                        true
                    },
                )

            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.controller.send()
            fixture.platform.listener.onResult("dictated")
            advanceUntilIdle()

            assertEquals(listOf("Draft dictated"), sent)
            assertEquals("", fixture.drafts.getValue(key()).text)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun failureAfterDispatchRemainsUncertainWithoutAllowingAnotherSend() =
        runTest {
            var sends = 0
            val fixture =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        assertTrue(request.beginDispatch())
                        sends += 1
                        error("unconfirmed dispatch")
                    },
                )
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.controller.send()
            fixture.platform.listener.onResult("dictated")
            advanceUntilIdle()

            assertEquals("Draft dictated", fixture.drafts.getValue(key()).text)
            val failed = fixture.controller.state as ConversationDictationState.Failed
            assertEquals(ConversationDictationFailure.DeliveryUnknown, failed.reason)
            assertEquals("dictated", failed.retainedTranscript)
            fixture.controller.send()
            fixture.controller.paste()
            assertEquals(1, sends)
            assertEquals("Draft dictated", fixture.drafts.getValue(key()).text)
            assertFalse(fixture.controller.hasDurableSession)
            assertFalse(fixture.controller.ownsMicrophone)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cancellationBeforeDispatchPreventsAWaitingCommit() =
        runTest {
            val commitLock = CompletableDeferred<Unit>()
            var sends = 0
            val fixture =
                fixture(
                    draft = TextFieldValue("Draft"),
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        commitLock.await()
                        if (request.beginDispatch()) sends += 1
                        true
                    },
                )
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.controller.send()
            fixture.platform.listener.onResult("dictated")
            runCurrent()
            fixture.controller.cancel()
            commitLock.complete(Unit)
            advanceUntilIdle()

            assertEquals(0, sends)
            assertEquals("Draft", fixture.drafts.getValue(key()).text)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cancellationAfterDispatchCannotHideOrRepeatTheSend() =
        runTest {
            val completion = CompletableDeferred<Boolean>()
            var sends = 0
            val fixture =
                fixture(
                    draft = TextFieldValue("Draft"),
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        assertTrue(request.beginDispatch())
                        sends += 1
                        completion.await()
                    },
                )
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.controller.send()
            fixture.platform.listener.onResult("dictated")
            runCurrent()
            fixture.controller.cancel()
            fixture.controller.send()
            fixture.controller.paste()

            assertTrue(fixture.controller.deliveryInProgress)
            assertTrue(fixture.controller.blocksNewRequest)
            assertFalse(fixture.controller.completionActionsEnabled)
            completion.complete(true)
            advanceUntilIdle()
            assertEquals(1, sends)
            assertEquals("", fixture.drafts.getValue(key()).text)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        }

    /** Involuntary foreground-service loss cannot recall a send after dispatch has been claimed. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun serviceTeardownAfterDispatchDoesNotCancelTheSend() =
        runTest {
            val completion = CompletableDeferred<Boolean>()
            val fixture =
                fixture(
                    draft = TextFieldValue("Draft"),
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        assertTrue(request.beginDispatch())
                        completion.await()
                    },
                )
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            val token = requireNotNull(fixture.controller.notificationSessionToken)
            fixture.controller.send()
            fixture.platform.listener.onResult("dictated")
            runCurrent()

            assertTrue(fixture.controller.deliveryInProgress)
            fixture.controller.onDurableServiceDestroyed(token)
            assertTrue(fixture.controller.deliveryInProgress)

            completion.complete(true)
            advanceUntilIdle()

            assertEquals("", fixture.drafts.getValue(key()).text)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun dispatchTimeoutAndPreDispatchFailureBothRecoverRecognizedText() =
        runTest {
            val pending = CompletableDeferred<Boolean>()
            val timedOut =
                fixture(
                    draft = TextFieldValue("Draft"),
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        request.beginDispatch()
                        pending.await()
                    },
                )
            timedOut.controller.requestStart(ACCOUNT, GROUP, timedOut.drafts.getValue(key()))
            timedOut.controller.send()
            timedOut.platform.listener.onResult("dictated")
            advanceUntilIdle()
            assertEquals("dictated Draft", timedOut.drafts.getValue(key()).text)
            val timedOutFailure = timedOut.controller.state as ConversationDictationState.Failed
            assertEquals(ConversationDictationFailure.DeliveryUnknown, timedOutFailure.reason)
            assertEquals("dictated", timedOutFailure.retainedTranscript)
            assertFalse(timedOut.controller.hasDurableSession)
            timedOut.controller.onAppForegrounded()
            timedOut.scheduler.advanceBy(30 * 60 * 1_000L)
            assertTrue(timedOut.controller.state === timedOutFailure)
            assertFalse(timedOut.controller.hasDurableSession)

            val rejected =
                fixture(
                    draft = TextFieldValue("Draft"),
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { error("draft lookup failed before dispatch") },
                )
            rejected.controller.requestStart(ACCOUNT, GROUP, rejected.drafts.getValue(key()))
            rejected.controller.send()
            rejected.platform.listener.onResult("dictated")
            advanceUntilIdle()
            assertEquals("dictated Draft", rejected.drafts.getValue(key()).text)
            assertTrue(rejected.controller.state is ConversationDictationState.Idle)
        }

    /** Releases dictation as soon as the pending bubble is visible, without cancelling its transport. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sendOnFinishCompletesWhenThePendingBubbleIsPublished() =
        runTest {
            val sendStarted = CompletableDeferred<Unit>()
            val finishSend = CompletableDeferred<Boolean>()
            var durableStops = 0
            val fixture =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                    targetValidationScope = this,
                    stopDurableSession = { durableStops += 1 },
                    sendTranscriptIfOriginUnchanged = { request ->
                        sendStarted.complete(Unit)
                        assertTrue(request.beginDispatch())
                        request.onPendingShown()
                        finishSend.await().also(request.onTextSendSettled)
                    },
                )

            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            val sessionId = requireNotNull(fixture.controller.state.sessionId)
            ShadowLog.clear()
            fixture.controller.send()
            fixture.platform.listener.onResult("dictated")
            runCurrent()

            assertTrue(sendStarted.isCompleted)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
            assertFalse(fixture.controller.hasDurableSession)
            assertFalse(fixture.controller.ownsMicrophone)
            assertEquals(1, durableStops)
            assertEquals("", fixture.drafts.getValue(key()).text)
            assertEquals(1, fixture.controller.pendingSendRevision(ACCOUNT, GROUP))

            finishSend.complete(true)
            advanceUntilIdle()

            val sendOutcomes =
                ShadowLog
                    .getLogsForTag("WNDictation")
                    .mapNotNull { DictationDiagnosticSchema.fields(it.msg) }
                    .filter { it["event"] == "send_outcome" }
            assertEquals(listOf("pending_visible", "durably_accepted"), sendOutcomes.map { it["outcome"] })
            assertEquals(listOf(sessionId, sessionId), sendOutcomes.map { it["session"] })
            assertEquals(0L, sendOutcomes.last()["active_session"])
            assertFalse(fixture.controller.hasDurableSession)
            assertEquals(1, durableStops)
            assertEquals(1, fixture.controller.pendingSendRevision(ACCOUNT, GROUP))
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        }

    /** A rejected Send restores text immediately; an edited composer is sent once and never resent. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sendRejectionAndConcurrentDraftEditRecoverTextWithoutResending() =
        runTest {
            var sendCalls = 0
            val rejected =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = {
                        sendCalls += 1
                        false
                    },
                )
            rejected.controller.requestStart(ACCOUNT, GROUP, rejected.drafts.getValue(key()))
            rejected.controller.send()
            rejected.platform.listener.onResult("dictated")
            advanceUntilIdle()

            assertEquals(1, sendCalls)
            assertEquals("Draft dictated", rejected.drafts.getValue(key()).text)
            assertTrue(rejected.controller.state is ConversationDictationState.Idle)

            val edited =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        assertEquals("Draft dictated changed", request.payload)
                        sendCalls += 1
                        true
                    },
                )
            edited.controller.requestStart(ACCOUNT, GROUP, edited.drafts.getValue(key()))
            edited.edit(key(), TextFieldValue("Draft changed"))
            edited.controller.send()
            edited.platform.listener.onResult("dictated")
            advanceUntilIdle()

            // The edit is sent with the transcript at the remapped cursor, exactly once.
            assertEquals(2, sendCalls)
            assertEquals("", edited.drafts.getValue(key()).text)
            assertTrue(edited.controller.state is ConversationDictationState.Idle)
            edited.controller.retry()
            advanceUntilIdle()
            assertEquals(2, sendCalls)
        }

    /** A saved result needs a new ordinary composer Send; old dictation Retry cannot dispatch it. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun oldRetryCannotResendSavedComposerText() =
        runTest {
            var accepted = false
            val sent = mutableListOf<String>()
            val fixture =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        if (accepted && request.beginDispatch()) {
                            sent += request.payload
                            true
                        } else {
                            false
                        }
                    },
                )
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.controller.send()
            fixture.platform.listener.onResult("dictated")
            advanceUntilIdle()
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
            val recognizers = fixture.platform.sessions.size
            accepted = true
            fixture.controller.retry()
            advanceUntilIdle()
            fixture.controller.retry()
            assertEquals(recognizers, fixture.platform.sessions.size)
            assertTrue(sent.isEmpty())
            assertEquals("Draft dictated", fixture.drafts.getValue(key()).text)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
            assertFalse(fixture.controller.hasDurableSession)
        }

    /** A definite pre-transport rollback releases saved text to the normal composer. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun preTransportRollbackReturnsToNormalComposer() =
        runTest {
            var reject = true
            val sent = mutableListOf<String>()
            val fixture =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        assertTrue(request.beginDispatch())
                        if (reject) {
                            request.onDispatchRejectedBeforeTransport()
                            false
                        } else {
                            sent += request.payload
                            true
                        }
                    },
                )
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.controller.send()
            fixture.platform.listener.onResult("dictated")
            advanceUntilIdle()
            assertEquals("Draft dictated", fixture.drafts.getValue(key()).text)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
            reject = false
            fixture.controller.retry()
            advanceUntilIdle()
            fixture.controller.retry()
            assertTrue(sent.isEmpty())
            assertEquals("Draft dictated", fixture.drafts.getValue(key()).text)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        }

    /** A concurrent same-text mutation after rollback cannot be mistaken for this dispatch's revision. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun retryCannotAbsorbExternalGenerationDuringRollback() =
        runTest {
            var sends = 0
            lateinit var fixture: Fixture
            fixture =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    targetValidationScope = this,
                    onDraftWritten = { value ->
                        if (value.text == "Draft") fixture.edit(key(), value)
                    },
                    sendTranscriptIfOriginUnchanged = { request ->
                        sends++
                        assertTrue(request.beginDispatch())
                        request.onDispatchRejectedBeforeTransport()
                        false
                    },
                )
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.controller.send()
            fixture.platform.listener.onResult("dictated")
            advanceUntilIdle()
            fixture.controller.retry()
            advanceUntilIdle()
            assertEquals(1, sends)
            assertEquals("Draft dictated", fixture.drafts.getValue(key()).text)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
            fixture.controller.paste()
            assertEquals("Draft dictated", fixture.drafts.getValue(key()).text)
            assertEquals(1, sends)
        }

    /** Composer handoff consumes the old Send and its target-validation authority. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun oldRetryCannotReopenValidationAfterComposerHandoff() =
        runTest {
            val validation = CompletableDeferred<ConversationDictationTargetValidation>()
            var validationCalls = 0
            var sendCalls = 0
            val fixture =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    targetValidationScope = this,
                    targetValidator = { _, _ ->
                        if (++validationCalls == 1) {
                            ConversationDictationTargetValidation.Available
                        } else {
                            validation.await()
                        }
                    },
                    sendTranscriptIfOriginUnchanged = { request ->
                        ++sendCalls > 1 && request.beginDispatch()
                    },
                )
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.controller.send()
            fixture.platform.listener.onResult("dictated")
            runCurrent()
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
            fixture.controller.retry()
            runCurrent()
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
            assertFalse(fixture.controller.captureInProgress)
            assertNull(fixture.controller.processingDeliveryMode)
            assertFalse(fixture.controller.completionActionsEnabled)
            assertEquals(1, sendCalls)
            validation.complete(ConversationDictationTargetValidation.Available)
            advanceUntilIdle()
            assertEquals(1, sendCalls)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        }

    /** An editor change while Send drains is sent once with the transcript; Retry and Paste never resend. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun draftChangedWhileExplicitSendDrainsIsSentOnce() =
        runTest {
            val sent = mutableListOf<String>()
            val fixture =
                fixture(
                    draft = TextFieldValue("Draft"),
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        sent += request.payload
                        true
                    },
                )
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.controller.send()
            fixture.edit(key(), TextFieldValue("New draft"))
            fixture.platform.listener.onResult("dictated")
            advanceUntilIdle()
            assertEquals(listOf("New draft dictated"), sent)
            assertEquals("", fixture.drafts.getValue(key()).text)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
            fixture.controller.retry()
            advanceUntilIdle()
            fixture.controller.paste()
            advanceUntilIdle()
            assertEquals(listOf("New draft dictated"), sent)
            assertEquals("", fixture.drafts.getValue(key()).text)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        }

    /**
     * Media mutations advance the semantic revision even when the visible text is unchanged; the Send
     * is fenced on that newer revision, so the staged change goes out with it exactly once.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sameTextSemanticGenerationChangeIsSentOnceAtItsNewRevision() =
        runTest {
            val fenced = mutableListOf<Pair<Long, String>>()
            val fixture =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        fenced += request.expectedDraftRevision to request.payload
                        true
                    },
                )
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.controller.send()
            fixture.edit(key(), TextFieldValue("Draft", TextRange(5)))
            fixture.platform.listener.onResult("dictated")
            advanceUntilIdle()
            fixture.controller.retry()
            advanceUntilIdle()
            fixture.controller.paste()
            advanceUntilIdle()
            assertEquals(listOf(1L to "Draft dictated"), fenced)
            assertEquals("", fixture.drafts.getValue(key()).text)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        }

    /** Verifies cancellation invalidates queued validation and prevents a later automatic send. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cancelledSessionCannotDispatchAQueuedAutoSend() =
        runTest {
            var sendCalls = 0
            val fixture =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = {
                        sendCalls += 1
                        true
                    },
                )
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.controller.send()
            fixture.platform.listener.onResult("dictated")

            fixture.controller.cancel()
            advanceUntilIdle()

            assertEquals(0, sendCalls)
            assertEquals("Draft", fixture.drafts.getValue(key()).text)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        }

    @Test
    fun unavailableProviderAndPermanentPermissionDenialAreDeterministic() {
        val unavailable = fixture(draft = TextFieldValue(""), platform = FakePlatform(available = false))
        unavailable.controller.requestStart(ACCOUNT, GROUP, unavailable.drafts.getValue(key()))
        assertEquals(
            ConversationDictationFailure.ProviderUnavailable,
            (unavailable.controller.state as ConversationDictationState.Failed).reason,
        )

        val denied = fixture(draft = TextFieldValue(""), platform = FakePlatform(hasPermission = false))
        denied.controller.requestStart(ACCOUNT, GROUP, denied.drafts.getValue(key()))
        denied.controller.onPermissionResult(granted = false, permanentlyDenied = true)
        assertEquals(
            ConversationDictationFailure.PermissionPermanentlyDenied,
            (denied.controller.state as ConversationDictationState.Failed).reason,
        )
    }

    @Test
    fun microphoneLeaseRejectsConcurrentCaptureAndReleasesExactlyOnce() {
        var available = false
        var releases = 0
        val fixture =
            fixture(
                draft = TextFieldValue(""),
                tryAcquireMicrophone = { available },
                releaseMicrophone = { releases += 1 },
            )

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        assertEquals(
            ConversationDictationFailure.MicrophoneInUse,
            (fixture.controller.state as ConversationDictationState.Failed).reason,
        )
        assertEquals(0, releases)

        available = true
        fixture.controller.retry()
        val listener = fixture.platform.listener
        fixture.controller.cancel()
        fixture.controller.cancel()
        listener.onError(ConversationDictationFailure.Unknown)

        assertEquals(1, releases)
        assertEquals(1, fixture.platform.session.cancelCalls)
        assertEquals(1, fixture.platform.session.destroyCalls)
    }

    @Test
    fun watchdogBoundsStartingListeningAndProcessing() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))

        fixture.scheduler.runLatest()

        assertEquals(
            ConversationDictationFailure.TimedOut,
            (fixture.controller.state as ConversationDictationState.Failed).reason,
        )
        assertTrue(fixture.platform.session.cancelled)

        fixture.controller.retry()
        fixture.scheduler.runDelay(500L)
        fixture.platform.listener.onReady()
        fixture.scheduler.runLatest()
        assertTrue(fixture.controller.state is ConversationDictationState.Processing)
        assertTrue(fixture.platform.session.stopped)

        fixture.scheduler.runLatest()
        assertEquals(
            ConversationDictationFailure.TimedOut,
            (fixture.controller.state as ConversationDictationState.Failed).reason,
        )
    }

    /** Verifies a configured automatic session still bounds a broken rapid empty-generation loop. */
    @Test
    fun repeatedNoSpeechCallbacksStopAfterABoundedNumberOfRestarts() {
        val fixture =
            fixture(
                draft = TextFieldValue(""),
                finishAfterSilenceMillis = { 3_000L },
            )
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))

        repeat(2) {
            fixture.platform.listener.onError(ConversationDictationFailure.NoSpeech)
            assertTrue(fixture.controller.state is ConversationDictationState.Starting)
            fixture.scheduler.runDelay(500L)
        }
        fixture.platform.listener.onError(ConversationDictationFailure.NoSpeech)

        assertEquals(
            ConversationDictationFailure.NoSpeech,
            (fixture.controller.state as ConversationDictationState.Failed).reason,
        )
        assertEquals(3, fixture.platform.sessions.size)
        assertFalse(fixture.controller.hasDurableSession)
    }

    /** Rapid provider NoSpeech callbacks cannot override the user's manual-finish preference. */
    @Test
    fun manualFinishSurvivesRapidNoSpeechUntilDone() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))

        repeat(5) {
            fixture.platform.listener.onReady()
            fixture.scheduler.advanceBy(1_000L)
            fixture.platform.listener.onError(ConversationDictationFailure.NoSpeech)
            assertTrue(fixture.controller.state is ConversationDictationState.Starting)
            fixture.scheduler.advanceBy(500L)
        }

        assertTrue(fixture.controller.hasDurableSession)
        assertEquals(6, fixture.platform.sessions.size)

        fixture.controller.stop()
        assertTrue(fixture.platform.session.stopped)
        fixture.platform.listener.onResult("final words")

        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        assertFalse(fixture.controller.hasDurableSession)
        assertEquals("final words", fixture.drafts.getValue(key()).text)
    }

    @Test
    fun ordinaryNoSpeechSurvivesTwoMinutesWithoutConsumingRapidLoopBudget() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))

        repeat(54) {
            fixture.platform.listener.onReady()
            fixture.scheduler.advanceBy(2_000L)
            fixture.platform.listener.onError(ConversationDictationFailure.NoSpeech)
            assertTrue(fixture.controller.state is ConversationDictationState.Starting)
            fixture.scheduler.advanceBy(500L)
        }

        assertTrue(fixture.controller.hasDurableSession)
        assertEquals(54 + 1, fixture.platform.sessions.size)
    }

    @Test
    fun providerDisconnectRetriesAtBoundedBackoffAndNeverReportsNetwork() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))

        listOf(500L, 1_000L, 2_000L).forEachIndexed { index, delay ->
            fixture.platform.listener.onReady()
            fixture.platform.listener.onError(ConversationDictationFailure.ProviderDisconnected)
            assertTrue(fixture.controller.state is ConversationDictationState.Starting)
            fixture.scheduler.advanceBy(delay - 1L)
            assertEquals(index + 1, fixture.platform.sessions.size)
            fixture.scheduler.advanceBy(1L)
            assertEquals(index + 2, fixture.platform.sessions.size)
        }
        fixture.platform.listener.onError(ConversationDictationFailure.ProviderDisconnected)

        assertEquals(
            ConversationDictationFailure.ProviderDisconnected,
            (fixture.controller.state as ConversationDictationState.Failed).reason,
        )
    }

    @Test
    fun pasteDuringReconnectFinalizesUsefulTextOnceAndFencesLateRestart() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onResult("keep this")
        fixture.scheduler.advanceBy(500L)
        fixture.platform.listener.onError(ConversationDictationFailure.ProviderDisconnected)

        fixture.controller.paste()
        fixture.controller.send()
        fixture.scheduler.advanceBy(500L)

        assertEquals("keep this", fixture.drafts.getValue(key()).text)
        assertEquals(1, fixture.writes)
        assertEquals(2, fixture.platform.sessions.size)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
    }

    @Test
    fun delayedRestartRechecksTargetAndMicrophoneBeforeOpeningAnotherGeneration() {
        var targetPresent = true
        val removed = fixture(draft = TextFieldValue(""), targetAvailable = { targetPresent })
        removed.controller.requestStart(ACCOUNT, GROUP, removed.drafts.getValue(key()))
        removed.platform.listener.onResult("retained")
        targetPresent = false
        removed.scheduler.advanceBy(500L)
        assertEquals(
            "retained",
            (removed.controller.state as ConversationDictationState.Failed).retainedTranscript,
        )
        assertEquals(1, removed.platform.sessions.size)

        val revoked = fixture(draft = TextFieldValue(""))
        revoked.controller.requestStart(ACCOUNT, GROUP, revoked.drafts.getValue(key()))
        revoked.platform.listener.onResult("retained")
        revoked.platform.microphoneAccessOverride = ConversationDictationMicrophoneAccess.AppOpDenied
        revoked.scheduler.advanceBy(500L)
        assertEquals("retained", revoked.drafts.getValue(key()).text)
        assertTrue(revoked.controller.state is ConversationDictationState.Idle)
        assertEquals(1, revoked.platform.sessions.size)
    }

    @Test
    fun cancellationAndReplacementInsideDelayedProbesCannotReviveTheOldSession() {
        val cancelled = fixture(draft = TextFieldValue(""))
        cancelled.controller.requestStart(ACCOUNT, GROUP, cancelled.drafts.getValue(key()))
        cancelled.platform.listener.onResult("retained")
        cancelled.platform.onMicrophoneAccessCheck = cancelled.controller::cancel
        cancelled.scheduler.advanceBy(500L)
        assertTrue(cancelled.controller.state is ConversationDictationState.Idle)
        assertEquals(1, cancelled.platform.sessions.size)

        val replacedPlatform = FakePlatform()
        lateinit var replaced: Fixture
        replaced = fixture(draft = TextFieldValue(""), platform = replacedPlatform)
        replaced.drafts[OTHER_ACCOUNT to OTHER_GROUP] = TextFieldValue("Other")
        replaced.controller.requestStart(ACCOUNT, GROUP, replaced.drafts.getValue(key()))
        replaced.platform.listener.onResult("old")
        replacedPlatform.onRecognitionAvailableCheck = {
            replacedPlatform.onRecognitionAvailableCheck = null
            replaced.controller.requestStart(
                OTHER_ACCOUNT,
                OTHER_GROUP,
                replaced.drafts.getValue(OTHER_ACCOUNT to OTHER_GROUP),
            )
        }
        replaced.scheduler.advanceBy(500L)
        assertTrue(replaced.controller.isOwnedBy(ACCOUNT, GROUP))
        assertEquals(2, replaced.platform.sessions.size)
    }

    @Test
    fun configuredSilenceResetsForSubsequentSpeechAndPasteStillWins() {
        val fixture =
            fixture(
                draft = TextFieldValue(""),
                finishAfterSilenceMillis = { 3_000L },
            )
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onResult("first")
        fixture.scheduler.advanceBy(500L)
        fixture.platform.listener.onReady()
        fixture.scheduler.advanceBy(1_000L)
        fixture.platform.listener.onBeginningOfSpeech()
        fixture.scheduler.advanceBy(2_500L)
        assertTrue(fixture.controller.state is ConversationDictationState.Listening)
        fixture.platform.listener.onResult("second")
        fixture.controller.paste()

        assertEquals("first second", fixture.drafts.getValue(key()).text)
        assertEquals(1, fixture.writes)
    }

    /** Verifies every generation watchdog preserves already recognized words in the draft. */
    @Test
    fun recognitionWatchdogsPreserveAccumulatedTranscriptInTheDraft() {
        val starting = fixture(draft = TextFieldValue(""))
        starting.controller.requestStart(ACCOUNT, GROUP, starting.drafts.getValue(key()))
        starting.platform.listener.onResult("starting words")
        starting.scheduler.advanceBy(500L)
        starting.scheduler.runDelay(10_000L)
        assertEquals("starting words", starting.drafts.getValue(key()).text)
        assertTrue(starting.controller.state is ConversationDictationState.Idle)

        val providerProcessing = fixture(draft = TextFieldValue(""))
        providerProcessing.controller.requestStart(ACCOUNT, GROUP, providerProcessing.drafts.getValue(key()))
        providerProcessing.platform.listener.onResult("provider words")
        providerProcessing.scheduler.advanceBy(500L)
        providerProcessing.platform.listener.onEndOfSpeech()
        providerProcessing.scheduler.runDelay(20_000L)
        assertEquals("provider words", providerProcessing.drafts.getValue(key()).text)
        assertTrue(providerProcessing.controller.state is ConversationDictationState.Idle)

        val manualStop = fixture(draft = TextFieldValue(""))
        manualStop.controller.requestStart(ACCOUNT, GROUP, manualStop.drafts.getValue(key()))
        manualStop.platform.listener.onResult("manual words")
        manualStop.scheduler.advanceBy(500L)
        manualStop.platform.listener.onBeginningOfSpeech()
        manualStop.controller.stop()
        manualStop.scheduler.runDelay(20_000L)
        assertEquals("manual words", manualStop.drafts.getValue(key()).text)
        assertTrue(manualStop.controller.state is ConversationDictationState.Idle)
    }

    /** Verifies service-backed capture survives UI loss while fallback text is preserved automatically. */
    @Test
    fun backgroundAndTaskRemovalKeepDurableCaptureWhileFallbackTextRemainsSafe() {
        val active = fixture(draft = TextFieldValue("Draft", TextRange(5)))
        active.controller.requestStart(ACCOUNT, GROUP, active.drafts.getValue(key()))
        active.controller.onAppBackgrounded()
        active.controller.onTaskRemoved()
        assertTrue(active.controller.state is ConversationDictationState.Starting)
        assertFalse(active.platform.session.cancelled)
        active.controller.cancel()

        val fallback = fixture(draft = TextFieldValue("Anchor", TextRange(3)))
        fallback.controller.requestStart(ACCOUNT, GROUP, fallback.drafts.getValue(key()))
        fallback.edit(key(), TextFieldValue("Rewritten"))
        fallback.controller.stop()
        fallback.platform.listener.onResult("keep me")
        fallback.controller.onAppBackgrounded()
        assertEquals("Rewritten keep me", fallback.drafts.getValue(key()).text)
        assertTrue(fallback.controller.state is ConversationDictationState.Idle)

        val provider = fixture(draft = TextFieldValue("Provider"))
        provider.controller.requestProviderActivityStart(ACCOUNT, GROUP, provider.drafts.getValue(key()))
        provider.controller.beginProviderActivityLaunch(provider.controller.providerActivityRequestId)
        provider.controller.onAppBackgrounded()
        assertTrue(provider.controller.state is ConversationDictationState.ProviderActivityActive)
    }

    /** Verifies service startup rejection and destruction release capture exactly once. */
    @Test
    fun durableServiceFailureAndDestructionReleaseCaptureDeterministically() {
        val rejected =
            fixture(
                draft = TextFieldValue("Keep"),
                startDurableSession = { _, _ -> false },
            )
        rejected.controller.requestStart(ACCOUNT, GROUP, rejected.drafts.getValue(key()))
        assertEquals(
            ConversationDictationFailure.Unknown,
            (rejected.controller.state as ConversationDictationState.Failed).reason,
        )
        assertFalse(rejected.controller.ownsMicrophone)

        var serviceStops = 0
        var microphoneReleases = 0
        val destroyed =
            fixture(
                draft = TextFieldValue("Keep"),
                stopDurableSession = { serviceStops += 1 },
                releaseMicrophone = { microphoneReleases += 1 },
            )
        destroyed.controller.requestStart(ACCOUNT, GROUP, destroyed.drafts.getValue(key()))
        destroyed.controller.onDurableServiceDestroyed(requireNotNull(destroyed.controller.notificationSessionToken))

        assertTrue(destroyed.controller.state is ConversationDictationState.Idle)
        assertEquals(1, microphoneReleases)
        assertEquals(0, serviceStops)
        assertTrue(destroyed.platform.session.cancelled)
    }

    /** The queued service must observe ownership even when Android dispatches it synchronously. */
    @Test
    fun durableOwnershipIsPublishedBeforeServiceStartCanObserveIt() {
        lateinit var controller: ConversationDictationController
        var ownershipObservedByServiceStart = false
        val platform = FakePlatform()
        controller =
            ConversationDictationController(
                platform = platform,
                readDraft = { _, _ -> ConversationDictationDraftSnapshot(TextFieldValue(""), 0L) },
                writeDraft = { _, _, _, _ -> 0L },
                startDurableSession = { _, ready ->
                    ownershipObservedByServiceStart = controller.hasDurableSession
                    ready()
                    true
                },
                disclosureAccepted = { true },
                markDisclosureAccepted = {},
            )

        controller.requestStart(ACCOUNT, GROUP, TextFieldValue(""))

        assertTrue(ownershipObservedByServiceStart)
        assertTrue(controller.hasDurableSession)
        assertTrue(platform.session.started)
    }

    /** Enqueue success alone cannot acquire the microphone or create a recognizer. */
    @Test
    fun captureWaitsForPromotionAndDuplicateReadyDoesNotRestart() {
        lateinit var ready: () -> Unit
        var acquisitions = 0
        val fixture =
            fixture(
                draft = TextFieldValue("Keep"),
                startDurableSession = { _, callback ->
                    ready = callback
                    true
                },
                tryAcquireMicrophone = {
                    acquisitions++
                    true
                },
            )
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        assertTrue(fixture.controller.hasDurableSession)
        assertTrue(fixture.controller.completionActionsEnabled)
        assertFalse(fixture.controller.ownsMicrophone)
        assertTrue(fixture.platform.sessions.isEmpty())
        ready()
        ready()
        assertEquals(1, acquisitions)
        assertEquals(1, fixture.platform.sessions.size)
        assertTrue(fixture.platform.session.started)
    }

    /** Even a synchronous acknowledgement must wait for the enqueue result to be accepted. */
    @Test
    fun synchronousReadyCannotCaptureWhenEnqueueIsRejected() {
        val fixture =
            fixture(
                draft = TextFieldValue("Keep"),
                startDurableSession = { _, ready ->
                    ready()
                    false
                },
            )
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        assertTrue(fixture.platform.sessions.isEmpty())
        assertFalse(fixture.controller.ownsMicrophone)
        assertFalse(fixture.controller.hasDurableSession)
        assertEquals(
            ConversationDictationFailure.Unknown,
            (fixture.controller.state as ConversationDictationState.Failed).reason,
        )
    }

    /** Late acknowledgement/destruction from a cancelled session cannot touch its replacement. */
    @Test
    fun stalePromotionCallbacksCannotReviveOrDestroyReplacement() {
        val callbacks = mutableListOf<() -> Unit>()
        val fixture =
            fixture(
                draft = TextFieldValue("Keep"),
                startDurableSession = { _, ready ->
                    callbacks += ready
                    true
                },
            )
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        val oldToken = requireNotNull(fixture.controller.notificationSessionToken)
        fixture.controller.cancel()
        callbacks[0]()
        assertTrue(fixture.platform.sessions.isEmpty())
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        callbacks[0]()
        fixture.controller.onDurableServiceDestroyed(oldToken)
        fixture.controller.onDurableServiceStartFailed(oldToken)
        assertTrue(fixture.controller.hasDurableSession)
        assertTrue(fixture.platform.sessions.isEmpty())
        callbacks[1]()
        assertEquals(1, fixture.platform.sessions.size)
    }

    @Test
    fun throwingPromotionProbeFailsOnlyItsOwningSession() {
        lateinit var ready: () -> Unit
        val platform = FakePlatform()
        val fixture =
            fixture(
                draft = TextFieldValue("Keep"),
                platform = platform,
                startDurableSession = { _, callback ->
                    ready = callback
                    true
                },
            )
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        platform.recognitionAvailableFailure = IllegalStateException("probe failed")

        ready()

        assertEquals(
            ConversationDictationFailure.Unknown,
            (fixture.controller.state as ConversationDictationState.Failed).reason,
        )
        assertFalse(fixture.controller.hasDurableSession)
        assertTrue(fixture.platform.sessions.isEmpty())
    }

    @Test
    fun replacementDuringPromotionProbeCannotBeFailedOrRevivedByOldCallback() {
        val callbacks = mutableListOf<() -> Unit>()
        val platform = FakePlatform()
        lateinit var fixture: Fixture
        fixture =
            fixture(
                draft = TextFieldValue("Keep"),
                platform = platform,
                startDurableSession = { _, callback ->
                    callbacks += callback
                    true
                },
            )
        fixture.drafts[OTHER_ACCOUNT to OTHER_GROUP] = TextFieldValue("Other")
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        platform.onRecognitionAvailableCheck = {
            platform.onRecognitionAvailableCheck = null
            fixture.controller.requestStart(
                OTHER_ACCOUNT,
                OTHER_GROUP,
                fixture.drafts.getValue(OTHER_ACCOUNT to OTHER_GROUP),
            )
        }

        callbacks[0]()

        assertTrue(fixture.controller.isOwnedBy(OTHER_ACCOUNT, OTHER_GROUP))
        assertTrue(fixture.platform.sessions.isEmpty())
        callbacks[1]()
        assertEquals(1, fixture.platform.sessions.size)
    }
}
