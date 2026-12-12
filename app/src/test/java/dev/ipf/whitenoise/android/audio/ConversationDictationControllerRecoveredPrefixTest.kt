package dev.ipf.whitenoise.android.audio

import android.content.pm.ServiceInfo
import android.speech.SpeechRecognizer
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.ui.conversation.composer.ConversationDictationRecovery
import dev.ipf.whitenoise.android.ui.conversation.composer.dictationFailureRecovery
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@Suppress("LargeClass") // Kept from ConversationDictationControllerTest: these cases share one controller harness.
class ConversationDictationControllerRecoveredPrefixTest : ConversationDictationControllerHarness() {
    /** A failed reattach or recents swipe preserves existing failure text and its expiry. */
    @Test
    fun recoveredTranscriptNeedsNoReattachedServiceAndKeepsFailure() {
        var starts = 0
        val f =
            fixture(startDurableSession = { _, ready ->
                starts++
                if (starts == 1) ready()
                starts == 1
            })
        f.startSegment("body")
        val token = requireNotNull(f.controller.notificationSessionToken)
        f.controller.send()
        f.onError(ConversationDictationFailure.ProviderUnavailable)
        assertTrue(f.isIdle)
        f.controller.onDurableServiceDestroyed(token)
        f.controller.onTaskRemoved()
        f.controller.onAppForegrounded()
        f.assertIdle("body")
        assertFalse(f.controller.hasDurableSession)
        assertFalse(f.controller.foregroundMicrophoneRequired)
        assertEquals(1, starts)
        f.controller.dismissFailure()
    }

