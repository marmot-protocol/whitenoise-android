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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@Suppress("LargeClass") // Kept from ConversationDictationControllerTest: these cases share one controller harness.
class ConversationDictationControllerDispatchPromotionTest : ConversationDictationControllerHarness() {
    /** Provider segment processing is still capture; only an accepted completion action owns a button spinner. */
    @Test
    fun providerSegmentProcessingAcceptsSendWithoutPretendingToPaste() {
        val f = fixture()
        f.start()
        f.platform.listener.onReady()
        f.platform.listener.onEndOfSpeech()

        assertTrue(f.controller.captureInProgress)
        assertNull(f.controller.processingDeliveryMode)

        f.controller.send()
        assertFalse(f.controller.captureInProgress)
        assertEquals(ConversationDictationDeliveryMode.SendOnFinish, f.controller.processingDeliveryMode)
    }

    /** An accepted completion action owns one continuous spinner while queued caller audio drains. */
    @Test
    fun sendSpinnerSurvivesStartingListeningAndProcessingAcrossQueuedChunks() {
        val platform = callerAudioPlatform()
        val f = fixture(platform = platform)
        f.sendAndResult("first")
        assertTrue(f.isStarting)
        assertEquals(ConversationDictationDeliveryMode.SendOnFinish, f.controller.processingDeliveryMode)

        f.scheduler.runDelay(50L)
        platform.listener.onReady()
        assertTrue(f.isListening)
        assertEquals(ConversationDictationDeliveryMode.SendOnFinish, f.controller.processingDeliveryMode)

        platform.listener.onEndOfSpeech()
        assertTrue(f.isProcessing)
        assertEquals(ConversationDictationDeliveryMode.SendOnFinish, f.controller.processingDeliveryMode)

        f.finishPending("second")
        f.assertIdle("first second")
        assertNull(f.controller.processingDeliveryMode)
    }

    @Test
    fun firstCompletionChoiceWinsAndDoesNotLeakIntoTheNextSession() {
        var sendCalls = 0
        val f = fixture(sendTranscriptIfOriginUnchanged = countSend { sendCalls += 1 })
        f.start()
        f.controller.paste()
        f.controller.send()
        f.onResult("first")
        assertEquals("first", f.text)
        assertEquals(0, sendCalls)

        f.start()
        f.scheduler.runDelay(500L)
        f.controller.send()
        f.controller.paste()
        f.onResult("second")
        f.assertIdle("first second")
        f.controller.dismissFailure()
        f.start()
        f.scheduler.runDelay(500L)
        f.controller.paste()
        f.controller.send()
        f.onResult("third")
        f.assertIdle("first second third")
        assertEquals(0, sendCalls)
    }

