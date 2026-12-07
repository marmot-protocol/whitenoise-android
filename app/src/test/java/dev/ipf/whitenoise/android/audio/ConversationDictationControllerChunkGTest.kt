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
class ConversationDictationControllerChunkGTest : ConversationDictationControllerHarness() {
    /** A failed reattach or recents swipe preserves existing failure text and its expiry. */
    @Test
    fun recoveredTranscriptNeedsNoReattachedServiceAndKeepsFailure() {
        var starts = 0
        val fixture =
            fixture(draft = TextFieldValue(""), startDurableSession = { _, ready ->
                starts++
                if (starts == 1) ready()
                starts == 1
            })
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onResult("body")
        fixture.scheduler.advanceBy(500L)
        val token = requireNotNull(fixture.controller.notificationSessionToken)
        fixture.controller.send()
        fixture.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        fixture.controller.onDurableServiceDestroyed(token)
        fixture.controller.onTaskRemoved()
        fixture.controller.onAppForegrounded()
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        assertFalse(fixture.controller.hasDurableSession)
        assertFalse(fixture.controller.foregroundMicrophoneRequired)
        assertEquals(1, starts)
        assertEquals("body", fixture.drafts.getValue(key()).text)
        fixture.controller.dismissFailure()
    }

    /** Transcript-only failures retain the same native closure barrier as retained-PCM recovery. */
    @Test
    fun transcriptRecoveryReattachesOnlyAfterProviderCaptureClosure() {
        var starts = 0
        val fixture =
            fixture(
                draft = TextFieldValue(""),
                platform = FakePlatform(deferCaptureCompletion = true),
                startDurableSession = { _, ready ->
                    starts++
                    ready()
                    true
                },
            )
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.session.completeCapture()
        fixture.platform.listener.onResult("body")
        fixture.scheduler.advanceBy(500L)
        fixture.platform.listener.onBeginningOfSpeech()
        fixture.controller.send()
        assertTrue(fixture.controller.state is ConversationDictationState.Processing)
        fixture.controller.onTargetRemoved(ACCOUNT, GROUP)
        val failed = fixture.controller.state as ConversationDictationState.Failed
        val closingCapture = fixture.platform.session
        fixture.controller.onDurableServiceDestroyed(requireNotNull(fixture.controller.notificationSessionToken))
        fixture.controller.onAppForegrounded()
        assertEquals(1, starts)
        assertTrue(fixture.controller.foregroundMicrophoneRequired)
        assertFalse(fixture.controller.hasDurableSession)
        closingCapture.completeCapture()
        assertEquals(2, starts)
        assertFalse(fixture.controller.foregroundMicrophoneRequired)
        assertTrue(fixture.controller.hasDurableSession)
        assertTrue(fixture.controller.state === failed)
        assertEquals("body", failed.retainedTranscript)
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            fixture.controller.foregroundServiceType,
        )
        assertEquals("", fixture.drafts.getValue(key()).text)
        fixture.controller.dismissFailure()
    }

    /** A first foreground return releases the saved-text card only after real provider capture closure. */
    @Test
    fun recoveredForegroundFailureReleasesItsLeaseAfterDelayedNativeClosure() {
        val f = fixture(draft = TextFieldValue(""), platform = FakePlatform(deferCaptureCompletion = true))
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        f.platform.session.completeCapture()
        f.platform.listener.onResult("body")
        f.scheduler.advanceBy(500L)
        f.platform.listener.onBeginningOfSpeech()
        f.controller.send()
        val closingCapture = f.platform.session
        f.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
        assertTrue((f.controller.state as ConversationDictationState.Failed).draftRecovered)
        assertEquals("body", f.drafts.getValue(key()).text)
        f.edit(key(), TextFieldValue("edited"))
        f.controller.onAppForegrounded()
        assertTrue(f.controller.foregroundMicrophoneRequired)
        assertTrue(f.controller.hasDurableSession)
        closingCapture.completeCapture()
        assertFalse(f.controller.foregroundMicrophoneRequired)
        assertFalse(f.controller.hasDurableSession)
        assertEquals("edited", f.drafts.getValue(key()).text)
        assertEquals(1, f.writes)
        assertTrue(f.controller.state is ConversationDictationState.Idle)
    }

    /** A terminal error before any finish gesture still waits for the recognizer's real close callback. */
    @Test
    fun recognitionFailureBeforeFinishWaitsForDelayedNativeClosure() {
        val f = fixture(draft = TextFieldValue(""), platform = FakePlatform(deferCaptureCompletion = true))
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        val closingCapture = f.platform.session

        f.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)

        assertTrue(f.controller.state is ConversationDictationState.Failed)
        assertTrue(closingCapture.cancelled)
        assertTrue(closingCapture.destroyed)
        assertTrue(f.controller.foregroundMicrophoneRequired)
        closingCapture.completeCapture()
        assertFalse(f.controller.foregroundMicrophoneRequired)
        assertEquals("", f.drafts.getValue(key()).text)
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
        val fixture =
            fixture(draft = TextFieldValue(""), startDurableSession = { _, ready ->
                starts++
                ready()
                true
            })
        fixture.platform.pendingCallerAudio = true
        fixture.platform.deferCallerAudioFinish = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
        val failed = fixture.controller.state
        fixture.controller.onDurableServiceDestroyed(requireNotNull(fixture.controller.notificationSessionToken))
        fixture.controller.onAppForegrounded()
        assertEquals(1, starts)
        assertFalse(fixture.controller.hasDurableSession)
        assertTrue(fixture.controller.foregroundMicrophoneRequired)
        if (leaveForeground) {
            fixture.controller.onAppBackgrounded()
            fixture.controller.onTaskRemoved()
        }
        fixture.scheduler.advanceBy(1_000L)
        assertEquals(1, fixture.platform.forcedCallerAudioClosures)
        assertFalse(fixture.controller.foregroundMicrophoneRequired)
        assertTrue(fixture.controller.state === failed)
        assertTrue(fixture.platform.pendingCallerAudio)
        assertEquals(if (leaveForeground) 1 else 2, starts)
        if (leaveForeground) fixture.controller.onAppForegrounded()
        assertEquals(2, starts)
        assertTrue(fixture.controller.hasDurableSession)
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            fixture.controller.foregroundServiceType,
        )
        assertEquals("", fixture.drafts.getValue(key()).text)
        fixture.controller.dismissFailure()
    }

    /** Retry cannot cancel the watchdog of a recorder that has not acknowledged closure yet. */
    @Test
    fun retryBeforeCaptureClosureStillForcesTheSameRecorderClosed() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.platform.pendingCallerAudio = true
        fixture.platform.deferCallerAudioFinish = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
        fixture.controller.retry()
        fixture.scheduler.advanceBy(1_000L)
        assertEquals(1, fixture.platform.forcedCallerAudioClosures)
        assertFalse(fixture.controller.foregroundMicrophoneRequired)
        assertTrue(fixture.platform.pendingCallerAudio)
        assertTrue(fixture.controller.hasDurableSession)
        fixture.controller.cancel()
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
            val fixture =
                fixture(
                    draft = TextFieldValue(""),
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
                    sendTranscriptIfOriginUnchanged = {
                        sent += it.payload
                        true
                    },
                )
            fixture.platform.pendingCallerAudio = true
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            ready[0]()
            val oldToken = requireNotNull(fixture.controller.notificationSessionToken)
            fixture.platform.listener.onResult("body")
            fixture.scheduler.runDelay(500L)
            fixture.controller.send()
            repeat(2) {
                fixture.platform.listener.onError(ConversationDictationFailure.NoSpeech)
                fixture.scheduler.runDelay(50L)
            }
            fixture.platform.listener.onError(ConversationDictationFailure.NoSpeech)
            advanceUntilIdle()
            assertTrue(fixture.controller.hasDurableSession)
            fixture.controller.onDurableServiceDestroyed(oldToken)
            assertFalse(fixture.controller.hasDurableSession)
            assertEquals(0, stops)
            assertTrue(fixture.platform.pendingCallerAudio)
            val generations = fixture.platform.sessions.size

            fixture.controller.retry()
            fixture.scheduler.runDelay(50L)
            assertEquals(2, ready.size)
            assertTrue(fixture.controller.hasDurableSession)
            assertTrue(oldToken != fixture.controller.notificationSessionToken)
            ready[0]()
            fixture.controller.onDurableServiceDestroyed(oldToken)
            fixture.controller.onDurableServiceStartFailed(oldToken)
            assertEquals(generations, fixture.platform.sessions.size)
            assertTrue(fixture.controller.hasDurableSession)
            ready[1]()
            fixture.scheduler.advanceBy(500L)
            assertEquals(1, acquisitions)
            fixture.platform.pendingCallerAudio = false
            fixture.platform.listener.onResult("tail")
            advanceUntilIdle()
            assertCompletedRetainedSend(fixture, sent, stops)
        }

    private fun assertCompletedRetainedSend(
        fixture: Fixture,
        sent: List<String>,
        stops: Int,
    ) {
        assertTrue(sent.isEmpty())
        assertEquals("body tail", fixture.drafts.getValue(key()).text)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        assertEquals(1, stops)
    }

    /** A queued old closure cannot narrow a new capture while its logical state is being installed. */
    @Test
    fun oldDiscardClosureCannotClearReplacementMicrophoneBeforeTargetPublication() {
        var onDraftRead: () -> Unit = {}
        var oldClosures = 0
        val fixture = fixture(draft = TextFieldValue(""), onDraftRead = { onDraftRead() })
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.pendingCallerAudio = true
        fixture.platform.tracksCallerAudioDisposal = true
        fixture.platform.discardCaptureActive = true
        fixture.platform.deferDiscardClosure = true
        fixture.drafts[OTHER_ACCOUNT to OTHER_GROUP] = TextFieldValue("")
        assertFalse(fixture.controller.requestStart(OTHER_ACCOUNT, OTHER_GROUP, TextFieldValue("")))
        val oldClosure = requireNotNull(fixture.platform.discardClosureCallback)
        fixture.platform.discardCaptureActive = false
        oldClosure()
        onDraftRead = {
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
            onDraftRead = {}
            oldClosure()
            oldClosures++
        }
        assertTrue(fixture.controller.requestStart(OTHER_ACCOUNT, OTHER_GROUP, TextFieldValue("")))
        assertEquals(1, oldClosures)
        assertEquals(
            OTHER_GROUP,
            fixture.controller.state.target
                ?.groupIdHex,
        )
        assertTrue(fixture.controller.foregroundMicrophoneRequired)
        assertTrue(fixture.controller.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0)
        oldClosure()
        assertTrue(fixture.controller.foregroundMicrophoneRequired)
        fixture.controller.cancel()
    }

    /** A rejected Retry launch preserves sealed audio and releases its pending foreground lease. */
    @Test
    fun rejectedRetainedAudioRetryKeepsRecoveryDataWithoutForegroundControls() {
        var starts = 0
        var stops = 0
        val fixture =
            fixture(
                draft = TextFieldValue(""),
                startDurableSession = { _, ready ->
                    starts += 1
                    if (starts == 1) ready()
                    starts == 1
                },
                stopDurableSession = { stops += 1 },
            )
        fixture.platform.pendingCallerAudio = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onResult("body")
        fixture.scheduler.runDelay(500L)
        fixture.controller.send()
        fixture.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
        assertTrue(fixture.controller.hasDurableSession)
        fixture.controller.onDurableServiceDestroyed(requireNotNull(fixture.controller.notificationSessionToken))
        val sessions = fixture.platform.sessions.size
        fixture.controller.retry()
        fixture.scheduler.advanceBy(500L)
        assertEquals(sessions, fixture.platform.sessions.size)
        assertTrue(fixture.controller.state is ConversationDictationState.Failed)
        assertEquals("body", (fixture.controller.state as ConversationDictationState.Failed).retainedTranscript)
        assertTrue(fixture.platform.pendingCallerAudio)
        assertFalse(fixture.controller.hasDurableSession)
        assertEquals(1, stops)
        assertEquals("body", fixture.drafts.getValue(key()).text)
    }

    /** Queue exhaustion cannot cancel the explicit Send already staged after native capture closure. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun pendingExplicitSendSurvivesSealedAudioQueueBecomingEmpty() =
        runTest {
            val sent = mutableListOf<String>()
            val fixture =
                fixture(
                    draft = TextFieldValue(""),
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = {
                        it.beginDispatch().also { claimed -> if (claimed) sent += it.payload }
                    },
                )
            fixture.platform.pendingCallerAudio = true
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.platform.listener.onResult("recognized body")
            fixture.scheduler.runDelay(500L)
            fixture.controller.send()
            fixture.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
            fixture.controller.sendRecognizedText()
            assertTrue(fixture.controller.state is ConversationDictationState.Processing)
            fixture.platform.pendingCallerAudio = false
            fixture.controller.retry()
            advanceUntilIdle()
            assertEquals(listOf("recognized body"), sent)
            assertEquals("", fixture.drafts.getValue(key()).text)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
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
            val fixture = fixture(draft = TextFieldValue(""))
            fixture.platform.pendingCallerAudio = true
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.platform.listener.onResult("first")
            fixture.scheduler.runDelay(500L)
            fixture.controller.paste()

            fixture.platform.listener.onError(ConversationDictationFailure.NoSpeech)
            fixture.scheduler.runDelay(50L)
            fixture.platform.session.callerAudioRetryAvailable = false
            if (stalledProviderCallback == null) {
                fixture.platform.listener.onResult(null)
            } else {
                fixture.platform.listener.onError(stalledProviderCallback)
            }
            fixture.scheduler.runDelay(if (stalledProviderCallback == null) 50L else 500L)
            if (stalledProviderCallback != null) {
                // The disconnect followed a short settle, so it was exempt once.
                // The next restart waits the full settle.
                fixture.platform.listener.onError(ConversationDictationFailure.NoSpeech)
                fixture.scheduler.runDelay(500L)
            }
            fixture.platform.listener.onError(ConversationDictationFailure.NoSpeech)
            assertEquals("first", fixture.drafts.getValue(key()).text)
            assertEquals(if (stalledProviderCallback == null) 4 else 5, fixture.platform.sessions.size)
            assertTrue(fixture.controller.hasDurableSession)
            val failed = fixture.controller.state as ConversationDictationState.Failed
            assertEquals("first", failed.retainedTranscript)
            fixture.controller.dismissFailure()
            assertFalse(fixture.controller.hasDurableSession)
        }
    }

    /** A finishing tail gives the provider time to release capacity before retrying retained PCM. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sendBacksOffDisconnectedAndBusyTailWithoutRenderingRetryControls() =
        runTest {
            val sent = mutableListOf<String>()
            val fixture =
                fixture(
                    draft = TextFieldValue(""),
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        sent += request.payload
                        true
                    },
                )
            fixture.platform.pendingCallerAudio = true
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.platform.listener.onResult("recognized body")
            fixture.scheduler.runDelay(500L)
            fixture.controller.send()

            val disconnectedGeneration = fixture.platform.listener
            disconnectedGeneration.onError(ConversationDictationFailure.ProviderDisconnected)
            assertEquals(2, fixture.platform.sessions.size)
            assertTrue(fixture.controller.state is ConversationDictationState.Starting)
            assertEquals("", fixture.drafts.getValue(key()).text)
            disconnectedGeneration.onError(ConversationDictationFailure.ProviderDisconnected)
            fixture.scheduler.advanceBy(499L)
            assertEquals(2, fixture.platform.sessions.size)
            fixture.scheduler.advanceBy(1L)
            assertEquals(3, fixture.platform.sessions.size)

            fixture.platform.listener.onError(ConversationDictationFailure.RecognizerBusy)
            assertTrue(fixture.controller.state is ConversationDictationState.Starting)
            fixture.scheduler.advanceBy(999L)
            assertEquals(3, fixture.platform.sessions.size)
            assertTrue(fixture.controller.state is ConversationDictationState.Starting)
            fixture.scheduler.advanceBy(1L)
            assertEquals(4, fixture.platform.sessions.size)

            fixture.platform.pendingCallerAudio = false
            fixture.platform.listener.onResult("recovered tail")
            advanceUntilIdle()

            assertEquals(listOf("recognized body recovered tail"), sent)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
            assertFalse(fixture.controller.hasDurableSession)
        }

    /** Cancel during retained-tail backoff fences the timeout and discards audio ownership once. */
    @Test
    fun cancelDuringRetainedTailBackoffPreventsAReplacementGeneration() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.platform.pendingCallerAudio = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onResult("recognized body")
        fixture.scheduler.runDelay(500L)
        fixture.controller.paste()
        fixture.platform.listener.onError(ConversationDictationFailure.ProviderDisconnected)
        assertEquals(2, fixture.platform.sessions.size)

        fixture.controller.cancel()
        fixture.scheduler.advanceBy(500L)

        assertEquals(2, fixture.platform.sessions.size)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        assertFalse(fixture.controller.hasDurableSession)
        assertEquals("", fixture.drafts.getValue(key()).text)
    }

    /** A drained tail finalizes instead of reopening a recognizer when its backoff expires. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun retainedTailBackoffRechecksPendingAudioBeforeStarting() =
        runTest {
            val fixture = fixture(draft = TextFieldValue(""), targetValidationScope = this)
            fixture.platform.pendingCallerAudio = true
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.platform.listener.onResult("recognized body")
            fixture.scheduler.runDelay(500L)
            fixture.controller.paste()
            fixture.platform.listener.onError(ConversationDictationFailure.ProviderDisconnected)
            assertEquals(2, fixture.platform.sessions.size)

            fixture.platform.pendingCallerAudio = false
            fixture.scheduler.advanceBy(500L)
            advanceUntilIdle()

            assertEquals(2, fixture.platform.sessions.size)
            assertEquals("recognized body", fixture.drafts.getValue(key()).text)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
            assertFalse(fixture.controller.hasDurableSession)
        }

    /** Exhaustion honors an explicit Send once; later audio recovery inserts only its unsent suffix. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun stopBoundsRetainedCallerAudioRetriesBeforeCompletingRequestedSend() =
        runTest {
            val sent = mutableListOf<String>()
            val fixture =
                fixture(
                    draft = TextFieldValue(""),
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        sent += request.payload
                        true
                    },
                )
            fixture.platform.pendingCallerAudio = true
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.platform.listener.onResult("first")
            fixture.scheduler.runDelay(500L)
            fixture.controller.send()

            repeat(2) {
                fixture.platform.listener.onError(ConversationDictationFailure.NoSpeech)
                fixture.scheduler.runDelay(50L)
            }
            fixture.platform.listener.onError(ConversationDictationFailure.NoSpeech)
            advanceUntilIdle()

            assertTrue(sent.isEmpty())
            assertEquals("first", fixture.drafts.getValue(key()).text)
            assertTrue(fixture.controller.hasDurableSession)
            val failed = fixture.controller.state as ConversationDictationState.Failed
            assertEquals("first", failed.retainedTranscript)
            assertEquals(ConversationDictationFailure.SendBlocked, failed.reason)
            assertEquals(ConversationDictationFailure.NoSpeech, failed.cause)
            assertTrue(failed.recognitionIncomplete)
            assertTrue(fixture.controller.canRetryRetainedAudio)

            fixture.controller.retry()
            fixture.scheduler.runDelay(50L)
            fixture.platform.pendingCallerAudio = false
            fixture.platform.listener.onResult("recovered tail")
            advanceUntilIdle()

            assertTrue(sent.isEmpty())
            assertEquals("first recovered tail", fixture.drafts.getValue(key()).text)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
            assertFalse(fixture.controller.hasDurableSession)
        }

    /** Pending-row publication consumes prefix authority without cancelling the accepted transport. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun recognizedPrefixPendingPublicationRetainsTailWithoutOwningTransport() =
        runTest {
            val transport = CompletableDeferred<Boolean>()
            val sent = mutableListOf<String>()
            val f =
                fixture(
                    draft = TextFieldValue(""),
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = {
                        assertTrue(it.beginDispatch())
                        sent += it.payload
                        it.onPendingShown()
                        transport.await()
                    },
                )
            failRecognizedTail(f, send = true)
            f.controller.sendRecognizedText()
            runCurrent()
            assertEquals(listOf("first"), sent)
            assertTrue(f.controller.canRetryRetainedAudio)
            assertEquals("", f.drafts.getValue(key()).text)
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
            f.platform.pendingCallerAudio = false
            f.platform.listener.onResult("tail")
            advanceUntilIdle()
            assertEquals("tail", f.drafts.getValue(key()).text)
        }

    /** Explicit Paste can recover a prefix from either failed completion choice without another recognizer. */
    @Test
    fun recognizedPrefixPasteRemainsAvailableWhileFailedTailIsRetained() {
        listOf(false, true).forEach { send ->
            val fixture = fixture(draft = TextFieldValue(""))
            failRecognizedTail(fixture, send)
            val generations = fixture.platform.sessions.size
            fixture.platform.tracksCallerAudioDisposal = true
            fixture.controller.paste()
            assertEquals("first", fixture.drafts.getValue(key()).text)
            assertEquals(generations, fixture.platform.sessions.size)
            assertTrue(fixture.platform.pendingCallerAudio)
            assertTrue(fixture.controller.hasDurableSession)
            assertTrue(fixture.controller.recoveryHandedToComposer)
            assertFalse(fixture.controller.completionControlsRequired)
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
                    fixture(
                        draft = TextFieldValue(""),
                        targetValidationScope = this,
                        targetValidator = { _, _ ->
                            if (mode == "validation") {
                                ConversationDictationTargetValidation.Indeterminate
                            } else {
                                ConversationDictationTargetValidation.Available
                            }
                        },
                        sendTranscriptIfOriginUnchanged = {
                            sent += it.payload
                            true
                        },
                    )
                failRecognizedTail(f, send = true)
                if (mode == "draft") f.edit(key(), TextFieldValue("Another writer"))
                advanceUntilIdle()
                assertTrue(sent.isEmpty())
                assertEquals(if (mode == "draft") "Another writer" else "first", f.drafts.getValue(key()).text)
                assertTrue(f.platform.pendingCallerAudio)
                val failed = f.controller.state as ConversationDictationState.Failed
                assertEquals("first", failed.retainedTranscript)
                assertEquals(ConversationDictationFailure.SendBlocked, failed.reason)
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
                    fixture(
                        draft = TextFieldValue(""),
                        targetValidationScope = this,
                        sendTranscriptIfOriginUnchanged = {
                            attempts++
                            (acceptSend && it.beginDispatch()).also { claimed -> if (claimed) sent += it.payload }
                        },
                    )
                failRecognizedTail(f, send = true)
                advanceUntilIdle()
                val failed = f.controller.state as ConversationDictationState.Failed
                assertEquals(ConversationDictationFailure.SendBlocked, failed.reason)
                assertTrue(f.controller.recoveryHandedToComposer)
                assertEquals("first", f.drafts.getValue(key()).text)
                val sessions = f.platform.sessions.size
                val captures = f.platform.captureSessionsStarted
                val generation = f.controller.notificationActionGeneration
                f.platform.tracksCallerAudioDisposal = true
                acceptSend = true
                f.platform.onCallerAudioStateRead = {
                    if (unreadable) error("audio state unavailable") else false
                }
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
                assertEquals("first", f.drafts.getValue(key()).text)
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
                    fixture(
                        draft = TextFieldValue(""),
                        targetValidationScope = this,
                        sendTranscriptIfOriginUnchanged = {
                            (acceptSend && it.beginDispatch()).also { claimed -> if (claimed) sent += it.payload }
                        },
                    )
                failRecognizedTail(f, send = true)
                advanceUntilIdle()
                assertEquals(
                    ConversationDictationFailure.SendBlocked,
                    (f.controller.state as ConversationDictationState.Failed).reason,
                )
                assertTrue(f.controller.recoveryHandedToComposer)
                val captures = f.platform.captureSessionsStarted
                var reads = 0
                acceptSend = true
                f.platform.onCallerAudioStateRead = {
                    reads++
                    if (reads == 1) {
                        true
                    } else if (unreadable) {
                        error("audio state changed")
                    } else {
                        false
                    }
                }
                f.controller.retry()
                assertEquals(1, reads)
                assertTrue(f.controller.state is ConversationDictationState.Starting)
                assertFalse(f.controller.completionControlsRequired)
                assertTrue(f.platform.pendingCallerAudio)
                assertEquals("first", f.drafts.getValue(key()).text)
                f.platform.onCallerAudioStateRead = null
                f.scheduler.runDelay(50L)
                f.platform.pendingCallerAudio = false
                f.platform.listener.onResult("tail")
                advanceUntilIdle()
                assertEquals(captures, f.platform.captureSessionsStarted)
                assertTrue(sent.isEmpty())
                assertEquals("first tail", f.drafts.getValue(key()).text)
                assertTrue(f.controller.state is ConversationDictationState.Idle)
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
            val platform = FakePlatform(deferCaptureCompletion = true)
            val f =
                fixture(
                    draft = TextFieldValue(""),
                    platform = platform,
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = {
                        it.beginDispatch().also { claimed -> if (claimed) sends++ }
                    },
                )
            f.platform.pendingCallerAudio = true
            f.platform.deferCallerAudioFinish = true
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            f.platform.listener.onResult("first")
            f.scheduler.runDelay(500L)
            f.controller.send()
            f.platform.session.callerAudioFinalChunk = true
            exhaustFinalNoMatch(f)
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
            val platform = FakePlatform(deferCaptureCompletion = true)
            val f =
                fixture(
                    draft = TextFieldValue(""),
                    platform = platform,
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = {
                        it.beginDispatch().also { claimed -> if (claimed) sent += it.payload }
                    },
                )
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            platform.listener.onResult("first")
            f.scheduler.advanceBy(500L)
            platform.listener.onBeginningOfSpeech()
            f.controller.send()
            val closing = platform.session
            platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
            advanceUntilIdle()
            assertTrue(sent.isEmpty())
            assertTrue(f.controller.foregroundMicrophoneRequired)
            closing.completeCapture()
            advanceUntilIdle()
            assertTrue(sent.isEmpty())
            assertFalse(f.controller.foregroundMicrophoneRequired)
            assertTrue(f.controller.state is ConversationDictationState.Idle)
        }

    /** A draft read outage after native closure cannot escape the Send guard or dispatch stale text. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun explicitPrefixClosureRejectsUnavailableDraftReadWithoutLosingSavedText() =
        runTest {
            var readUnavailable = false
            var sends = 0
            val platform = FakePlatform(deferCaptureCompletion = true)
            val f =
                fixture(
                    draft = TextFieldValue(""),
                    platform = platform,
                    targetValidationScope = this,
                    onDraftRead = { if (readUnavailable) error("draft read unavailable") },
                    sendTranscriptIfOriginUnchanged = {
                        sends++
                        true
                    },
                )
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            platform.listener.onResult("first")
            f.scheduler.advanceBy(500L)
            platform.listener.onBeginningOfSpeech()
            f.controller.send()
            val closing = platform.session
            platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
            assertEquals("first", f.drafts.getValue(key()).text)
            readUnavailable = true
            closing.completeCapture()
            advanceUntilIdle()
            assertEquals(0, sends)
            assertFalse(f.controller.foregroundMicrophoneRequired)
            assertEquals("first", f.drafts.getValue(key()).text)
            assertTrue(f.controller.state is ConversationDictationState.Idle)
        }

    /** The closure watchdog consumes Send before a synchronous forced-close callback is allowed to run. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun expiredCaptureClosureCannotReviveExplicitPrefixSend() =
        runTest {
            var sends = 0
            val platform = FakePlatform(deferCaptureCompletion = true)
            val f =
                fixture(
                    draft = TextFieldValue(""),
                    platform = platform,
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = {
                        sends++
                        true
                    },
                )
            f.platform.pendingCallerAudio = true
            f.platform.deferCallerAudioFinish = true
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            f.platform.listener.onResult("first")
            f.scheduler.runDelay(500L)
            f.controller.send()
            f.platform.session.callerAudioFinalChunk = true
            exhaustFinalNoMatch(f)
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
                    draft = TextFieldValue(""),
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
            f.edit(key(), TextFieldValue("New draft"))
            f.controller.retry()
            f.scheduler.runDelay(50L)
            f.platform.pendingCallerAudio = false
            f.platform.listener.onResult("tail")
            advanceUntilIdle()
            assertEquals("New draft tail", f.drafts.getValue(key()).text)
            assertEquals(listOf("first"), sent)
        }

    /** Nothing may dispatch when no provider-final text has been accepted. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun explicitSendWithOnlyFailedAudioRetainsRecoveryWithoutDispatch() =
        runTest {
            var sends = 0
            val f =
                fixture(
                    draft = TextFieldValue("Existing"),
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = {
                        sends++
                        true
                    },
                )
            f.platform.pendingCallerAudio = true
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            f.controller.send()
            f.platform.session.callerAudioFinalChunk = true
            exhaustFinalNoMatch(f)
            advanceUntilIdle()
            assertEquals(0, sends)
            assertEquals("Existing", f.drafts.getValue(key()).text)
            assertTrue(f.controller.canRetryRetainedAudio)
            assertFalse((f.controller.state as ConversationDictationState.Failed).draftRecovered)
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
                    draft = TextFieldValue(""),
                    allowDraftWrite = { allowWrite },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = {
                        it.beginDispatch().also { claimed -> if (claimed) sent += it.payload }
                    },
                )
            failRecognizedTail(f, send = true)
            f.controller.sendRecognizedText()
            advanceUntilIdle()
            assertTrue(f.controller.recoveryHandedToComposer)
            allowWrite = false
            f.controller.retry()
            f.scheduler.runDelay(50L)
            f.platform.pendingCallerAudio = false
            f.platform.listener.onResult("tail")
            advanceUntilIdle()
            assertFalse(f.controller.recoveryHandedToComposer)
            assertTrue(f.controller.completionControlsRequired)
            assertTrue(f.controller.hasUnrecoveredTranscript)
            assertEquals("", f.drafts.getValue(key()).text)
            assertEquals(listOf("first"), sent)
            allowWrite = true
            f.controller.retry()
            advanceUntilIdle()
            assertEquals("tail", f.drafts.getValue(key()).text)
            assertEquals(listOf("first"), sent)
            assertTrue(f.controller.state is ConversationDictationState.Idle)
        }

    /** An unconfirmed dispatch keeps its existing warning and cannot consume a second send gesture. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun explicitPrefixDispatchUnknownKeepsBothAudioAndTransportProtection() =
        runTest {
            var sends = 0
            val f =
                fixture(
                    draft = TextFieldValue(""),
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = {
                        assertTrue(it.beginDispatch())
                        sends++
                        false
                    },
                )
            f.platform.pendingCallerAudio = true
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            f.platform.tracksCallerAudioDisposal = true
            f.platform.listener.onResult("first")
            f.scheduler.runDelay(500L)
            f.controller.send()
            f.platform.session.callerAudioFinalChunk = true
            exhaustFinalNoMatch(f)
            f.controller.sendRecognizedText()
            advanceUntilIdle()
            val failed = f.controller.state as ConversationDictationState.Failed
            assertEquals(ConversationDictationFailure.DeliveryUnknown, failed.reason)
            assertTrue(f.platform.pendingCallerAudio)
            assertEquals("first", f.drafts.getValue(key()).text)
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
            assertFalse(f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key())))
            assertTrue(f.platform.pendingCallerAudio)
            assertEquals(0, f.platform.discardedCallerAudio)
            assertEquals(1, sends)
            assertEquals(
                ConversationDictationFailure.DeliveryUnknown,
                (f.controller.state as ConversationDictationState.Failed).reason,
            )
        }

    /** A provider feed failure never acknowledges incomplete PCM merely because Send uses accepted text. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun explicitSendAfterCallerAudioFailurePreservesUnacknowledgedInput() =
        runTest {
            val sent = mutableListOf<String>()
            val f =
                fixture(
                    draft = TextFieldValue(""),
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = {
                        it.beginDispatch().also { claimed -> if (claimed) sent += it.payload }
                    },
                )
            f.platform.pendingCallerAudio = true
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            f.platform.tracksCallerAudioDisposal = true
            f.platform.listener.onResult("first")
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
        val f = fixture(draft = TextFieldValue(""), onRecoveryExpired = { expired++ })
        f.platform.pendingCallerAudio = true
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        f.platform.listener.onResult("first")
        f.scheduler.runDelay(500L)
        f.controller.send()
        f.platform.session.callerAudioFinalChunk = true
        exhaustFinalNoMatch(f)
        assertTrue((f.controller.state as ConversationDictationState.Failed).draftRecovered)
        f.edit(key(), TextFieldValue("New draft"))
        f.controller.retry()
        f.scheduler.runDelay(50L)
        f.platform.session.callerAudioFinalChunk = true
        exhaustFinalNoMatch(f)
        val failed = f.controller.state as ConversationDictationState.Failed
        assertFalse(failed.draftRecovered)
        assertEquals("first", failed.retainedTranscript)
        assertEquals("New draft", f.drafts.getValue(key()).text)
        assertTrue(f.controller.canRetryRetainedAudio)
        assertFalse(f.controller.canRetryRecoveredSend)
        assertEquals(1, f.writes)
        assertEquals(1, f.controller.completionRevision(ACCOUNT, GROUP))
        f.scheduler.sleepWithoutDispatch(30 * 60 * 1_000L)
        f.controller.onAppForegrounded()
        assertEquals(1, expired)
        assertTrue(f.controller.state is ConversationDictationState.Failed)
        assertTrue(f.platform.pendingCallerAudio)
        assertFalse(f.controller.hasDurableSession)
        assertEquals("New draft", f.drafts.getValue(key()).text)
    }

    /** Unsealed, nonfinal, incompletely supplied and timed-out input still gets bounded retries. */
    @Test
    fun finalNoMatchPolicyDoesNotReplaceExistingTransientRetries() {
        for (mode in listOf("nonfinal", "incomplete", "timeout")) {
            val fixture = fixture(draft = TextFieldValue(""))
            fixture.platform.pendingCallerAudio = true
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.controller.paste()
            val session = fixture.platform.session
            session.callerAudioFinalChunk = mode != "nonfinal"
            session.callerAudioFeedComplete = mode != "incomplete"
            fixture.platform.listener.onError(
                if (mode == "timeout") ConversationDictationFailure.NoSpeech else ConversationDictationFailure.NoMatch,
            )
            assertTrue(fixture.controller.state is ConversationDictationState.Starting)
            assertEquals(1, session.retriedCallerAudioWithFollowingAudio)
            assertEquals(0, session.acknowledgedCallerAudio)
            fixture.scheduler.runDelay(50L)
            assertEquals(2, fixture.platform.sessions.size)
        }
    }

    /** The same no-match while recording can gain context from following PCM. */
    @Test
    fun recordingNoMatchStillCoalescesFollowingCallerAudio() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.platform.pendingCallerAudio = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.session.callerAudioFinalChunk = true
        fixture.platform.listener.onError(ConversationDictationFailure.NoMatch)
        assertEquals(1, fixture.platform.session.retriedCallerAudioWithFollowingAudio)
        assertTrue(fixture.controller.state is ConversationDictationState.Starting)
    }

    /** Digital silence is acknowledged before final no-match recovery, never inferred from error 7 alone. */
    @Test
    fun finalNoMatchAcknowledgesOnlyFullyFedKnownSilentAudio() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.platform.pendingCallerAudio = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onResult("first")
        fixture.scheduler.runDelay(500L)
        fixture.controller.paste()
        val session = fixture.platform.session
        session.callerAudioFinalChunk = true
        session.callerAudioHasSpeech = false
        fixture.platform.pendingCallerAudio = false
        fixture.platform.listener.onError(ConversationDictationFailure.NoMatch)
        assertEquals(1, session.acknowledgedCallerAudio)
        assertEquals("first", fixture.drafts.getValue(key()).text)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
    }
}