    /** Transcript-only failures retain the same native closure barrier as retained-PCM recovery. */
    @Test
    fun transcriptRecoveryReattachesOnlyAfterProviderCaptureClosure() {
        var starts = 0
        val f =
            fixture(
                platform = FakePlatform(deferCaptureCompletion = true),
                startDurableSession = { _, ready ->
                    starts++
                    ready()
                    true
                },
            )
        f.startDeferredSpeechSend("body", completeFirstCapture = true)
        assertTrue(f.isProcessing)
        f.controller.onTargetRemoved(ACCOUNT, GROUP)
        val failed = f.failed
        val closingCapture = f.platform.session
        f.destroyService()
        f.controller.onAppForegrounded()
        assertEquals(1, starts)
        assertTrue(f.controller.foregroundMicrophoneRequired)
        assertFalse(f.controller.hasDurableSession)
        closingCapture.completeCapture()
        assertEquals(2, starts)
        assertFalse(f.controller.foregroundMicrophoneRequired)
        assertTrue(f.controller.hasDurableSession)
        assertTrue(f.controller.state === failed)
        assertEquals("body", failed.retainedTranscript)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, f.controller.foregroundServiceType)
        assertEquals("", f.text)
        f.controller.dismissFailure()
    }

    /** A first foreground return releases the saved-text card only after real provider capture closure. */
    @Test
    fun recoveredForegroundFailureReleasesItsLeaseAfterDelayedNativeClosure() {
        val f = fixture(platform = FakePlatform(deferCaptureCompletion = true))
        val closingCapture = f.startDeferredSpeechSend("body", completeFirstCapture = true)
        f.onError(ConversationDictationFailure.ProviderUnavailable)
        assertTrue(f.failed.draftRecovered)
        assertEquals("body", f.text)
        f.editDraft("edited")
        f.controller.onAppForegrounded()
        assertTrue(f.controller.foregroundMicrophoneRequired)
        assertTrue(f.controller.hasDurableSession)
        closingCapture.completeCapture()
        assertFalse(f.controller.foregroundMicrophoneRequired)
        assertFalse(f.controller.hasDurableSession)
        f.assertIdle("edited", expectedWrites = 1)
    }

    /** A terminal error before any finish gesture still waits for the recognizer's real close callback. */
    @Test
    fun recognitionFailureBeforeFinishWaitsForDelayedNativeClosure() {
        val f = fixture(platform = FakePlatform(deferCaptureCompletion = true))
        f.start()
        val closingCapture = f.platform.session
        f.onError(ConversationDictationFailure.ProviderUnavailable)

        assertTrue(f.isFailed)
        assertTrue(closingCapture.cancelled)
        assertTrue(closingCapture.destroyed)
        assertTrue(f.controller.foregroundMicrophoneRequired)
        closingCapture.completeCapture()
        assertFalse(f.controller.foregroundMicrophoneRequired)
        assertEquals("", f.text)
        assertEquals(0, f.writes)
    }

    /** Returning before closure preserves the watchdog and only then reattaches non-microphone recovery. */
    @Test
    fun recoveryReattachWaitsForClosure() = checkDeferredRecoveryReattach(leaveForeground = false)

    /** A deferred foreground reattach must not turn into a fresh background service start. */
    @Test
    fun backgroundingCancelsDeferredReattach() = checkDeferredRecoveryReattach(leaveForeground = true)

    private fun checkDeferredRecoveryReattach(leaveForeground: Boolean) {
        var starts = 0
        val f =
            fixture(startDurableSession = { _, ready ->
                starts++
                ready()
                true
            })
        f.platform.deferCallerAudioFinish = true
        f.startPending()
        f.onError(ConversationDictationFailure.ProviderUnavailable)
        val failed = f.controller.state
        f.destroyService()
        f.controller.onAppForegrounded()
        assertEquals(1, starts)
        assertFalse(f.controller.hasDurableSession)
        assertTrue(f.controller.foregroundMicrophoneRequired)
        if (leaveForeground) {
            f.controller.onAppBackgrounded()
            f.controller.onTaskRemoved()
        }
        f.scheduler.advanceBy(1_000L)
        assertEquals(1, f.platform.forcedCallerAudioClosures)
        assertFalse(f.controller.foregroundMicrophoneRequired)
        assertTrue(f.controller.state === failed)
        assertTrue(f.platform.pendingCallerAudio)
        assertEquals(if (leaveForeground) 1 else 2, starts)
        if (leaveForeground) f.controller.onAppForegrounded()
        assertEquals(2, starts)
        assertTrue(f.controller.hasDurableSession)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, f.controller.foregroundServiceType)
        assertEquals("", f.text)
        f.controller.dismissFailure()
    }

    /** Retry cannot cancel the watchdog of a recorder that has not acknowledged closure yet. */
    @Test
    fun retryBeforeCaptureClosureStillForcesTheSameRecorderClosed() {
        val f = fixture()
        f.platform.deferCallerAudioFinish = true
        f.startPending()
        f.onError(ConversationDictationFailure.ProviderUnavailable)
        f.controller.retry()
        f.scheduler.advanceBy(1_000L)
        assertEquals(1, f.platform.forcedCallerAudioClosures)
        assertFalse(f.controller.foregroundMicrophoneRequired)
        assertTrue(f.platform.pendingCallerAudio)
        assertTrue(f.controller.hasDurableSession)
        f.controller.cancel()
    }

    /** Sealed-audio Retry reacquires foreground ownership and fences the previous lease's callbacks. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun retainedAudioRetryWaitsForItsOwnForegroundLeaseWithoutRecordingAgain() =
        runTest {
            val ready = mutableListOf<() -> Unit>()
            val sent = mutableListOf<String>()
            var acquisitions = 0
            var stops = 0
            val f =
                fixture(
                    targetValidationScope = this,
                    startDurableSession = { _, callback ->
                        ready += callback
                        true
                    },
                    stopDurableSession = { stops += 1 },
                    tryAcquireMicrophone = {
                        acquisitions += 1
                        true
                    },
                    sendTranscriptIfOriginUnchanged = recordPayloads(sent),
                )
            f.startPending()
            ready[0]()
            val oldToken = requireNotNull(f.controller.notificationSessionToken)
            f.onResult("body")
            f.scheduler.runDelay(500L)
            f.controller.send()
            f.retryNoSpeech()
            f.onError(ConversationDictationFailure.NoSpeech)
            advanceUntilIdle()
            assertTrue(f.controller.hasDurableSession)
            f.controller.onDurableServiceDestroyed(oldToken)
            assertFalse(f.controller.hasDurableSession)
            assertEquals(0, stops)
            assertTrue(f.platform.pendingCallerAudio)
            val generations = f.platform.sessions.size

            f.controller.retry()
            f.scheduler.runDelay(50L)
            assertEquals(2, ready.size)
            assertTrue(f.controller.hasDurableSession)
            assertTrue(oldToken != f.controller.notificationSessionToken)
            ready[0]()
            f.controller.onDurableServiceDestroyed(oldToken)
            f.controller.onDurableServiceStartFailed(oldToken)
            assertEquals(generations, f.platform.sessions.size)
            assertTrue(f.controller.hasDurableSession)
            ready[1]()
            f.scheduler.advanceBy(500L)
            assertEquals(1, acquisitions)
            f.finishPending("tail")
            advanceUntilIdle()
            assertTrue(sent.isEmpty())
            f.assertIdle("body tail")
            assertEquals(1, stops)
        }

    /** A queued old closure cannot narrow a new capture while its logical state is being installed. */
    @Test
    fun oldDiscardClosureCannotClearReplacementMicrophoneBeforeTargetPublication() {
        var onDraftRead: () -> Unit = {}
        var oldClosures = 0
        val f = fixture(onDraftRead = { onDraftRead() })
        f.start()
        f.platform.pendingCallerAudio = true
        f.platform.tracksCallerAudioDisposal = true
        f.platform.discardCaptureActive = true
        f.platform.deferDiscardClosure = true
        f.drafts[OTHER_ACCOUNT to OTHER_GROUP] = TextFieldValue("")
        assertFalse(f.start(OTHER_ACCOUNT, OTHER_GROUP))
        val oldClosure = requireNotNull(f.platform.discardClosureCallback)
        f.platform.discardCaptureActive = false
        oldClosure()
        onDraftRead = {
            assertTrue(f.isIdle)
            onDraftRead = {}
            oldClosure()
            oldClosures++
        }
        assertTrue(f.start(OTHER_ACCOUNT, OTHER_GROUP))
        assertEquals(1, oldClosures)
        assertEquals(
            OTHER_GROUP,
            f.controller.state.target
                ?.groupIdHex,
        )
        assertTrue(f.controller.foregroundMicrophoneRequired)
        assertTrue(f.controller.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0)
        oldClosure()
        assertTrue(f.controller.foregroundMicrophoneRequired)
        f.controller.cancel()
    }

    /** A rejected Retry launch preserves sealed audio and releases its pending foreground lease. */
    @Test
    fun rejectedRetainedAudioRetryKeepsRecoveryDataWithoutForegroundControls() {
        var starts = 0
        var stops = 0
        val f =
            fixture(
                startDurableSession = { _, ready ->
                    starts += 1
                    if (starts == 1) ready()
                    starts == 1
                },
                stopDurableSession = { stops += 1 },
            )
        f.startPendingSegment("body")
        f.controller.send()
        f.onError(ConversationDictationFailure.ProviderUnavailable)
        assertTrue(f.controller.hasDurableSession)
        f.destroyService()
        val sessions = f.platform.sessions.size
        f.controller.retry()
        f.scheduler.advanceBy(500L)
        assertEquals(sessions, f.platform.sessions.size)
        f.assertFailed(retained = "body", expectedText = "body")
        assertTrue(f.platform.pendingCallerAudio)
        assertFalse(f.controller.hasDurableSession)
        assertEquals(1, stops)
    }

    /** Queue exhaustion cannot cancel the explicit Send already staged after native capture closure. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun pendingExplicitSendSurvivesSealedAudioQueueBecomingEmpty() =
        runTest {
            val sent = mutableListOf<String>()
            val f = sendFixture(this, draft = TextFieldValue(""), send = recordPayloads(sent, claimDispatch = true))
            f.startPendingSegment("recognized body")
            f.controller.send()
            f.onError(ConversationDictationFailure.ProviderUnavailable)
            f.controller.sendRecognizedText()
            assertTrue(f.isProcessing)
            f.platform.pendingCallerAudio = false
            f.controller.retry()
            advanceUntilIdle()
            assertEquals(listOf("recognized body"), sent)
            f.assertIdle("")
        }

    /**
     * A pipe stall that pre-requeues the chunk consumes one budget per callback,
     * after the one-time short-settle exemption.
     */
    @Test
    fun stopBoundsAlternatingFailuresAfterCallerAudioWasPreRequeued() {
        listOf<ConversationDictationFailure?>(
            null,
            ConversationDictationFailure.ProviderDisconnected,
        ).forEach { stalledProviderCallback ->
            val f = fixture()
            f.startPendingSegment("first")
            f.controller.paste()

            f.onError(ConversationDictationFailure.NoSpeech)
            f.scheduler.runDelay(50L)
            f.platform.session.callerAudioRetryAvailable = false
            if (stalledProviderCallback == null) f.onResult(null) else f.onError(stalledProviderCallback)
            f.scheduler.runDelay(if (stalledProviderCallback == null) 50L else 500L)
            if (stalledProviderCallback != null) {
                f.onError(ConversationDictationFailure.NoSpeech)
                f.scheduler.runDelay(500L)
            }
            f.onError(ConversationDictationFailure.NoSpeech)
            assertEquals(if (stalledProviderCallback == null) 4 else 5, f.platform.sessions.size)
            assertTrue(f.controller.hasDurableSession)
            f.assertFailed(retained = "first", expectedText = "first")
            f.controller.dismissFailure()
            assertFalse(f.controller.hasDurableSession)
        }
    }

    /** A finishing tail gives the provider time to release capacity before retrying retained PCM. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sendBacksOffDisconnectedAndBusyTailWithoutRenderingRetryControls() =
        runTest {
            val sent = mutableListOf<String>()
            val f = sendFixture(this, draft = TextFieldValue(""), send = recordPayloads(sent))
            f.startPendingSegment("recognized body")
            f.controller.send()

            val disconnectedGeneration = f.platform.listener
            disconnectedGeneration.onError(ConversationDictationFailure.ProviderDisconnected)
            assertEquals(2, f.platform.sessions.size)
            assertTrue(f.isStarting)
            assertEquals("", f.text)
            disconnectedGeneration.onError(ConversationDictationFailure.ProviderDisconnected)
            f.scheduler.advanceBy(499L)
            assertEquals(2, f.platform.sessions.size)
            f.scheduler.advanceBy(1L)
            assertEquals(3, f.platform.sessions.size)

            f.onError(ConversationDictationFailure.RecognizerBusy)
            assertTrue(f.isStarting)
            f.scheduler.advanceBy(999L)
            assertEquals(3, f.platform.sessions.size)
            assertTrue(f.isStarting)
            f.scheduler.advanceBy(1L)
            assertEquals(4, f.platform.sessions.size)

            f.finishPending("recovered tail")
            advanceUntilIdle()
            assertEquals(listOf("recognized body recovered tail"), sent)
            assertTrue(f.isIdle)
            assertFalse(f.controller.hasDurableSession)
        }

    /** Cancel during retained-tail backoff fences the timeout and discards audio ownership once. */
    @Test
    fun cancelDuringRetainedTailBackoffPreventsAReplacementGeneration() {
        val f = fixture()
        f.startPendingSegment("recognized body")
        f.controller.paste()
        f.onError(ConversationDictationFailure.ProviderDisconnected)
        assertEquals(2, f.platform.sessions.size)

        f.controller.cancel()
        f.scheduler.advanceBy(500L)

        assertEquals(2, f.platform.sessions.size)
        f.assertIdle("")
        assertFalse(f.controller.hasDurableSession)
    }

    /** A drained tail finalizes instead of reopening a recognizer when its backoff expires. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun retainedTailBackoffRechecksPendingAudioBeforeStarting() =
        runTest {
            val f = fixture(targetValidationScope = this)
            f.startPendingSegment("recognized body")
            f.controller.paste()
            f.onError(ConversationDictationFailure.ProviderDisconnected)
            assertEquals(2, f.platform.sessions.size)

            f.platform.pendingCallerAudio = false
            f.scheduler.advanceBy(500L)
            advanceUntilIdle()

            assertEquals(2, f.platform.sessions.size)
            f.assertIdle("recognized body")
            assertFalse(f.controller.hasDurableSession)
        }

    /** Exhaustion honors an explicit Send once; later audio recovery inserts only its unsent suffix. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun stopBoundsRetainedCallerAudioRetriesBeforeCompletingRequestedSend() =
        runTest {
            val sent = mutableListOf<String>()
            val f = sendFixture(this, draft = TextFieldValue(""), send = recordPayloads(sent))
            f.startPendingSegment("first")
            f.controller.send()
            f.retryNoSpeech()
            f.onError(ConversationDictationFailure.NoSpeech)
            advanceUntilIdle()

            assertTrue(sent.isEmpty())
            assertTrue(f.controller.hasDurableSession)
            val failed =
                f.assertFailed(
                    reason = ConversationDictationFailure.SendBlocked,
                    cause = ConversationDictationFailure.NoSpeech,
                    retained = "first",
                    expectedText = "first",
                )
            assertTrue(failed.recognitionIncomplete)
            assertTrue(f.controller.canRetryRetainedAudio)

            f.controller.retry()
            f.scheduler.runDelay(50L)
            f.finishPending("recovered tail")
            advanceUntilIdle()

            assertTrue(sent.isEmpty())
            f.assertIdle("first recovered tail")
            assertFalse(f.controller.hasDurableSession)
        }

    /** Pending-row publication consumes prefix authority without cancelling the accepted transport. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun recognizedPrefixPendingPublicationRetainsTailWithoutOwningTransport() =
        runTest {
            val transport = CompletableDeferred<Boolean>()
            val sent = mutableListOf<String>()
            val f =
                sendFixture(this, draft = TextFieldValue("")) {
                    assertTrue(it.beginDispatch())
                    sent += it.payload
                    it.onPendingShown()
                    transport.await()
                }
            failRecognizedTail(f, send = true)
            f.controller.sendRecognizedText()
            runCurrent()
            assertEquals(listOf("first"), sent)
            assertTrue(f.controller.canRetryRetainedAudio)
            assertEquals("", f.text)
            assertEquals(1, f.controller.pendingSendRevision(ACCOUNT, GROUP))
            f.controller.retry()
            f.scheduler.runDelay(50L)
            f.platform.listener.onReady()
            f.platform.listener.onEndOfSpeech()
            val recovering = f.controller.state
            assertTrue(recovering is ConversationDictationState.Processing)
            assertFalse(f.controller.completionControlsRequired)
            transport.complete(false)
            runCurrent()
            assertTrue(f.controller.state === recovering)
            assertTrue(f.platform.pendingCallerAudio)
            assertEquals(listOf("first"), sent)
            assertEquals(1, f.controller.pendingSendRevision(ACCOUNT, GROUP))
            f.finishPending("tail")
            advanceUntilIdle()
            assertEquals("tail", f.text)
        }

    /** Explicit Paste can recover a prefix from either failed completion choice without another recognizer. */
    @Test
    fun recognizedPrefixPasteRemainsAvailableWhileFailedTailIsRetained() {
        listOf(false, true).forEach { send ->
            val f = fixture()
            failRecognizedTail(f, send)
            val generations = f.platform.sessions.size
            f.platform.tracksCallerAudioDisposal = true
            f.controller.paste()
            assertEquals("first", f.text)
            assertEquals(generations, f.platform.sessions.size)
            assertTrue(f.platform.pendingCallerAudio)
            assertTrue(f.controller.hasDurableSession)
            assertTrue(f.controller.recoveryHandedToComposer)
            assertFalse(f.controller.completionControlsRequired)
        }
    }

    /** An explicit prefix attempt respects edits and unavailable validation while retaining audio. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun recognizedPrefixSendPreservesDraftFenceAndTargetValidation() =
        runTest {
            for (mode in listOf("draft", "validation")) {
                val sent = mutableListOf<String>()
                val f =
                    sendFixture(
                        this,
                        draft = TextFieldValue(""),
                        targetValidator = { _, _ ->
                            if (mode == "validation") {
                                ConversationDictationTargetValidation.Indeterminate
                            } else {
                                ConversationDictationTargetValidation.Available
                            }
                        },
                        send = recordPayloads(sent),
                    )
                failRecognizedTail(f, send = true)
                if (mode == "draft") f.editDraft("Another writer")
                advanceUntilIdle()
                assertTrue(sent.isEmpty())
                assertTrue(f.platform.pendingCallerAudio)
                f.assertFailed(
                    reason = ConversationDictationFailure.SendBlocked,
                    retained = "first",
                    expectedText = if (mode == "draft") "Another writer" else "first",
                )
            }
        }

    /** Saved prefix ownership cannot turn an unreadable or absent audio queue into another Send. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun handedOffBlockedSendRetryFailsClosedWithoutPendingAudioEvidence() =
        runTest {
            for (unreadable in listOf(false, true)) {
                var acceptSend = false
                var attempts = 0
                val sent = mutableListOf<String>()
                val f =
                    sendFixture(this, draft = TextFieldValue("")) {
                        attempts++
                        (acceptSend && it.beginDispatch()).also { claimed -> if (claimed) sent += it.payload }
                    }
                failRecognizedTail(f, send = true)
                advanceUntilIdle()
                val failed = f.assertFailed(reason = ConversationDictationFailure.SendBlocked, expectedText = "first")
                assertTrue(f.controller.recoveryHandedToComposer)
                val sessions = f.platform.sessions.size
                val captures = f.platform.captureSessionsStarted
                val generation = f.controller.notificationActionGeneration
                f.platform.tracksCallerAudioDisposal = true
                acceptSend = true
                f.platform.onCallerAudioStateRead = { if (unreadable) error("audio state unavailable") else false }
                repeat(2) { f.controller.retry() }
                f.scheduler.advanceBy(500L)
                runCurrent()
                assertTrue(f.controller.state === failed)
                assertEquals(generation, f.controller.notificationActionGeneration)
                assertEquals(sessions, f.platform.sessions.size)
                assertEquals(captures, f.platform.captureSessionsStarted)
                assertEquals(0, attempts)
                assertTrue(sent.isEmpty())
                assertTrue(f.platform.pendingCallerAudio)
                assertEquals(0, f.platform.discardedCallerAudio)
                assertEquals("first", f.text)
            }
        }

    /** One positive Retry admission cannot be replaced by a contradictory probe and old SendBlocked intent. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun handedOffAudioRetryUsesOneAdmissionReadAndNeverResendsRejectedPrefix() =
        runTest {
            for (unreadable in listOf(false, true)) {
                var acceptSend = false
                val sent = mutableListOf<String>()
                val f =
                    sendFixture(this, draft = TextFieldValue("")) {
                        (acceptSend && it.beginDispatch()).also { claimed -> if (claimed) sent += it.payload }
                    }
                failRecognizedTail(f, send = true)
                advanceUntilIdle()
                f.assertFailed(reason = ConversationDictationFailure.SendBlocked)
                assertTrue(f.controller.recoveryHandedToComposer)
                val captures = f.platform.captureSessionsStarted
                var reads = 0
                acceptSend = true
                f.platform.onCallerAudioStateRead = {
                    when {
                        ++reads == 1 -> true
                        unreadable -> error("audio state changed")
                        else -> false
                    }
                }
                f.controller.retry()
                assertEquals(1, reads)
                assertTrue(f.isStarting)
                assertFalse(f.controller.completionControlsRequired)
                assertTrue(f.platform.pendingCallerAudio)
                assertEquals("first", f.text)
                f.platform.onCallerAudioStateRead = null
                f.scheduler.runDelay(50L)
                f.finishPending("tail")
                advanceUntilIdle()
                assertEquals(captures, f.platform.captureSessionsStarted)
                assertTrue(sent.isEmpty())
                f.assertIdle("first tail")
            }
        }

    /** Android's distinct outcomes preserve timeout retries without labelling a no-match as silence. */
    @Test
    fun noMatchAndSpeechTimeoutHaveDistinctRecoveryOutcomes() {
        assertEquals(
            ConversationDictationFailure.NoMatch,
            SpeechRecognizer.ERROR_NO_MATCH.toConversationDictationFailure(),
        )
        assertEquals(
            ConversationDictationFailure.NoSpeech,
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT.toConversationDictationFailure(),
        )
        assertEquals(
            ConversationDictationRecovery.Retry,
            dictationFailureRecovery(ConversationDictationFailure.NoMatch),
        )
    }

    /** Capture closure, not provider teardown or elapsed time, keeps an unresolved Send blocked. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun failedSendNeverDispatchesAPrefixAfterActualCaptureClosure() =
        runTest {
            var sends = 0
            val f =
                sendFixture(this, draft = TextFieldValue(""), platform = FakePlatform(deferCaptureCompletion = true)) {
                    it.beginDispatch().also { claimed -> if (claimed) sends++ }
                }
            f.platform.deferCallerAudioFinish = true
            f.exhaustPendingFinalSend()
            advanceUntilIdle()
            assertEquals(0, sends)
            assertTrue(f.controller.foregroundMicrophoneRequired)
            f.platform.callerAudioFinishCallback?.invoke()
            advanceUntilIdle()
            assertEquals(0, sends)
            assertFalse(f.controller.foregroundMicrophoneRequired)
            assertTrue(f.platform.pendingCallerAudio)
        }

    /** A provider-owned recognition failure cannot masquerade as a successful complete Send. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerOwnedTerminalFailureRetainsTextWithoutAutomaticPrefixSend() =
        runTest {
            val sent = mutableListOf<String>()
            val f =
                sendFixture(
                    this,
                    draft = TextFieldValue(""),
                    platform = FakePlatform(deferCaptureCompletion = true),
                    send = recordPayloads(sent, claimDispatch = true),
                )
            val closing = f.startDeferredSpeechSend("first")
            f.onError(ConversationDictationFailure.ProviderUnavailable)
            advanceUntilIdle()
            assertTrue(sent.isEmpty())
            assertTrue(f.controller.foregroundMicrophoneRequired)
            closing.completeCapture()
            advanceUntilIdle()
            assertTrue(sent.isEmpty())
            assertFalse(f.controller.foregroundMicrophoneRequired)
            assertTrue(f.isIdle)
        }

    /** A draft read outage after native closure cannot escape the Send guard or dispatch stale text. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun explicitPrefixClosureRejectsUnavailableDraftReadWithoutLosingSavedText() =
        runTest {
            var readUnavailable = false
            var sends = 0
            val f =
                fixture(
                    platform = FakePlatform(deferCaptureCompletion = true),
                    targetValidationScope = this,
                    onDraftRead = { if (readUnavailable) error("draft read unavailable") },
                    sendTranscriptIfOriginUnchanged = countSend { sends++ },
                )
            val closing = f.startDeferredSpeechSend("first")
            f.onError(ConversationDictationFailure.ProviderUnavailable)
            assertEquals("first", f.text)
            readUnavailable = true
            closing.completeCapture()
            advanceUntilIdle()
            assertEquals(0, sends)
            assertFalse(f.controller.foregroundMicrophoneRequired)
            f.assertIdle("first")
        }

    /** The closure watchdog consumes Send before a synchronous forced-close callback is allowed to run. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun expiredCaptureClosureCannotReviveExplicitPrefixSend() =
        runTest {
            var sends = 0
            val f =
                sendFixture(
                    this,
                    draft = TextFieldValue(""),
                    platform = FakePlatform(deferCaptureCompletion = true),
                    send = countSend { sends++ },
                )
            f.platform.deferCallerAudioFinish = true
            f.exhaustPendingFinalSend()
            val lateClose = f.platform.callerAudioFinishCallback
            f.scheduler.advanceBy(1_000L)
            advanceUntilIdle()
            assertEquals(0, sends)
            assertTrue(f.controller.recoveryHandedToComposer)
            assertFalse(f.controller.completionControlsRequired)
            lateClose?.invoke()
            advanceUntilIdle()
            assertEquals(0, sends)
            assertTrue(f.platform.pendingCallerAudio)
        }

    /** An unavailable post-submit draft read cannot recreate the consumed prefix on audio Retry. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun submittedPrefixSurvivesUnavailableDraftReadWithoutClaimingCurrentOwnership() =
        runTest {
            var readUnavailable = false
            val sent = mutableListOf<String>()
            val f =
                fixture(
                    onDraftRead = { if (readUnavailable) error("draft read unavailable") },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = {
                        assertTrue(it.beginDispatch())
                        sent += it.payload
                        readUnavailable = true
                        it.onPendingShown()
                        true
                    },
                )
            failRecognizedTail(f, send = true)
            f.controller.sendRecognizedText()
            advanceUntilIdle()
            assertEquals(listOf("first"), sent)
            assertFalse(f.controller.canRetryRecoveredSend)
            assertTrue(f.controller.recoveryHandedToComposer)
            readUnavailable = false
            f.editDraft("New draft")
            f.controller.retry()
            f.scheduler.runDelay(50L)
            f.finishPending("tail")
            advanceUntilIdle()
            assertEquals("New draft tail", f.text)
            assertEquals(listOf("first"), sent)
        }

    /** Nothing may dispatch when no provider-final text has been accepted. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun explicitSendWithOnlyFailedAudioRetainsRecoveryWithoutDispatch() =
        runTest {
            var sends = 0
            val f = sendFixture(this, draft = TextFieldValue("Existing"), send = countSend { sends++ })
            f.startPending()
            f.controller.send()
            f.platform.session.callerAudioFinalChunk = true
            exhaustFinalNoMatch(f)
            advanceUntilIdle()
            assertEquals(0, sends)
            assertEquals("Existing", f.text)
            assertTrue(f.controller.canRetryRetainedAudio)
            assertFalse(f.failed.draftRecovered)
        }

    /** Newly recognized unsaved tail text must restore recovery controls rather than hide behind a saved prefix. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun failedTailDraftWriteRevokesComposerHandoffWithoutResendingSubmittedPrefix() =
        runTest {
            var allowWrite = true
            val sent = mutableListOf<String>()
            val f =
                fixture(
                    allowDraftWrite = { allowWrite },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = recordPayloads(sent, claimDispatch = true),
                )
            failRecognizedTail(f, send = true)
            f.controller.sendRecognizedText()
            advanceUntilIdle()
            assertTrue(f.controller.recoveryHandedToComposer)
            allowWrite = false
            f.controller.retry()
            f.scheduler.runDelay(50L)
            f.finishPending("tail")
            advanceUntilIdle()
            assertFalse(f.controller.recoveryHandedToComposer)
            assertTrue(f.controller.completionControlsRequired)
            assertTrue(f.controller.hasUnrecoveredTranscript)
            assertEquals("", f.text)
            assertEquals(listOf("first"), sent)
            allowWrite = true
            f.controller.retry()
            advanceUntilIdle()
            assertEquals(listOf("first"), sent)
            f.assertIdle("tail")
        }

    /** An unconfirmed dispatch keeps its existing warning and cannot consume a second send gesture. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun explicitPrefixDispatchUnknownKeepsBothAudioAndTransportProtection() =
        runTest {
            var sends = 0
            val f = sendFixture(this, draft = TextFieldValue(""), send = dispatchUnknownSend { sends++ })
            f.startPending()
            f.platform.tracksCallerAudioDisposal = true
            f.onResult("first")
            f.scheduler.runDelay(500L)
            f.controller.send()
            f.platform.session.callerAudioFinalChunk = true
            exhaustFinalNoMatch(f)
            f.controller.sendRecognizedText()
            advanceUntilIdle()
            f.assertFailed(reason = ConversationDictationFailure.DeliveryUnknown, expectedText = "first")
            assertTrue(f.platform.pendingCallerAudio)
            f.controller.retry()
            f.controller.send()
            f.controller.sendRecognizedText()
            f.controller.onAppForegrounded()
            advanceUntilIdle()
            val access = f.controller.composerAccess(ACCOUNT, GROUP)
            assertEquals(ConversationDictationComposerPhase.Protected, access.phase)
            f.controller.retryComposerAudio(access)
            f.controller.discardComposerAudio(access)
            f.scheduler.sleepWithoutDispatch(35 * 60 * 1_000L)
            f.controller.onAppForegrounded()
            f.controller.retry()
            assertFalse(f.start())
            assertTrue(f.platform.pendingCallerAudio)
            assertEquals(0, f.platform.discardedCallerAudio)
            assertEquals(1, sends)
            f.assertFailed(reason = ConversationDictationFailure.DeliveryUnknown)
        }

    /** A provider feed failure never acknowledges incomplete PCM merely because Send uses accepted text. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun explicitSendAfterCallerAudioFailurePreservesUnacknowledgedInput() =
        runTest {
            val sent = mutableListOf<String>()
            val f = sendFixture(this, draft = TextFieldValue(""), send = recordPayloads(sent, claimDispatch = true))
            f.startPending()
            f.platform.tracksCallerAudioDisposal = true
            f.onResult("first")
            f.scheduler.runDelay(500L)
            f.controller.send()
            val failedGeneration = f.platform.session
            failedGeneration.callerAudioFeedComplete = false
            f.platform.listener.onCallerAudioFailure(ConversationDictationCallerAudioFailure.CaptureFailed) { true }
            advanceUntilIdle()
            assertTrue(sent.isEmpty())
            assertEquals(0, failedGeneration.acknowledgedCallerAudio)
            assertTrue(f.platform.pendingCallerAudio)
            assertTrue(f.controller.canRetryRetainedAudio)
        }

    @Test
    fun repeatedFinalNoMatchKeepsEditedDraftAndUnresolvedRecovery() {
        var expired = 0
        val f = fixture(onRecoveryExpired = { expired++ })
        f.exhaustPendingFinalSend()
        assertTrue(f.failed.draftRecovered)
        f.editDraft("New draft")
        f.controller.retry()
        f.scheduler.runDelay(50L)
        f.platform.session.callerAudioFinalChunk = true
        exhaustFinalNoMatch(f)
        val failed = f.assertFailed(retained = "first", expectedText = "New draft")
        assertFalse(failed.draftRecovered)
        assertTrue(f.controller.canRetryRetainedAudio)
        assertFalse(f.controller.canRetryRecoveredSend)
        assertEquals(1, f.writes)
        assertEquals(1, f.controller.completionRevision(ACCOUNT, GROUP))
        f.scheduler.sleepWithoutDispatch(30 * 60 * 1_000L)
        f.controller.onAppForegrounded()
        assertEquals(1, expired)
        assertTrue(f.isFailed)
        assertTrue(f.platform.pendingCallerAudio)
        assertFalse(f.controller.hasDurableSession)
        assertEquals("New draft", f.text)
    }

    /** Unsealed, nonfinal, incompletely supplied and timed-out input still gets bounded retries. */
    @Test
    fun finalNoMatchPolicyDoesNotReplaceExistingTransientRetries() {
        for (mode in listOf("nonfinal", "incomplete", "timeout")) {
            val f = fixture()
            f.startPending()
            f.controller.paste()
            val session = f.platform.session
            session.callerAudioFinalChunk = mode != "nonfinal"
            session.callerAudioFeedComplete = mode != "incomplete"
            f.onError(
                if (mode == "timeout") ConversationDictationFailure.NoSpeech else ConversationDictationFailure.NoMatch,
            )
            assertTrue(f.isStarting)
            assertEquals(1, session.retriedCallerAudioWithFollowingAudio)
            assertEquals(0, session.acknowledgedCallerAudio)
            f.scheduler.runDelay(50L)
            assertEquals(2, f.platform.sessions.size)
        }
    }

    /** The same no-match while recording can gain context from following PCM. */
    @Test
    fun recordingNoMatchStillCoalescesFollowingCallerAudio() {
        val f = fixture()
        f.startPending()
        f.platform.session.callerAudioFinalChunk = true
        f.onError(ConversationDictationFailure.NoMatch)
        assertEquals(1, f.platform.session.retriedCallerAudioWithFollowingAudio)
        assertTrue(f.isStarting)
    }

    /** Digital silence is acknowledged before final no-match recovery, never inferred from error 7 alone. */
    @Test
    fun finalNoMatchAcknowledgesOnlyFullyFedKnownSilentAudio() {
        val f = fixture()
        f.startPendingSegment("first")
        f.controller.paste()
        val session = f.platform.session
        session.callerAudioFinalChunk = true
        session.callerAudioHasSpeech = false
        f.platform.pendingCallerAudio = false
        f.onError(ConversationDictationFailure.NoMatch)
        assertEquals(1, session.acknowledgedCallerAudio)
        f.assertIdle("first")
    }

    private fun Fixture.startDeferredSpeechSend(
        segment: String,
        completeFirstCapture: Boolean = false,
    ): FakeSession {
        start()
        if (completeFirstCapture) platform.session.completeCapture()
        onResult(segment)
        scheduler.advanceBy(500L)
        platform.listener.onBeginningOfSpeech()
        controller.send()
        return platform.session
    }

    private fun Fixture.exhaustPendingFinalSend() {
        startPendingSegment("first")
        controller.send()
        platform.session.callerAudioFinalChunk = true
        exhaustFinalNoMatch(this)
    }
}