    /** Explicit Send wins over the stored paste preference and retains the immutable-origin gate. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sendActionOverridesStoredPastePreference() =
        runTest {
            val sent = mutableListOf<String>()
            val f = sendFixture(this, targetValidator = AVAILABLE_TARGET, send = recordPayloads(sent))
            f.sendAndResult("dictated")
            advanceUntilIdle()
            assertEquals(listOf("Draft dictated"), sent)
            f.assertIdle("")
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun failureAfterDispatchRemainsUncertainWithoutAllowingAnotherSend() =
        runTest {
            var sends = 0
            val f =
                sendFixture(this) { request ->
                    assertTrue(request.beginDispatch())
                    sends += 1
                    error("unconfirmed dispatch")
                }
            f.sendAndResult("dictated")
            advanceUntilIdle()

            f.assertFailed(
                reason = ConversationDictationFailure.DeliveryUnknown,
                retained = "dictated",
                expectedText = "Draft dictated",
            )
            f.controller.send()
            f.controller.paste()
            assertEquals(1, sends)
            assertEquals("Draft dictated", f.text)
            assertFalse(f.controller.hasDurableSession)
            assertFalse(f.controller.ownsMicrophone)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cancellationBeforeDispatchPreventsAWaitingCommit() =
        runTest {
            val commitLock = CompletableDeferred<Unit>()
            var sends = 0
            val f =
                sendFixture(this, draft = TextFieldValue("Draft")) { request ->
                    commitLock.await()
                    if (request.beginDispatch()) sends += 1
                    true
                }
            f.sendAndResult("dictated")
            runCurrent()
            f.controller.cancel()
            commitLock.complete(Unit)
            advanceUntilIdle()

            assertEquals(0, sends)
            f.assertIdle("Draft")
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cancellationAfterDispatchCannotHideOrRepeatTheSend() =
        runTest {
            val completion = CompletableDeferred<Boolean>()
            var sends = 0
            val f =
                sendFixture(this, draft = TextFieldValue("Draft")) { request ->
                    assertTrue(request.beginDispatch())
                    sends += 1
                    completion.await()
                }
            f.sendAndResult("dictated")
            runCurrent()
            f.controller.cancel()
            f.controller.send()
            f.controller.paste()

            assertTrue(f.controller.deliveryInProgress)
            assertTrue(f.controller.blocksNewRequest)
            assertFalse(f.controller.completionActionsEnabled)
            completion.complete(true)
            advanceUntilIdle()
            assertEquals(1, sends)
            f.assertIdle("")
        }

    /** Involuntary foreground-service loss cannot recall a send after dispatch has been claimed. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun serviceTeardownAfterDispatchDoesNotCancelTheSend() =
        runTest {
            val completion = CompletableDeferred<Boolean>()
            val f =
                sendFixture(this, draft = TextFieldValue("Draft")) { request ->
                    assertTrue(request.beginDispatch())
                    completion.await()
                }
            f.start()
            val token = requireNotNull(f.controller.notificationSessionToken)
            f.controller.send()
            f.onResult("dictated")
            runCurrent()

            assertTrue(f.controller.deliveryInProgress)
            f.controller.onDurableServiceDestroyed(token)
            assertTrue(f.controller.deliveryInProgress)

            completion.complete(true)
            advanceUntilIdle()
            f.assertIdle("")
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun dispatchTimeoutAndPreDispatchFailureBothRecoverRecognizedText() =
        runTest {
            val pending = CompletableDeferred<Boolean>()
            val timedOut =
                sendFixture(this, draft = TextFieldValue("Draft")) { request ->
                    request.beginDispatch()
                    pending.await()
                }
            timedOut.sendAndResult("dictated")
            advanceUntilIdle()
            val timedOutFailure =
                timedOut.assertFailed(
                    reason = ConversationDictationFailure.DeliveryUnknown,
                    retained = "dictated",
                    expectedText = "dictated Draft",
                )
            assertFalse(timedOut.controller.hasDurableSession)
            timedOut.controller.onAppForegrounded()
            timedOut.scheduler.advanceBy(30 * 60 * 1_000L)
            assertTrue(timedOut.controller.state === timedOutFailure)
            assertFalse(timedOut.controller.hasDurableSession)

            val rejected =
                sendFixture(this, draft = TextFieldValue("Draft")) { error("draft lookup failed before dispatch") }
            rejected.sendAndResult("dictated")
            advanceUntilIdle()
            rejected.assertIdle("dictated Draft")
        }

    /** Releases dictation as soon as the pending bubble is visible, without cancelling its transport. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sendOnFinishCompletesWhenThePendingBubbleIsPublished() =
        runTest {
            val sendStarted = CompletableDeferred<Unit>()
            val finishSend = CompletableDeferred<Boolean>()
            var durableStops = 0
            val f =
                fixture(
                    draft = draftOf("Draft", atEnd = true),
                    targetValidator = AVAILABLE_TARGET,
                    targetValidationScope = this,
                    stopDurableSession = { durableStops += 1 },
                    sendTranscriptIfOriginUnchanged = { request ->
                        sendStarted.complete(Unit)
                        assertTrue(request.beginDispatch())
                        request.onPendingShown()
                        finishSend.await().also(request.onTextSendSettled)
                    },
                )
            f.start()
            val sessionId = requireNotNull(f.controller.state.sessionId)
            ShadowLog.clear()
            f.controller.send()
            f.onResult("dictated")
            runCurrent()

            assertTrue(sendStarted.isCompleted)
            f.assertIdle("")
            assertFalse(f.controller.hasDurableSession)
            assertFalse(f.controller.ownsMicrophone)
            assertEquals(1, durableStops)
            assertEquals(1, f.controller.pendingSendRevision(ACCOUNT, GROUP))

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
            assertFalse(f.controller.hasDurableSession)
            assertEquals(1, durableStops)
            assertEquals(1, f.controller.pendingSendRevision(ACCOUNT, GROUP))
            assertTrue(f.isIdle)
        }

    /** A rejected Send restores text immediately; an edited composer is sent once and never resent. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sendRejectionAndConcurrentDraftEditRecoverTextWithoutResending() =
        runTest {
            var sendCalls = 0
            val rejected =
                sendFixture(this, targetValidator = AVAILABLE_TARGET, send = countSend(accept = false) { sendCalls++ })
            rejected.sendAndResult("dictated")
            advanceUntilIdle()
            assertEquals(1, sendCalls)
            rejected.assertIdle("Draft dictated")

            val edited =
                sendFixture(this, targetValidator = AVAILABLE_TARGET) { request ->
                    assertEquals("Draft dictated changed", request.payload)
                    sendCalls += 1
                    true
                }
            edited.start()
            edited.editDraft("Draft changed")
            edited.controller.send()
            edited.onResult("dictated")
            advanceUntilIdle()

            assertEquals(2, sendCalls)
            edited.assertIdle("")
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
            val f =
                sendFixture(this) { request ->
                    if (accepted && request.beginDispatch()) {
                        sent += request.payload
                        true
                    } else {
                        false
                    }
                }
            f.sendAndResult("dictated")
            advanceUntilIdle()
            assertTrue(f.isIdle)
            val recognizers = f.platform.sessions.size
            accepted = true
            f.controller.retry()
            advanceUntilIdle()
            f.controller.retry()
            assertEquals(recognizers, f.platform.sessions.size)
            assertTrue(sent.isEmpty())
            f.assertIdle("Draft dictated")
            assertFalse(f.controller.hasDurableSession)
        }

    /** A definite pre-transport rollback releases saved text to the normal composer. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun preTransportRollbackReturnsToNormalComposer() =
        runTest {
            var reject = true
            val sent = mutableListOf<String>()
            val f =
                sendFixture(this) { request ->
                    assertTrue(request.beginDispatch())
                    if (reject) {
                        request.onDispatchRejectedBeforeTransport()
                        false
                    } else {
                        sent += request.payload
                        true
                    }
                }
            f.sendAndResult("dictated")
            advanceUntilIdle()
            f.assertIdle("Draft dictated")
            reject = false
            f.controller.retry()
            advanceUntilIdle()
            f.controller.retry()
            assertTrue(sent.isEmpty())
            f.assertIdle("Draft dictated")
        }

    /** A concurrent same-text mutation after rollback cannot be mistaken for this dispatch's revision. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun retryCannotAbsorbExternalGenerationDuringRollback() =
        runTest {
            var sends = 0
            lateinit var f: Fixture
            f =
                fixture(
                    draft = draftOf("Draft", atEnd = true),
                    targetValidationScope = this,
                    onDraftWritten = { value -> if (value.text == "Draft") f.edit(key(), value) },
                    sendTranscriptIfOriginUnchanged = preTransportRejectSend { sends++ },
                )
            f.sendAndResult("dictated")
            advanceUntilIdle()
            f.controller.retry()
            advanceUntilIdle()
            assertEquals(1, sends)
            f.assertIdle("Draft dictated")
            f.controller.paste()
            assertEquals("Draft dictated", f.text)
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
            val f =
                sendFixture(
                    this,
                    targetValidator = { _, _ ->
                        if (++validationCalls == 1) {
                            ConversationDictationTargetValidation.Available
                        } else {
                            validation.await()
                        }
                    },
                ) { request -> ++sendCalls > 1 && request.beginDispatch() }
            f.sendAndResult("dictated")
            runCurrent()
            assertTrue(f.isIdle)
            f.controller.retry()
            runCurrent()
            assertTrue(f.isIdle)
            assertFalse(f.controller.captureInProgress)
            assertNull(f.controller.processingDeliveryMode)
            assertFalse(f.controller.completionActionsEnabled)
            assertEquals(1, sendCalls)
            validation.complete(ConversationDictationTargetValidation.Available)
            advanceUntilIdle()
            assertEquals(1, sendCalls)
            assertTrue(f.isIdle)
        }

    /** An editor change while Send drains is sent once with the transcript; Retry and Paste never resend. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun draftChangedWhileExplicitSendDrainsIsSentOnce() =
        runTest {
            val sent = mutableListOf<String>()
            val f = sendFixture(this, draft = TextFieldValue("Draft"), send = recordPayloads(sent))
            f.start()
            f.controller.send()
            f.editDraft("New draft")
            f.onResult("dictated")
            advanceUntilIdle()
            assertEquals(listOf("New draft dictated"), sent)
            f.assertIdle("")
            f.controller.retry()
            advanceUntilIdle()
            f.controller.paste()
            advanceUntilIdle()
            assertEquals(listOf("New draft dictated"), sent)
            f.assertIdle("")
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
            val f =
                sendFixture(this) { request ->
                    fenced += request.expectedDraftRevision to request.payload
                    true
                }
            f.start()
            f.controller.send()
            f.editDraft("Draft", atEnd = true)
            f.onResult("dictated")
            advanceUntilIdle()
            f.controller.retry()
            advanceUntilIdle()
            f.controller.paste()
            advanceUntilIdle()
            assertEquals(listOf(1L to "Draft dictated"), fenced)
            f.assertIdle("")
        }

    /** Verifies cancellation invalidates queued validation and prevents a later automatic send. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cancelledSessionCannotDispatchAQueuedAutoSend() =
        runTest {
            var sendCalls = 0
            val f = sendFixture(this, send = countSend { sendCalls += 1 })
            f.sendAndResult("dictated")
            f.controller.cancel()
            advanceUntilIdle()
            assertEquals(0, sendCalls)
            f.assertIdle("Draft")
        }

    @Test
    fun unavailableProviderAndPermanentPermissionDenialAreDeterministic() {
        val unavailable = fixture(platform = FakePlatform(available = false))
        unavailable.start()
        unavailable.assertFailed(reason = ConversationDictationFailure.ProviderUnavailable)

        val denied = fixture(platform = FakePlatform(hasPermission = false))
        denied.start()
        denied.controller.onPermissionResult(granted = false, permanentlyDenied = true)
        denied.assertFailed(reason = ConversationDictationFailure.PermissionPermanentlyDenied)
    }

    @Test
    fun microphoneLeaseRejectsConcurrentCaptureAndReleasesExactlyOnce() {
        var available = false
        var releases = 0
        val f = fixture(tryAcquireMicrophone = { available }, releaseMicrophone = { releases += 1 })

        f.start()
        f.assertFailed(reason = ConversationDictationFailure.MicrophoneInUse)
        assertEquals(0, releases)

        available = true
        f.controller.retry()
        val listener = f.platform.listener
        f.controller.cancel()
        f.controller.cancel()
        listener.onError(ConversationDictationFailure.Unknown)

        assertEquals(1, releases)
        assertEquals(1, f.platform.session.cancelCalls)
        assertEquals(1, f.platform.session.destroyCalls)
    }

    @Test
    fun watchdogBoundsStartingListeningAndProcessing() {
        val f = fixture()
        f.start()
        f.scheduler.runLatest()
        f.assertFailed(reason = ConversationDictationFailure.TimedOut)
        assertTrue(f.platform.session.cancelled)

        f.controller.retry()
        f.scheduler.runDelay(500L)
        f.platform.listener.onReady()
        f.scheduler.runLatest()
        assertTrue(f.isProcessing)
        assertTrue(f.platform.session.stopped)

        f.scheduler.runLatest()
        f.assertFailed(reason = ConversationDictationFailure.TimedOut)
    }

    /** Verifies a configured automatic session still bounds a broken rapid empty-generation loop. */
    @Test
    fun repeatedNoSpeechCallbacksStopAfterABoundedNumberOfRestarts() {
        val f = fixture(finishAfterSilenceMillis = { 3_000L })
        f.start()
        repeat(2) {
            f.onError(ConversationDictationFailure.NoSpeech)
            assertTrue(f.isStarting)
            f.scheduler.runDelay(500L)
        }
        f.onError(ConversationDictationFailure.NoSpeech)
        f.assertFailed(reason = ConversationDictationFailure.NoSpeech)
        assertEquals(3, f.platform.sessions.size)
        assertFalse(f.controller.hasDurableSession)
    }

