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
class ConversationDictationControllerChunkFTest : ConversationDictationControllerHarness() {
    /** Stopping capture drains every sealed caller-audio chunk before committing the transcript. */
    @Test
    fun stopDrainsPendingCallerAudioChunksBeforeFinalizing() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.platform.pendingCallerAudio = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))

        fixture.controller.stop()
        fixture.platform.listener.onResult("first")

        assertEquals(1, fixture.platform.sessions.size)
        fixture.scheduler.runDelay(50L)
        assertEquals(2, fixture.platform.sessions.size)
        val draftText = fixture.drafts.getValue(key()).text
        assertTrue(draftText.isEmpty())
        val firstSession = fixture.platform.sessions.first()
        assertEquals(1, firstSession.acknowledgedCallerAudio)

        fixture.platform.pendingCallerAudio = false
        fixture.platform.listener.onResult("second")

        assertEquals("first second", fixture.drafts.getValue(key()).text)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        val lastSession = fixture.platform.sessions.last()
        assertEquals(1, lastSession.acknowledgedCallerAudio)
    }

    /** An empty provider final retains its exact 30-second chunk and retries it before delivery. */
    @Test
    fun stopRetriesBlankCallerAudioChunkWithoutLosingItsTail() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.platform.pendingCallerAudio = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onResult("first")
        fixture.scheduler.runDelay(500L)

        fixture.controller.stop()
        val blankSession = fixture.platform.session
        fixture.platform.listener.onResult(null)

        assertEquals(0, blankSession.acknowledgedCallerAudio)
        assertEquals(1, blankSession.retriedCallerAudio)
        assertTrue(fixture.controller.state is ConversationDictationState.Starting)
        assertEquals("", fixture.drafts.getValue(key()).text)

        fixture.scheduler.runDelay(50L)
        fixture.platform.pendingCallerAudio = false
        fixture.platform.listener.onResult("last sentence")

        assertEquals("first last sentence", fixture.drafts.getValue(key()).text)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
    }

    /** Repeated rejection retains the exact speech-bearing chunk instead of skipping possible words. */
    @Test
    fun repeatedNoSpeechRetainsTheExactCallerAudioChunkWhileRecording() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.platform.pendingCallerAudio = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        repeat(2) {
            fixture.platform.session.providerError(ConversationDictationFailure.NoSpeech)
            fixture.scheduler.runDelay(500L)
        }
        fixture.platform.session.providerError(ConversationDictationFailure.NoSpeech)
        assertEquals(3, fixture.platform.sessions.size)
        assertEquals(0, fixture.platform.sessions.sumOf { it.acknowledgedCallerAudio })
        assertEquals(1L, fixture.platform.session.callerAudioChunkId())
        assertTrue(fixture.controller.state is ConversationDictationState.Failed)
        assertTrue(fixture.controller.hasDurableSession)
        fixture.scheduler.advanceBy(10_000L)
        assertEquals(3, fixture.platform.sessions.size)
        fixture.controller.retry()
        fixture.scheduler.runDelay(50L)
        assertEquals(1L, fixture.platform.session.callerAudioChunkId())
        fixture.platform.pendingCallerAudio = false
        fixture.platform.listener.onResult("quiet final words")
        assertEquals("quiet final words", fixture.drafts.getValue(key()).text)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
    }

    /** Recording-time no-speech recovery coalesces later PCM before retrying the rejected chunk. */
    @Test
    fun recordingNoSpeechCoalescesFollowingCallerAudioBeforeRetry() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.platform.pendingCallerAudio = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))

        fixture.platform.session.providerError(ConversationDictationFailure.NoSpeech)

        assertEquals(1, fixture.platform.session.retriedCallerAudioWithFollowingAudio)
        assertEquals(1, fixture.platform.session.retriedCallerAudio)
    }

    /** Recording and explicit completion share one retry budget for the same unresolved input. */
    @Test
    fun recordingRetriesConsumeTheSameInputBudgetDuringExplicitCompletion() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.platform.pendingCallerAudio = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))

        fixture.platform.session.providerError(ConversationDictationFailure.NoSpeech)
        fixture.scheduler.runLatest()
        fixture.controller.paste()

        fixture.platform.listener.onError(ConversationDictationFailure.NoSpeech)
        assertTrue(fixture.controller.state is ConversationDictationState.Starting)
        fixture.scheduler.runDelay(50L)
        fixture.platform.listener.onError(ConversationDictationFailure.NoSpeech)

        assertTrue(fixture.controller.state is ConversationDictationState.Failed)
        assertTrue(fixture.controller.canRetryRetainedAudio)
        assertEquals(0, fixture.writes)
    }

    /** Capture-confirmed silence advances immediately instead of spending the speech retry budget. */
    @Test
    fun noSpeechAdvancesConfirmedSilentCallerAudioWithoutRetryingIt() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.platform.pendingCallerAudio = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.sessions
            .single()
            .callerAudioHasSpeech = false

        fixture.platform.sessions
            .single()
            .providerError(ConversationDictationFailure.NoSpeech)

        assertEquals(1, fixture.platform.sessions.size)
        fixture.scheduler.runDelay(500L)
        assertEquals(2, fixture.platform.sessions.size)
        assertEquals(
            1,
            fixture.platform.sessions
                .first()
                .acknowledgedCallerAudio,
        )
        assertEquals(
            0,
            fixture.platform.sessions
                .first()
                .retriedCallerAudio,
        )
        assertEquals(
            2L,
            fixture.platform.sessions
                .last()
                .callerAudioChunkId(),
        )
    }

    /** Repeated blank/error finals stop the Paste spinner through the originally selected action. */
    @Test
    fun stopBoundsRetainedCallerAudioRetriesBeforeCompletingRequestedPaste() {
        listOf(
            null,
            ConversationDictationFailure.NoSpeech,
            ConversationDictationFailure.ProviderDisconnected,
            ConversationDictationFailure.RecognizerBusy,
        ).forEach { failureCallback ->
            val fixture = fixture(draft = TextFieldValue(""))
            fixture.platform.pendingCallerAudio = true
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.platform.listener.onResult("first")
            fixture.scheduler.runDelay(500L)
            fixture.controller.paste()

            repeat(2) { retry ->
                if (failureCallback != null) {
                    fixture.platform.listener.onError(failureCallback)
                } else {
                    fixture.platform.listener.onResult(null)
                }
                assertTrue(fixture.controller.state is ConversationDictationState.Starting)
                if (
                    failureCallback == ConversationDictationFailure.ProviderDisconnected ||
                    failureCallback == ConversationDictationFailure.RecognizerBusy
                ) {
                    fixture.scheduler.runDelay(if (retry == 0) 500L else 1_000L)
                } else {
                    fixture.scheduler.runDelay(50L)
                }
            }
            if (failureCallback != null) {
                fixture.platform.listener.onError(failureCallback)
            } else {
                fixture.platform.listener.onResult(null)
            }

            assertEquals("first", fixture.drafts.getValue(key()).text)
            assertEquals(
                2,
                fixture.platform.sessions
                    .drop(1)
                    .sumOf { it.retriedCallerAudio },
            )
            assertTrue(fixture.controller.hasDurableSession)
            val failed = fixture.controller.state as ConversationDictationState.Failed
            assertEquals("first", failed.retainedTranscript)

            fixture.controller.retry()
            assertTrue(fixture.controller.state is ConversationDictationState.Starting)
            fixture.scheduler.advanceBy(500L)
            fixture.platform.pendingCallerAudio = false
            fixture.platform.listener.onResult("recovered tail")
            assertEquals("first recovered tail", fixture.drafts.getValue(key()).text)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
            assertFalse(fixture.controller.hasDurableSession)
        }
    }

    /** Capture closes before the retained recovery lease narrows to non-microphone work. */
    @Test
    fun retainedAudioFailureKeepsRecoveryUntilExplicitDismissal() {
        var stops = 0
        val fixture = fixture(draft = TextFieldValue(""), stopDurableSession = { stops += 1 })
        fixture.platform.pendingCallerAudio = true
        fixture.platform.deferCallerAudioFinish = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
        assertTrue(fixture.controller.state is ConversationDictationState.Failed)
        assertTrue(fixture.controller.hasDurableSession)
        assertTrue(fixture.controller.foregroundMicrophoneRequired)
        requireNotNull(fixture.platform.callerAudioFinishCallback).invoke()
        assertTrue(fixture.controller.hasDurableSession)
        assertFalse(fixture.controller.foregroundMicrophoneRequired)
        assertEquals(0, stops)
        assertTrue(fixture.platform.pendingCallerAudio)
        requireNotNull(fixture.platform.callerAudioFinishCallback).invoke()
        fixture.platform.tracksCallerAudioDisposal = true
        fixture.controller.dismissFailure()
        assertEquals(1, stops)
        assertFalse(fixture.platform.pendingCallerAudio)
    }

    /** The closure watchdog stops a stalled recorder rather than pretending it already closed. */
    @Test
    fun stalledFailureRecorderIsForcedClosedWithoutDiscardingRecovery() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.platform.pendingCallerAudio = true
        fixture.platform.deferCallerAudioFinish = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
        fixture.scheduler.advanceBy(999L)
        assertEquals(0, fixture.platform.forcedCallerAudioClosures)
        assertTrue(fixture.controller.foregroundMicrophoneRequired)
        fixture.scheduler.advanceBy(1L)
        assertEquals(1, fixture.platform.forcedCallerAudioClosures)
        assertFalse(fixture.controller.foregroundMicrophoneRequired)
        assertTrue(fixture.controller.hasDurableSession)
        assertTrue(fixture.platform.pendingCallerAudio)
    }

    /** A closure exception cannot substitute for the native callback's proof. */
    @Test
    fun forcedClosureExceptionDoesNotAcknowledgeMicrophone() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.platform.pendingCallerAudio = true
        fixture.platform.deferCallerAudioFinish = true
        fixture.platform.forceCaptureFailure = IllegalStateException("native close failed")
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
        fixture.scheduler.advanceBy(1_000L)
        assertTrue(fixture.controller.foregroundMicrophoneRequired)
        assertTrue(fixture.controller.hasDurableSession)
        requireNotNull(fixture.platform.callerAudioFinishCallback).invoke()
        assertFalse(fixture.controller.foregroundMicrophoneRequired)
        fixture.controller.dismissFailure()
    }

    /** No queued PCM does not imply that a discarded native recorder has finished closing. */
    @Test
    fun transcriptOnlyFailureForcesDiscardedCaptureClosed() {
        val fixture = fixture(draft = TextFieldValue("Keep"), platform = FakePlatform(deferCaptureCompletion = true))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onResult("first segment")
        fixture.scheduler.advanceBy(500L)
        fixture.platform.listener.onBeginningOfSpeech()
        fixture.controller.send()
        assertTrue(fixture.controller.state is ConversationDictationState.Processing)
        assertTrue(fixture.controller.foregroundMicrophoneRequired)
        fixture.platform.tracksCallerAudioDisposal = true
        fixture.platform.discardCaptureActive = true
        fixture.platform.deferDiscardClosure = true
        fixture.platform.deferCallerAudioFinish = true
        fixture.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
        val failed = fixture.controller.state as ConversationDictationState.Failed
        assertEquals("first segment", failed.retainedTranscript)
        assertTrue(failed.recognitionIncomplete)
        assertTrue(fixture.controller.hasDurableSession)
        assertTrue(fixture.controller.foregroundMicrophoneRequired)
        fixture.scheduler.advanceBy(1_000L)
        assertEquals(1, fixture.platform.forcedCallerAudioClosures)
        assertFalse(fixture.controller.foregroundMicrophoneRequired)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        fixture.controller.dismissFailure()
    }

    /** Recognition generations share capture ownership, but a new gesture cannot inherit it. */
    @Test
    fun captureBoundaryStartsOncePerLogicalGesture() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        assertEquals(1, fixture.platform.captureSessionsStarted)
        fixture.platform.listener.onResult("first segment")
        fixture.scheduler.advanceBy(500L)
        assertEquals(1, fixture.platform.captureSessionsStarted)
        fixture.controller.cancel()
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        assertEquals(2, fixture.platform.captureSessionsStarted)
        fixture.controller.cancel()
    }

    /** Service loss preserves explicit completion through safe send or ordinary-composer fallback. */
    @Test
    fun serviceLossDuringSendReturnsSavedTextToComposer() {
        val fixture = fixture(draft = TextFieldValue("Keep"))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onResult("first segment")
        fixture.scheduler.advanceBy(500L)
        fixture.platform.listener.onBeginningOfSpeech()
        fixture.controller.send()
        assertTrue(fixture.controller.state is ConversationDictationState.Processing)
        fixture.controller.onDurableServiceDestroyed(requireNotNull(fixture.controller.notificationSessionToken))

        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        assertEquals("first segment Keep", fixture.drafts.getValue(key()).text)
        fixture.controller.dismissFailure()
    }

    /** A completed transcript remains complete when its queued validation is interrupted. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun serviceLossDuringCompletedValidationDoesNotMarkTextIncomplete() =
        runTest {
            val validation = CompletableDeferred<ConversationDictationTargetValidation>()
            val fixture =
                fixture(
                    draft = TextFieldValue("Keep"),
                    targetValidator = { _, _ -> validation.await() },
                    targetValidationScope = this,
                )
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.controller.send()
            fixture.platform.listener.onResult("completed text")
            runCurrent()
            fixture.controller.onDurableServiceDestroyed(requireNotNull(fixture.controller.notificationSessionToken))

            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
            validation.complete(ConversationDictationTargetValidation.Available)
            advanceUntilIdle()
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
            fixture.controller.dismissFailure()
        }

    /** Teardown failure cannot hold app audio ownership forever or pretend native closure succeeded. */
    @Test
    fun discardExceptionReleasesAppAudioWithoutAcknowledgingNativeClosure() {
        var available = true
        var releases = 0
        var restored = 0
        val fixture =
            fixture(
                draft = TextFieldValue(""),
                tryAcquireMicrophone = { available.also { available = false } },
                releaseMicrophone = {
                    available = true
                    releases++
                },
                onAfterAudioCapture = { restored++ },
            )
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.discardCaptureFailure = IllegalStateException("discard failed")
        fixture.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
        assertEquals(1, releases)
        assertEquals(1, restored)
        assertTrue(fixture.controller.foregroundMicrophoneRequired)
        fixture.platform.discardCaptureFailure = null
        fixture.controller.dismissFailure()
        val oldSession = fixture.platform.session
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.scheduler.advanceBy(500L)
        assertTrue(fixture.platform.session !== oldSession)
        assertTrue(fixture.platform.session.started)
        assertFalse(available)
        fixture.controller.cancel()
        assertEquals(2, releases)
        assertEquals(2, restored)
    }

    /** A native-closure callback treats an unreadable queue as retained instead of crashing Main. */
    @Test
    fun closureStateQueryFailureKeepsRecoveryLeaseWithoutCrashing() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.platform.pendingCallerAudio = true
        fixture.platform.deferCallerAudioFinish = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
        val failed = fixture.controller.state as ConversationDictationState.Failed
        fixture.platform.callerAudioStateFailure = IllegalStateException("capture state failed")
        fixture.scheduler.advanceBy(1_000L)
        assertFalse(fixture.controller.foregroundMicrophoneRequired)
        assertTrue(fixture.controller.hasDurableSession)
        assertTrue(fixture.controller.state === failed)
        fixture.platform.callerAudioStateFailure = null
        fixture.controller.dismissFailure()
    }

    /** Both the 119ms tail and long rejected audio retain exact bytes after the protection deadline. */
    @Test
    fun finalNoMatchRetainsActualShortAndLongPcmUntilExplicitResolution() {
        for (tailBytes in listOf(3_808, 851_200)) {
            val f = fixture(draft = TextFieldValue(""))
            val buffer = ConversationDictationAudioChunkBuffer(1L)
            val prefix = ByteArray(320_000) { 1 }
            val tail = ByteArray(tailBytes) { (it % 127 + 1).toByte() }
            assertTrue(buffer.append(prefix, prefix.size, hasSpeech = true))
            assertTrue(buffer.sealCurrentIfAtLeast(prefix.size))
            assertTrue(buffer.append(tail, tail.size, hasSpeech = true))
            buffer.finish()
            f.platform.audioBuffer = buffer
            f.platform.pendingCallerAudio = true
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            f.platform.tracksCallerAudioDisposal = true
            f.platform.listener.onResult("first")
            f.scheduler.runDelay(500L)
            f.controller.paste()
            f.platform.session.callerAudioFinalChunk = true
            exhaustFinalNoMatch(f)
            assertEquals(tailBytes, buffer.bufferedBytes)
            assertTrue(f.controller.recoveryHandedToComposer)
            f.scheduler.sleepWithoutDispatch(35 * 60 * 1_000L)
            f.controller.onAppForegrounded()
            assertEquals(tailBytes, buffer.bufferedBytes)
            assertFalse(f.controller.hasDurableSession)
            f.controller.retryComposerAudio(f.controller.composerAccess(ACCOUNT, GROUP))
            f.scheduler.runDelay(50L)
            var offset = 0
            var part = 0
            while (offset < tailBytes) {
                val retried = f.platform.claimedChunks.last()
                assertEquals(160_000L + offset / 2, retried.firstSample)
                assertEquals(retried.firstSample + retried.pcm.size / 2, retried.lastSampleExclusive)
                assertTrue(retried.pcm.size in 1..minOf(480_000, tailBytes - offset))
                assertArrayEquals(tail.copyOfRange(offset, offset + retried.pcm.size), retried.pcm)
                assertTrue(f.controller.hasDurableSession)
                offset += retried.pcm.size
                part += 1
                f.platform.listener.onResult("tail$part")
                if (offset < tailBytes) f.scheduler.runDelay(50L)
            }
            assertEquals(tailBytes, offset)
            assertEquals(0, buffer.bufferedBytes)
            val expected = "first " + (1..part).joinToString(" ") { "tail$it" }
            assertEquals(expected, f.drafts.getValue(key()).text)
            assertTrue(f.controller.state is ConversationDictationState.Idle)
        }
    }

    @Test
    fun composerDictateOpensRetainedAudioWithoutReplacingItsSession() {
        val f = retainedComposerFixture()
        val access = f.controller.composerAccess(ACCOUNT, GROUP)
        assertEquals(ConversationDictationComposerPhase.RemainingAudio, access.phase)
        val sessions = f.platform.sessions.size
        assertEquals(access, f.controller.requestComposerStart(ACCOUNT, GROUP, TextFieldValue("new"), null))
        assertEquals(sessions, f.platform.sessions.size)
        assertTrue(f.platform.pendingCallerAudio)
        assertEquals("Draft first", f.drafts.getValue(key()).text)
        assertFalse(f.controller.completionControlsRequired)
        f.controller.retryComposerAudio(access)
        assertEquals(ConversationDictationComposerPhase.Transcribing, f.controller.composerAccess(ACCOUNT, GROUP).phase)
        f.controller.discardComposerAudio(access)
        assertTrue(f.platform.pendingCallerAudio)
        f.scheduler.runDelay(50L)
        f.platform.pendingCallerAudio = false
        f.platform.listener.onResult("tail")
        assertEquals("Draft first tail", f.drafts.getValue(key()).text)
        assertTrue(f.controller.state is ConversationDictationState.Idle)
    }

    @Test
    fun confirmedComposerDiscardPreservesEditsAndNextGestureCapturesCurrentReply() {
        val f = retainedComposerFixture()
        val access = f.controller.composerAccess(ACCOUNT, GROUP)
        f.edit(key(), TextFieldValue("Current edit", TextRange(12)))
        f.controller.discardComposerAudio(access)
        assertTrue(f.controller.state is ConversationDictationState.Idle)
        assertFalse(f.platform.pendingCallerAudio)
        assertEquals("Current edit", f.drafts.getValue(key()).text)
        val ready = f.controller.requestComposerStart(ACCOUNT, GROUP, f.drafts.getValue(key()), "new-reply")
        assertEquals(ConversationDictationComposerPhase.Ready, ready.phase)
        val target = checkNotNull(f.controller.state.target)
        assertEquals("Current edit", target.capturedDraft.text)
        assertEquals("new-reply", target.replyToMessageIdHex)
        f.controller.discardComposerAudio(access)
        assertEquals(target, f.controller.state.target)
    }

    @Test
    fun composerAudioQueryFailureIsInspectableAndCannotDiscardOrStart() {
        val f = retainedComposerFixture()
        f.platform.callerAudioStateFailure = IllegalStateException("unavailable")
        val access = f.controller.composerAccess(ACCOUNT, GROUP)
        assertEquals(ConversationDictationComposerPhase.AudioStateUnavailable, access.phase)
        f.controller.discardComposerAudio(access)
        f.controller.retryComposerAudio(access)
        f.controller.onAppForegrounded()
        assertTrue(f.platform.pendingCallerAudio)
        assertEquals(access.phase, f.controller.requestComposerStart(ACCOUNT, GROUP, TextFieldValue("new"), null).phase)
        f.platform.callerAudioStateFailure = null
        assertEquals(
            ConversationDictationComposerPhase.RemainingAudio,
            f.controller.composerAccess(ACCOUNT, GROUP).phase,
        )
    }

    @Test
    fun unavailableRecoveryTargetAndRejectedFreshReplyHaveExplanatoryAccess() {
        var available = true
        val f = fixture(draft = TextFieldValue(""), targetAvailable = { available })
        f.platform.pendingCallerAudio = true
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        f.platform.listener.onResult("first")
        f.scheduler.runDelay(500L)
        f.controller.paste()
        f.platform.session.callerAudioFinalChunk = true
        exhaustFinalNoMatch(f)
        available = false
        val access = f.controller.composerAccess(ACCOUNT, GROUP)
        assertEquals(ConversationDictationComposerPhase.TargetUnavailable, access.phase)
        f.controller.retryComposerAudio(access)
        assertTrue(f.controller.state is ConversationDictationState.Failed)
        val fresh = fixture(draft = TextFieldValue(""), targetReplyAvailable = { false })
        val rejected = fresh.controller.requestComposerStart(ACCOUNT, GROUP, TextFieldValue(""), "removed")
        assertEquals(ConversationDictationComposerPhase.Protected, rejected.phase)
    }

    @Test
    fun failedAvailabilityReadProducesInspectableAccessWithoutStartingCapture() {
        var throwOnRead = false
        val f =
            fixture(
                draft = TextFieldValue(""),
                targetAvailable = { if (throwOnRead) error("unavailable") else true },
            )
        throwOnRead = true
        val access = f.controller.composerAccess(ACCOUNT, GROUP)
        assertEquals(ConversationDictationComposerPhase.TargetUnavailable, access.phase)
        assertEquals(access, f.controller.requestComposerStart(ACCOUNT, GROUP, TextFieldValue(""), null))
        assertEquals(0, f.platform.sessions.size)
    }

    @Test
    fun expiredProtectionWaitsForRealCaptureClosureAndPreservesUnknownPcm() {
        val platform = FakePlatform(deferCaptureCompletion = true)
        val f = retainedComposerFixture(platform, deferredClosure = true)
        assertTrue(f.controller.foregroundMicrophoneRequired)
        assertEquals(
            ConversationDictationComposerPhase.ClosingMicrophone,
            f.controller.composerAccess(ACCOUNT, GROUP).phase,
        )
        platform.callerAudioStateFailure = IllegalStateException("unavailable")
        f.scheduler.sleepWithoutDispatch(30 * 60 * 1_000L)
        f.controller.onAppForegrounded()
        assertTrue(f.controller.hasDurableSession)
        checkNotNull(platform.callerAudioFinishCallback).invoke()
        assertFalse(f.controller.foregroundMicrophoneRequired)
        assertFalse(f.controller.hasDurableSession)
        assertTrue(platform.pendingCallerAudio)
        f.controller.onAppForegrounded()
        assertFalse(f.controller.hasDurableSession)
        assertEquals(
            ConversationDictationComposerPhase.AudioStateUnavailable,
            f.controller.composerAccess(ACCOUNT, GROUP).phase,
        )
    }

    private fun retainedComposerFixture(
        platform: FakePlatform = FakePlatform(),
        deferredClosure: Boolean = false,
    ): Fixture {
        val f = fixture(draft = TextFieldValue("Draft", TextRange(5)), platform = platform)
        platform.pendingCallerAudio = true
        platform.deferCallerAudioFinish = deferredClosure
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        platform.tracksCallerAudioDisposal = true
        platform.listener.onResult("first")
        f.scheduler.runDelay(500L)
        f.controller.paste()
        platform.session.callerAudioFinalChunk = true
        exhaustFinalNoMatch(f)
        return f
    }

    /** Only background protection expires; explicit dismissal owns destruction of retained PCM. */
    @Test
    fun recoveryProtectionExpiresWithoutDiscardingPcmAndExplicitDismissalClearsIt() {
        var expired = 0
        var stops = 0
        val fixture =
            fixture(
                draft = TextFieldValue(""),
                onRecoveryExpired = { expired++ },
                stopDurableSession = { stops++ },
            )
        fixture.platform.pendingCallerAudio = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.tracksCallerAudioDisposal = true
        fixture.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
        fixture.scheduler.advanceBy(30 * 60 * 1_000L - 1L)
        assertTrue(fixture.platform.pendingCallerAudio)
        assertTrue(fixture.controller.hasDurableSession)
        fixture.scheduler.advanceBy(1L)
        assertTrue(fixture.controller.state is ConversationDictationState.Failed)
        assertTrue(fixture.platform.pendingCallerAudio)
        assertEquals(0, fixture.platform.discardedCallerAudio)
        assertFalse(fixture.controller.hasDurableSession)
        assertEquals(1, stops)
        assertEquals(1, expired)
        assertEquals("", fixture.drafts.getValue(key()).text)
        fixture.controller.dismissFailure()
        assertEquals(1, fixture.platform.discardedCallerAudio)
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.pendingCallerAudio = true
        fixture.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
        fixture.controller.dismissFailure()
        fixture.scheduler.advanceBy(30 * 60 * 1_000L)
        assertEquals(1, expired)
    }

    /** Saved text can be edited or deleted without creating a new recovery-service obligation. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun savedComposerEditsSurviveOldPasteAndRetryGestures() =
        runTest {
            for (edited in listOf("edited", "", "Draft retained")) {
                for (paste in listOf(true, false)) {
                    var expired = 0
                    var starts = 0
                    var sends = 0
                    val f =
                        fixture(
                            draft = TextFieldValue("Draft", TextRange(5)),
                            targetValidationScope = this,
                            startDurableSession = { _, ready ->
                                starts++
                                ready()
                                true
                            },
                            onRecoveryExpired = { expired++ },
                            sendTranscriptIfOriginUnchanged = {
                                sends++
                                false
                            },
                        )
                    f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
                    f.controller.send()
                    f.platform.listener.onResult("retained")
                    advanceUntilIdle()
                    assertEquals(1, sends)
                    f.edit(key(), TextFieldValue(edited))
                    f.controller.onAppForegrounded()
                    assertFalse(f.controller.hasUnrecoveredTranscript)
                    assertFalse(f.controller.canRetryRecoveredSend)
                    assertFalse(f.controller.hasDurableSession)
                    if (paste) f.controller.paste() else repeat(2) { f.controller.retry() }
                    advanceUntilIdle()
                    assertTrue(f.controller.state is ConversationDictationState.Idle)
                    assertFalse(f.controller.hasDurableSession)
                    assertEquals(1, starts)
                    assertEquals(1, sends)
                    assertEquals(1, f.writes)
                    assertEquals(edited, f.drafts.getValue(key()).text)
                    f.scheduler.sleepWithoutDispatch(30 * 60 * 1_000L)
                    f.controller.onAppForegrounded()
                    assertTrue(f.controller.state is ConversationDictationState.Idle)
                    assertEquals(0, expired)
                }
            }
        }

    /** After a verified text-only handoff, later read outages do not recreate volatile dictation ownership. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun savedComposerReadFailureCannotReviveCompletedDictation() =
        runTest {
            for (edited in listOf("Edited text", "")) {
                var readUnavailable = false
                var expired = 0
                val f =
                    fixture(
                        draft = TextFieldValue("Draft", TextRange(5)),
                        targetValidationScope = this,
                        onDraftRead = { check(!readUnavailable) },
                        onRecoveryExpired = { expired++ },
                    )
                f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
                f.controller.send()
                f.platform.listener.onResult("retained")
                advanceUntilIdle()
                assertTrue(f.controller.state is ConversationDictationState.Idle)
                f.edit(key(), TextFieldValue(edited))
                readUnavailable = true
                f.controller.paste()
                f.controller.retry()
                f.controller.onAppForegrounded()
                f.scheduler.sleepWithoutDispatch(30 * 60 * 1_000L)
                f.controller.onAppForegrounded()
                assertTrue(f.controller.state is ConversationDictationState.Idle)
                assertFalse(f.controller.hasDurableSession)
                assertEquals(0, expired)
                assertEquals(edited, f.drafts.getValue(key()).text)
                assertEquals(1, f.writes)
            }
        }

    /** An old Retry cannot restart capture or transport after a saved text-only handoff. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun oldRetryCannotReattachTextOnlyRecoveryAfterComposerHandoff() =
        runTest {
            var readUnavailable = false
            var starts = 0
            var sends = 0
            val f =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    targetValidationScope = this,
                    onDraftRead = { check(!readUnavailable) },
                    startDurableSession = { _, ready ->
                        starts++
                        ready()
                        true
                    },
                    sendTranscriptIfOriginUnchanged = {
                        sends++
                        false
                    },
                )
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            f.controller.send()
            f.platform.listener.onResult("retained")
            advanceUntilIdle()
            f.edit(key(), TextFieldValue("Edited saved text"))
            val recognizers = f.platform.sessions.size
            readUnavailable = true
            repeat(2) { f.controller.retry() }
            f.controller.onAppForegrounded()
            assertTrue(f.controller.state is ConversationDictationState.Idle)
            assertFalse(f.controller.hasDurableSession)
            assertEquals(1, starts)
            assertEquals(1, sends)
            assertEquals(recognizers, f.platform.sessions.size)
            assertEquals("Edited saved text", f.drafts.getValue(key()).text)
        }

    /** An involuntary replay teardown respects saved edits while protecting any unrecognized PCM. */
    @Test
    fun serviceTeardownCompletesSupersededPasteOnlyWithoutPendingAudio() {
        for (audioPending in listOf(false, true)) {
            val platform = FakePlatform().apply { pendingCallerAudio = true }
            val f = fixture(draft = TextFieldValue("Draft", TextRange(5)), platform = platform)
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            platform.listener.onResult("recognized prefix")
            f.scheduler.advanceBy(500L)
            f.controller.paste()
            platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
            assertTrue(f.controller.state is ConversationDictationState.Failed)
            assertEquals("Draft recognized prefix", f.drafts.getValue(key()).text)
            f.edit(key(), TextFieldValue("Edited saved text"))
            f.controller.retry()
            val token = checkNotNull(f.controller.notificationSessionToken)
            platform.pendingCallerAudio = audioPending
            f.controller.onDurableServiceDestroyed(token)
            assertEquals(!audioPending, f.controller.state is ConversationDictationState.Idle)
            assertEquals(audioPending, f.controller.canRetryRetainedAudio)
            assertEquals("Edited saved text", f.drafts.getValue(key()).text)
            assertEquals(1, f.writes)
            f.controller.cancel()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun neverWrittenTextRetainsRecoveryProtectionAndExpiryWarning() =
        runTest {
            var expired = 0
            val f =
                fixture(
                    draft = TextFieldValue(""),
                    targetValidationScope = this,
                    allowDraftWrite = { false },
                    onRecoveryExpired = { expired++ },
                )
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            f.controller.send()
            f.platform.listener.onResult("unsaved")
            advanceUntilIdle()
            f.controller.onAppForegrounded()
            assertTrue(f.controller.hasUnrecoveredTranscript)
            assertTrue(f.controller.hasDurableSession)
            assertEquals(0, f.writes)
            f.scheduler.sleepWithoutDispatch(30 * 60 * 1_000L)
            f.controller.onAppForegrounded()
            assertEquals(1, expired)
            assertFalse(f.controller.hasDurableSession)
            assertTrue(f.controller.hasUnrecoveredTranscript)
            assertEquals("unsaved", (f.controller.state as ConversationDictationState.Failed).retainedTranscript)
            assertFalse(f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key())))
        }

    /** A storage exception leaves Paste's words in fenced recovery instead of completing a partial draft. */
    @Test
    fun throwingPasteWriteRetainsRecognizedTranscript() {
        val fixture =
            fixture(
                draft = TextFieldValue("Draft", TextRange(5)),
                allowDraftWrite = { throw IllegalStateException("draft store unavailable") },
            )
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.controller.paste()
        fixture.platform.listener.onResult("recognized")

        val failed = fixture.controller.state as ConversationDictationState.Failed
        assertEquals("recognized", failed.retainedTranscript)
        assertEquals("Draft", fixture.drafts.getValue(key()).text)
        assertTrue(fixture.controller.hasUnrecoveredTranscript)
        assertEquals(0, fixture.writes)
    }

    /** A sleeping device cannot reattach expired PCM before its delayed timer is dispatched. */
    @Test
    fun foregroundReturnExpiresProtectionAfterSleepWithoutDiscardingOrReattaching() {
        var starts = 0
        var expired = 0
        val fixture =
            fixture(draft = TextFieldValue(""), onRecoveryExpired = { expired++ }, startDurableSession = { _, ready ->
                starts++
                ready()
                true
            })
        fixture.platform.pendingCallerAudio = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.tracksCallerAudioDisposal = true
        fixture.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
        val delayedExpiry = fixture.scheduler.latestCallback()
        fixture.controller.onDurableServiceDestroyed(requireNotNull(fixture.controller.notificationSessionToken))
        fixture.scheduler.sleepWithoutDispatch(30 * 60 * 1_000L)
        fixture.controller.onAppForegrounded()
        delayedExpiry()
        fixture.controller.onAppForegrounded()
        assertTrue(fixture.controller.state is ConversationDictationState.Failed)
        assertTrue(fixture.platform.pendingCallerAudio)
        assertFalse(fixture.controller.hasDurableSession)
        assertEquals(0, fixture.platform.discardedCallerAudio)
        assertEquals(1, starts)
        assertEquals(1, expired)
        assertEquals(0, fixture.writes)
    }

    /** An explicit Retry reacquires foreground protection for retained PCM after sleep. */
    @Test
    fun retryReacquiresProtectionForRetainedPcmAfterSleep() {
        var expired = 0
        val fixture = fixture(draft = TextFieldValue(""), onRecoveryExpired = { expired++ })
        fixture.platform.pendingCallerAudio = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.tracksCallerAudioDisposal = true
        fixture.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
        val sessions = fixture.platform.sessions.size
        fixture.scheduler.sleepWithoutDispatch(35 * 60 * 1_000L)
        fixture.controller.retry()
        assertTrue(fixture.controller.state is ConversationDictationState.Starting)
        assertTrue(fixture.platform.pendingCallerAudio)
        assertTrue(fixture.controller.hasDurableSession)
        assertFalse(fixture.controller.foregroundMicrophoneRequired)
        assertEquals(sessions, fixture.platform.sessions.size)
        fixture.controller.onAppBackgrounded()
        assertTrue(fixture.controller.state is ConversationDictationState.Starting)
        assertEquals(0, fixture.platform.discardedCallerAudio)
        fixture.scheduler.runDelay(500L)
        assertEquals(sessions + 1, fixture.platform.sessions.size)
        assertEquals(1, expired)
        assertEquals(0, fixture.writes)
    }

    /** Either readiness order needs both promotion acknowledgment and the original backoff deadline. */
    @Test
    fun expiredAudioRetryWaitsForPromotionAndBackoffInEitherOrder() {
        for (acknowledgeBeforeDeadline in listOf(true, false)) {
            var holdPromotion = false
            var acknowledgePromotion: () -> Unit = {}
            var starts = 0
            val f =
                fixture(
                    draft = TextFieldValue(""),
                    startDurableSession = { _, ready ->
                        starts++
                        if (holdPromotion) acknowledgePromotion = ready else ready()
                        true
                    },
                )
            f.platform.pendingCallerAudio = true
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            f.platform.tracksCallerAudioDisposal = true
            f.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
            f.scheduler.sleepWithoutDispatch(35 * 60 * 1_000L)
            holdPromotion = true
            val sessions = f.platform.sessions.size
            f.controller.retry()
            assertTrue(f.controller.hasDurableSession)
            assertFalse(f.controller.foregroundMicrophoneRequired)
            f.controller.onAppBackgrounded()
            f.controller.onAppForegrounded()
            assertEquals(2, starts)
            if (acknowledgeBeforeDeadline) acknowledgePromotion()
            assertEquals(sessions, f.platform.sessions.size)
            f.scheduler.runDelay(500L)
            assertEquals(sessions + if (acknowledgeBeforeDeadline) 1 else 0, f.platform.sessions.size)
            if (!acknowledgeBeforeDeadline) acknowledgePromotion()
            assertEquals(sessions + 1, f.platform.sessions.size)
            assertEquals(0, f.platform.discardedCallerAudio)
            assertTrue(f.platform.pendingCallerAudio)
            acknowledgePromotion()
            assertEquals(sessions + 1, f.platform.sessions.size)
        }
    }

    /** Rejected foreground enqueue cancels its delayed provider retry without consuming PCM. */
    @Test
    fun expiredAudioRetryRejectedPromotionPreservesPcmAndCancelsBackoff() {
        var acceptsPromotion = true
        val f =
            fixture(
                draft = TextFieldValue(""),
                startDurableSession = { _, ready ->
                    ready()
                    acceptsPromotion
                },
            )
        f.platform.pendingCallerAudio = true
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        f.platform.tracksCallerAudioDisposal = true
        f.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
        f.scheduler.sleepWithoutDispatch(35 * 60 * 1_000L)
        acceptsPromotion = false
        val sessions = f.platform.sessions.size
        f.controller.retry()
        assertTrue(f.controller.state is ConversationDictationState.Failed)
        assertFalse(f.controller.hasDurableSession)
        assertTrue(f.platform.pendingCallerAudio)
        assertEquals(0, f.platform.discardedCallerAudio)
        f.scheduler.advanceBy(500L)
        assertEquals(sessions, f.platform.sessions.size)
        assertTrue(f.controller.state is ConversationDictationState.Failed)
        assertFalse(f.controller.hasDurableSession)
        assertTrue(f.platform.pendingCallerAudio)
        assertEquals(0, f.platform.discardedCallerAudio)
    }

    /** Neither transcript recovery action may dispatch or paste after an undispatched sleep deadline. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun expiredSendFailureCannotRetryOrPasteItsTranscript() =
        runTest {
            for (paste in listOf(false, true)) {
                var sends = 0
                var expired = 0
                val fixture =
                    fixture(
                        draft = TextFieldValue(""),
                        targetValidationScope = this,
                        onRecoveryExpired = { expired++ },
                        sendTranscriptIfOriginUnchanged = {
                            sends++
                            false
                        },
                    )
                fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
                fixture.controller.send()
                fixture.platform.listener.onResult("retained body")
                advanceUntilIdle()
                assertTrue(fixture.controller.state is ConversationDictationState.Idle)
                assertEquals(1, sends)
                fixture.scheduler.sleepWithoutDispatch(30 * 60 * 1_000L)
                if (paste) fixture.controller.paste() else fixture.controller.retry()
                advanceUntilIdle()
                assertTrue(fixture.controller.state is ConversationDictationState.Idle)
                assertEquals(1, sends)
                assertEquals(0, expired)
                assertEquals(1, fixture.writes)
                assertEquals("retained body", fixture.drafts.getValue(key()).text)
            }
        }

    /** Expiry cannot authorize a new recording; explicit discard fences the queued old timer. */
    @Test
    fun freshStartAfterSleepCannotBeExpiredByOldRecoveryCallback() {
        var expired = 0
        val fixture = fixture(draft = TextFieldValue(""), onRecoveryExpired = { expired++ })
        fixture.platform.pendingCallerAudio = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.tracksCallerAudioDisposal = true
        fixture.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
        val delayedExpiry = fixture.scheduler.latestCallback()
        fixture.scheduler.sleepWithoutDispatch(30 * 60 * 1_000L)
        assertFalse(fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key())))
        assertTrue(fixture.platform.pendingCallerAudio)
        fixture.controller.dismissFailure()
        assertTrue(fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key())))
        val replacement = fixture.controller.state
        assertTrue(replacement is ConversationDictationState.Starting)
        delayedExpiry()
        assertTrue(fixture.controller.state === replacement)
        assertTrue(fixture.controller.hasDurableSession)
        assertEquals(1, expired)
    }

    /** Recovery remains usable just before the elapsed deadline, including after deep sleep. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun pasteBeforeElapsedDeadlineCompletesAndFencesOldExpiry() =
        runTest {
            var expired = 0
            var allowWrite = false
            val fixture =
                fixture(
                    draft = TextFieldValue(""),
                    targetValidationScope = this,
                    onRecoveryExpired = { expired++ },
                    allowDraftWrite = { allowWrite },
                )
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.controller.send()
            fixture.platform.listener.onResult("retained body")
            advanceUntilIdle()
            assertTrue(fixture.controller.state is ConversationDictationState.Failed)
            val delayedExpiry = fixture.scheduler.latestCallback()
            fixture.scheduler.sleepWithoutDispatch(30 * 60 * 1_000L - 1L)
            allowWrite = true
            fixture.controller.paste()
            advanceUntilIdle()
            fixture.scheduler.sleepWithoutDispatch(1L)
            delayedExpiry()
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
            assertEquals("retained body", fixture.drafts.getValue(key()).text)
            assertEquals(0, expired)
            assertEquals(1, fixture.writes)
        }
}