    /** Rapid provider NoSpeech callbacks cannot override the user's manual-finish preference. */
    @Test
    fun manualFinishSurvivesRapidNoSpeechUntilDone() {
        val f = repeatManualNoSpeech(count = 5, listenMillis = 1_000L)
        f.controller.stop()
        assertTrue(f.platform.session.stopped)
        f.onResult("final words")
        f.assertIdle("final words")
        assertFalse(f.controller.hasDurableSession)
    }

    @Test
    fun ordinaryNoSpeechSurvivesTwoMinutesWithoutConsumingRapidLoopBudget() {
        repeatManualNoSpeech(count = 54, listenMillis = 2_000L)
    }

    @Test
    fun providerDisconnectRetriesAtBoundedBackoffAndNeverReportsNetwork() {
        val f = fixture()
        f.start()
        listOf(500L, 1_000L, 2_000L).forEachIndexed { index, delay ->
            f.platform.listener.onReady()
            f.onError(ConversationDictationFailure.ProviderDisconnected)
            assertTrue(f.isStarting)
            f.scheduler.advanceBy(delay - 1L)
            assertEquals(index + 1, f.platform.sessions.size)
            f.scheduler.advanceBy(1L)
            assertEquals(index + 2, f.platform.sessions.size)
        }
        f.onError(ConversationDictationFailure.ProviderDisconnected)
        f.assertFailed(reason = ConversationDictationFailure.ProviderDisconnected)
    }

    @Test
    fun pasteDuringReconnectFinalizesUsefulTextOnceAndFencesLateRestart() {
        val f = fixture()
        f.startSegment("keep this")
        f.onError(ConversationDictationFailure.ProviderDisconnected)

        f.controller.paste()
        f.controller.send()
        f.scheduler.advanceBy(500L)

        f.assertIdle("keep this", expectedWrites = 1)
        assertEquals(2, f.platform.sessions.size)
    }

    @Test
    fun delayedRestartRechecksTargetAndMicrophoneBeforeOpeningAnotherGeneration() {
        var targetPresent = true
        val removed = fixture(targetAvailable = { targetPresent })
        removed.start()
        removed.onResult("retained")
        targetPresent = false
        removed.scheduler.advanceBy(500L)
        removed.assertFailed(retained = "retained")
        assertEquals(1, removed.platform.sessions.size)

        val revoked = fixture()
        revoked.start()
        revoked.onResult("retained")
        revoked.platform.microphoneAccessOverride = ConversationDictationMicrophoneAccess.AppOpDenied
        revoked.scheduler.advanceBy(500L)
        revoked.assertIdle("retained")
        assertEquals(1, revoked.platform.sessions.size)
    }

    @Test
    fun cancellationAndReplacementInsideDelayedProbesCannotReviveTheOldSession() {
        val cancelled = fixture()
        cancelled.start()
        cancelled.onResult("retained")
        cancelled.platform.onMicrophoneAccessCheck = cancelled.controller::cancel
        cancelled.scheduler.advanceBy(500L)
        assertTrue(cancelled.isIdle)
        assertEquals(1, cancelled.platform.sessions.size)

        val replacedPlatform = FakePlatform()
        lateinit var replaced: Fixture
        replaced = fixture(platform = replacedPlatform)
        replaced.drafts[OTHER_ACCOUNT to OTHER_GROUP] = TextFieldValue("Other")
        replaced.start()
        replaced.onResult("old")
        replacedPlatform.onRecognitionAvailableCheck = {
            replacedPlatform.onRecognitionAvailableCheck = null
            replaced.start(OTHER_ACCOUNT, OTHER_GROUP)
        }
        replaced.scheduler.advanceBy(500L)
        assertTrue(replaced.controller.isOwnedBy(ACCOUNT, GROUP))
        assertEquals(2, replaced.platform.sessions.size)
    }

    @Test
    fun configuredSilenceResetsForSubsequentSpeechAndPasteStillWins() {
        val f = fixture(finishAfterSilenceMillis = { 3_000L })
        f.startSegment("first")
        f.platform.listener.onReady()
        f.scheduler.advanceBy(1_000L)
        f.platform.listener.onBeginningOfSpeech()
        f.scheduler.advanceBy(2_500L)
        assertTrue(f.isListening)
        f.onResult("second")
        f.controller.paste()

        assertEquals("first second", f.text)
        assertEquals(1, f.writes)
    }

    /** Verifies every generation watchdog preserves already recognized words in the draft. */
    @Test
    fun recognitionWatchdogsPreserveAccumulatedTranscriptInTheDraft() {
        val scenarios =
            listOf<Triple<String, Long, (Fixture) -> Unit>>(
                Triple("starting words", 10_000L) {},
                Triple("provider words", 20_000L) { it.platform.listener.onEndOfSpeech() },
                Triple("manual words", 20_000L) {
                    it.platform.listener.onBeginningOfSpeech()
                    it.controller.stop()
                },
            )
        scenarios.forEach { (words, delay, trigger) ->
            val f = fixture()
            f.startSegment(words)
            trigger(f)
            f.scheduler.runDelay(delay)
            f.assertIdle(words)
        }
    }

    /** Verifies service-backed capture survives UI loss while fallback text is preserved automatically. */
    @Test
    fun backgroundAndTaskRemovalKeepDurableCaptureWhileFallbackTextRemainsSafe() {
        val active = fixture(draft = draftOf("Draft", atEnd = true))
        active.start()
        active.controller.onAppBackgrounded()
        active.controller.onTaskRemoved()
        assertTrue(active.isStarting)
        assertFalse(active.platform.session.cancelled)
        active.controller.cancel()

        val fallback = fixture(draft = TextFieldValue("Anchor", TextRange(3)))
        fallback.start()
        fallback.editDraft("Rewritten")
        fallback.controller.stop()
        fallback.onResult("keep me")
        fallback.controller.onAppBackgrounded()
        fallback.assertIdle("Rewritten keep me")

        val provider = fixture(draft = TextFieldValue("Provider"))
        provider.startProviderActivity()
        provider.controller.onAppBackgrounded()
        assertTrue(provider.controller.state is ConversationDictationState.ProviderActivityActive)
    }

    /** Verifies service startup rejection and destruction release capture exactly once. */
    @Test
    fun durableServiceFailureAndDestructionReleaseCaptureDeterministically() {
        val rejected = fixture(draft = TextFieldValue("Keep"), startDurableSession = { _, _ -> false })
        rejected.start()
        rejected.assertFailed(reason = ConversationDictationFailure.Unknown)
        assertFalse(rejected.controller.ownsMicrophone)

        var serviceStops = 0
        var microphoneReleases = 0
        val destroyed =
            fixture(
                draft = TextFieldValue("Keep"),
                stopDurableSession = { serviceStops += 1 },
                releaseMicrophone = { microphoneReleases += 1 },
            )
        destroyed.start()
        destroyed.destroyService()

        assertTrue(destroyed.isIdle)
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
                providerDisclosureAccepted = { true },
                markProviderDisclosureAccepted = {},
            )
        controller.requestStart(ACCOUNT, GROUP, TextFieldValue(""))
        assertTrue(ownershipObservedByServiceStart)
        assertTrue(controller.hasDurableSession)
        assertTrue(platform.session.started)
    }

    /** Enqueue success alone cannot acquire the microphone or create a recognizer. */
    @Test
    fun captureWaitsForPromotionAndDuplicateReadyDoesNotRestart() {
        var acquisitions = 0
        val callbacks = mutableListOf<() -> Unit>()
        val f =
            queuedPromotionFixture(
                callbacks = callbacks,
                tryAcquireMicrophone = {
                    acquisitions++
                    true
                },
            )
        f.start()
        assertTrue(f.controller.hasDurableSession)
        assertTrue(f.controller.completionActionsEnabled)
        assertFalse(f.controller.ownsMicrophone)
        assertTrue(f.platform.sessions.isEmpty())
        callbacks[0]()
        callbacks[0]()
        assertEquals(1, acquisitions)
        assertEquals(1, f.platform.sessions.size)
        assertTrue(f.platform.session.started)
    }

    /** Even a synchronous acknowledgement must wait for the enqueue result to be accepted. */
    @Test
    fun synchronousReadyCannotCaptureWhenEnqueueIsRejected() {
        val f =
            fixture(
                draft = TextFieldValue("Keep"),
                startDurableSession = { _, ready ->
                    ready()
                    false
                },
            )
        f.start()
        assertTrue(f.platform.sessions.isEmpty())
        assertFalse(f.controller.ownsMicrophone)
        assertFalse(f.controller.hasDurableSession)
        f.assertFailed(reason = ConversationDictationFailure.Unknown)
    }

    /** Late acknowledgement/destruction from a cancelled session cannot touch its replacement. */
    @Test
    fun stalePromotionCallbacksCannotReviveOrDestroyReplacement() {
        val callbacks = mutableListOf<() -> Unit>()
        val f = queuedPromotionFixture(callbacks)
        f.start()
        val oldToken = requireNotNull(f.controller.notificationSessionToken)
        f.controller.cancel()
        callbacks[0]()
        assertTrue(f.platform.sessions.isEmpty())
        f.start()
        callbacks[0]()
        f.controller.onDurableServiceDestroyed(oldToken)
        f.controller.onDurableServiceStartFailed(oldToken)
        assertTrue(f.controller.hasDurableSession)
        assertTrue(f.platform.sessions.isEmpty())
        callbacks[1]()
        assertEquals(1, f.platform.sessions.size)
    }

    @Test
    fun throwingPromotionProbeFailsOnlyItsOwningSession() {
        val callbacks = mutableListOf<() -> Unit>()
        val platform = FakePlatform()
        val f = queuedPromotionFixture(callbacks, platform = platform)
        f.start()
        platform.recognitionAvailableFailure = IllegalStateException("probe failed")
        callbacks[0]()

        f.assertFailed(reason = ConversationDictationFailure.Unknown)
        assertFalse(f.controller.hasDurableSession)
        assertTrue(f.platform.sessions.isEmpty())
    }

    @Test
    fun replacementDuringPromotionProbeCannotBeFailedOrRevivedByOldCallback() {
        val callbacks = mutableListOf<() -> Unit>()
        val platform = FakePlatform()
        lateinit var f: Fixture
        f = queuedPromotionFixture(callbacks, platform = platform)
        f.drafts[OTHER_ACCOUNT to OTHER_GROUP] = TextFieldValue("Other")
        f.start()
        platform.onRecognitionAvailableCheck = {
            platform.onRecognitionAvailableCheck = null
            f.start(OTHER_ACCOUNT, OTHER_GROUP)
        }
        callbacks[0]()

        assertTrue(f.controller.isOwnedBy(OTHER_ACCOUNT, OTHER_GROUP))
        assertTrue(f.platform.sessions.isEmpty())
        callbacks[1]()
        assertEquals(1, f.platform.sessions.size)
    }

    private fun repeatManualNoSpeech(
        count: Int,
        listenMillis: Long,
    ): Fixture {
        val f = fixture()
        f.start()
        repeat(count) {
            f.platform.listener.onReady()
            f.scheduler.advanceBy(listenMillis)
            f.onError(ConversationDictationFailure.NoSpeech)
            assertTrue(f.isStarting)
            f.scheduler.advanceBy(500L)
        }
        assertTrue(f.controller.hasDurableSession)
        assertEquals(count + 1, f.platform.sessions.size)
        return f
    }

    private fun queuedPromotionFixture(
        callbacks: MutableList<() -> Unit>,
        platform: FakePlatform = FakePlatform(),
        tryAcquireMicrophone: () -> Boolean = { true },
    ): Fixture =
        fixture(
            draft = TextFieldValue("Keep"),
            platform = platform,
            startDurableSession = { _, ready ->
                callbacks += ready
                true
            },
            tryAcquireMicrophone = tryAcquireMicrophone,
        )
}
