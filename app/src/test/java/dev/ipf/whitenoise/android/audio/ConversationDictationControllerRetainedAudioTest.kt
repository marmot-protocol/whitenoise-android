package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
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
class ConversationDictationControllerRetainedAudioTest : ConversationDictationControllerHarness() {
    /** Stopping capture drains every sealed caller-audio chunk before committing the transcript. */
    @Test
    fun stopDrainsPendingCallerAudioChunksBeforeFinalizing() {
        val f = fixture()
        f.startPending()
        f.controller.stop()
        f.onResult("first")

        assertEquals(1, f.platform.sessions.size)
        f.scheduler.runDelay(50L)
        assertEquals(2, f.platform.sessions.size)
        assertTrue(f.text.isEmpty())
        assertEquals(
            1,
            f.platform.sessions
                .first()
                .acknowledgedCallerAudio,
        )

        f.finishPending("second")
        f.assertIdle("first second")
        assertEquals(
            1,
            f.platform.sessions
                .last()
                .acknowledgedCallerAudio,
        )
    }

    /** An empty provider final retains its exact 30-second chunk and retries it before delivery. */
    @Test
    fun stopRetriesBlankCallerAudioChunkWithoutLosingItsTail() {
        val f = fixture()
        f.startPendingSegment("first")
        f.controller.stop()
        val blankSession = f.platform.session
        f.onResult(null)

        assertEquals(0, blankSession.acknowledgedCallerAudio)
        assertEquals(1, blankSession.retriedCallerAudio)
        assertTrue(f.isStarting)
        assertEquals("", f.text)

        f.scheduler.runDelay(50L)
        f.finishPending("last sentence")
        f.assertIdle("first last sentence")
    }

    /** Repeated rejection retains the exact speech-bearing chunk instead of skipping possible words. */
    @Test
    fun repeatedNoSpeechRetainsTheExactCallerAudioChunkWhileRecording() {
        val f = fixture()
        f.startPending()
        repeat(2) {
            f.platform.session.providerError(ConversationDictationFailure.NoSpeech)
            f.scheduler.runDelay(500L)
        }
        f.platform.session.providerError(ConversationDictationFailure.NoSpeech)
        assertEquals(3, f.platform.sessions.size)
        assertEquals(0, f.platform.sessions.sumOf { it.acknowledgedCallerAudio })
        assertEquals(1L, f.platform.session.callerAudioChunkId())
        assertTrue(f.isFailed)
        assertTrue(f.controller.hasDurableSession)
        f.scheduler.advanceBy(10_000L)
        assertEquals(3, f.platform.sessions.size)
        f.controller.retry()
        f.scheduler.runDelay(50L)
        assertEquals(1L, f.platform.session.callerAudioChunkId())
        f.finishPending("quiet final words")
        f.assertIdle("quiet final words")
    }

    /** Recording-time no-speech recovery coalesces later PCM before retrying the rejected chunk. */
    @Test
    fun recordingNoSpeechCoalescesFollowingCallerAudioBeforeRetry() {
        val f = fixture()
        f.startPending()
        f.platform.session.providerError(ConversationDictationFailure.NoSpeech)
        assertEquals(1, f.platform.session.retriedCallerAudioWithFollowingAudio)
        assertEquals(1, f.platform.session.retriedCallerAudio)
    }

    /** Recording and explicit completion share one retry budget for the same unresolved input. */
    @Test
    fun recordingRetriesConsumeTheSameInputBudgetDuringExplicitCompletion() {
        val f = fixture()
        f.startPending()
        f.platform.session.providerError(ConversationDictationFailure.NoSpeech)
        f.scheduler.runLatest()
        f.controller.paste()

        f.onError(ConversationDictationFailure.NoSpeech)
        assertTrue(f.isStarting)
        f.scheduler.runDelay(50L)
        f.onError(ConversationDictationFailure.NoSpeech)

        assertTrue(f.isFailed)
        assertTrue(f.controller.canRetryRetainedAudio)
        assertEquals(0, f.writes)
    }

    /** Capture-confirmed silence advances immediately instead of spending the speech retry budget. */
    @Test
    fun noSpeechAdvancesConfirmedSilentCallerAudioWithoutRetryingIt() {
        val f = fixture()
        f.startPending()
        val first = f.platform.sessions.single()
        first.callerAudioHasSpeech = false
        first.providerError(ConversationDictationFailure.NoSpeech)

        assertEquals(1, f.platform.sessions.size)
        f.scheduler.runDelay(500L)
        assertEquals(2, f.platform.sessions.size)
        assertEquals(1, first.acknowledgedCallerAudio)
        assertEquals(0, first.retriedCallerAudio)
        assertEquals(
            2L,
            f.platform.sessions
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
            val f = fixture()
            f.startPendingSegment("first")
            f.controller.paste()

            repeat(2) { retry ->
                if (failureCallback != null) f.onError(failureCallback) else f.onResult(null)
                assertTrue(f.isStarting)
                val backoff =
                    if (
                        failureCallback == ConversationDictationFailure.ProviderDisconnected ||
                        failureCallback == ConversationDictationFailure.RecognizerBusy
                    ) {
                        if (retry == 0) 500L else 1_000L
                    } else {
                        50L
                    }
                f.scheduler.runDelay(backoff)
            }
            if (failureCallback != null) f.onError(failureCallback) else f.onResult(null)

            assertEquals(
                2,
                f.platform.sessions
                    .drop(1)
                    .sumOf { it.retriedCallerAudio },
            )
            assertTrue(f.controller.hasDurableSession)
            f.assertFailed(retained = "first", expectedText = "first")

            f.controller.retry()
            assertTrue(f.isStarting)
            f.scheduler.advanceBy(500L)
            f.finishPending("recovered tail")
            f.assertIdle("first recovered tail")
            assertFalse(f.controller.hasDurableSession)
        }
    }

    /** Capture closes before the retained recovery lease narrows to non-microphone work. */
    @Test
    fun retainedAudioFailureKeepsRecoveryUntilExplicitDismissal() {
        var stops = 0
        val f = fixture(stopDurableSession = { stops += 1 })
        f.startDeferredFinishError()
        assertTrue(f.isFailed)
        assertTrue(f.controller.hasDurableSession)
        assertTrue(f.controller.foregroundMicrophoneRequired)
        requireNotNull(f.platform.callerAudioFinishCallback).invoke()
        assertTrue(f.controller.hasDurableSession)
        assertFalse(f.controller.foregroundMicrophoneRequired)
        assertEquals(0, stops)
        assertTrue(f.platform.pendingCallerAudio)
        requireNotNull(f.platform.callerAudioFinishCallback).invoke()
        f.platform.tracksCallerAudioDisposal = true
        f.controller.dismissFailure()
        assertEquals(1, stops)
        assertFalse(f.platform.pendingCallerAudio)
    }

    /** The closure watchdog stops a stalled recorder rather than pretending it already closed. */
    @Test
    fun stalledFailureRecorderIsForcedClosedWithoutDiscardingRecovery() {
        val f = fixture()
        f.startDeferredFinishError()
        f.scheduler.advanceBy(999L)
        assertEquals(0, f.platform.forcedCallerAudioClosures)
        assertTrue(f.controller.foregroundMicrophoneRequired)
        f.scheduler.advanceBy(1L)
        assertEquals(1, f.platform.forcedCallerAudioClosures)
        assertFalse(f.controller.foregroundMicrophoneRequired)
        assertTrue(f.controller.hasDurableSession)
        assertTrue(f.platform.pendingCallerAudio)
    }

    /** A closure exception cannot substitute for the native callback's proof. */
    @Test
    fun forcedClosureExceptionDoesNotAcknowledgeMicrophone() {
        val f = fixture()
        f.platform.forceCaptureFailure = IllegalStateException("native close failed")
        f.startDeferredFinishError()
        f.scheduler.advanceBy(1_000L)
        assertTrue(f.controller.foregroundMicrophoneRequired)
        assertTrue(f.controller.hasDurableSession)
        requireNotNull(f.platform.callerAudioFinishCallback).invoke()
        assertFalse(f.controller.foregroundMicrophoneRequired)
        f.controller.dismissFailure()
    }

    /** No queued PCM does not imply that a discarded native recorder has finished closing. */
    @Test
    fun transcriptOnlyFailureForcesDiscardedCaptureClosed() {
        val f = fixture(draft = TextFieldValue("Keep"), platform = FakePlatform(deferCaptureCompletion = true))
        f.startSegment("first segment")
        f.platform.listener.onBeginningOfSpeech()
        f.controller.send()
        assertTrue(f.isProcessing)
        assertTrue(f.controller.foregroundMicrophoneRequired)
        f.platform.tracksCallerAudioDisposal = true
        f.platform.discardCaptureActive = true
        f.platform.deferDiscardClosure = true
        f.platform.deferCallerAudioFinish = true
        f.onError(ConversationDictationFailure.ProviderUnavailable)
        val failed = f.assertFailed(retained = "first segment")
        assertTrue(failed.recognitionIncomplete)
        assertTrue(f.controller.hasDurableSession)
        assertTrue(f.controller.foregroundMicrophoneRequired)
        f.scheduler.advanceBy(1_000L)
        assertEquals(1, f.platform.forcedCallerAudioClosures)
        assertFalse(f.controller.foregroundMicrophoneRequired)
        assertTrue(f.isIdle)
        f.controller.dismissFailure()
    }

    /** Recognition generations share capture ownership, but a new gesture cannot inherit it. */
    @Test
    fun captureBoundaryStartsOncePerLogicalGesture() {
        val f = fixture()
        f.start()
        assertEquals(1, f.platform.captureSessionsStarted)
        f.onResult("first segment")
        f.scheduler.advanceBy(500L)
        assertEquals(1, f.platform.captureSessionsStarted)
        f.controller.cancel()
        f.start()
        assertEquals(2, f.platform.captureSessionsStarted)
        f.controller.cancel()
    }

    /** Service loss preserves explicit completion through safe send or ordinary-composer fallback. */
    @Test
    fun serviceLossDuringSendReturnsSavedTextToComposer() {
        val f = fixture(draft = TextFieldValue("Keep"))
        f.startSegment("first segment")
        f.platform.listener.onBeginningOfSpeech()
        f.controller.send()
        assertTrue(f.isProcessing)
        f.destroyService()
        f.assertIdle("first segment Keep")
        f.controller.dismissFailure()
    }

    /** A completed transcript remains complete when its queued validation is interrupted. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun serviceLossDuringCompletedValidationDoesNotMarkTextIncomplete() =
        runTest {
            val validation = CompletableDeferred<ConversationDictationTargetValidation>()
            val f =
                fixture(
                    draft = TextFieldValue("Keep"),
                    targetValidator = { _, _ -> validation.await() },
                    targetValidationScope = this,
                )
            f.sendAndResult("completed text")
            runCurrent()
            f.destroyService()
            assertTrue(f.isIdle)
            validation.complete(ConversationDictationTargetValidation.Available)
            advanceUntilIdle()
            assertTrue(f.isIdle)
            f.controller.dismissFailure()
        }

    /** Teardown failure cannot hold app audio ownership forever or pretend native closure succeeded. */
    @Test
    fun discardExceptionReleasesAppAudioWithoutAcknowledgingNativeClosure() {
        var available = true
        var releases = 0
        var restored = 0
        val f =
            fixture(
                tryAcquireMicrophone = { available.also { available = false } },
                releaseMicrophone = {
                    available = true
                    releases++
                },
                onAfterAudioCapture = { restored++ },
            )
        f.start()
        f.platform.discardCaptureFailure = IllegalStateException("discard failed")
        f.onError(ConversationDictationFailure.ProviderUnavailable)
        assertEquals(1, releases)
        assertEquals(1, restored)
        assertTrue(f.controller.foregroundMicrophoneRequired)
        f.platform.discardCaptureFailure = null
        f.controller.dismissFailure()
        val oldSession = f.platform.session
        f.start()
        f.scheduler.advanceBy(500L)
        assertTrue(f.platform.session !== oldSession)
        assertTrue(f.platform.session.started)
        assertFalse(available)
        f.controller.cancel()
        assertEquals(2, releases)
        assertEquals(2, restored)
    }

    /** A native-closure callback treats an unreadable queue as retained instead of crashing Main. */
    @Test
    fun closureStateQueryFailureKeepsRecoveryLeaseWithoutCrashing() {
        val f = fixture()
        f.startDeferredFinishError()
        val failed = f.failed
        f.platform.callerAudioStateFailure = IllegalStateException("capture state failed")
        f.scheduler.advanceBy(1_000L)
        assertFalse(f.controller.foregroundMicrophoneRequired)
        assertTrue(f.controller.hasDurableSession)
        assertTrue(f.controller.state === failed)
        f.platform.callerAudioStateFailure = null
        f.controller.dismissFailure()
    }

    /** Both the 119ms tail and long rejected audio retain exact bytes after the protection deadline. */
    @Test
    fun finalNoMatchRetainsActualShortAndLongPcmUntilExplicitResolution() {
        for (tailBytes in listOf(3_808, 851_200)) {
            val f = fixture()
            val buffer = ConversationDictationAudioChunkBuffer(1L)
            val prefix = ByteArray(320_000) { 1 }
            val tail = ByteArray(tailBytes) { (it % 127 + 1).toByte() }
            assertTrue(buffer.append(prefix, prefix.size, hasSpeech = true))
            assertTrue(buffer.sealCurrentIfAtLeast(prefix.size))
            assertTrue(buffer.append(tail, tail.size, hasSpeech = true))
            buffer.finish()
            f.platform.audioBuffer = buffer
            f.startPending()
            f.platform.tracksCallerAudioDisposal = true
            f.onResult("first")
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
                f.onResult("tail$part")
                if (offset < tailBytes) f.scheduler.runDelay(50L)
            }
            assertEquals(tailBytes, offset)
            assertEquals(0, buffer.bufferedBytes)
            f.assertIdle("first " + (1..part).joinToString(" ") { "tail$it" })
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
        assertEquals("Draft first", f.text)
        assertFalse(f.controller.completionControlsRequired)
        f.controller.retryComposerAudio(access)
        assertEquals(ConversationDictationComposerPhase.Transcribing, f.controller.composerAccess(ACCOUNT, GROUP).phase)
        f.controller.discardComposerAudio(access)
        assertTrue(f.platform.pendingCallerAudio)
        f.scheduler.runDelay(50L)
        f.finishPending("tail")
        f.assertIdle("Draft first tail")
    }

    @Test
    fun confirmedComposerDiscardPreservesEditsAndNextGestureCapturesCurrentReply() {
        val f = retainedComposerFixture()
        val access = f.controller.composerAccess(ACCOUNT, GROUP)
        f.editDraft("Current edit", atEnd = true)
        f.controller.discardComposerAudio(access)
        f.assertIdle("Current edit")
        assertFalse(f.platform.pendingCallerAudio)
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
        val f = fixture(targetAvailable = { available })
        f.startPendingSegment("first")
        f.controller.paste()
        f.platform.session.callerAudioFinalChunk = true
        exhaustFinalNoMatch(f)
        available = false
        val access = f.controller.composerAccess(ACCOUNT, GROUP)
        assertEquals(ConversationDictationComposerPhase.TargetUnavailable, access.phase)
        f.controller.retryComposerAudio(access)
        assertTrue(f.isFailed)
        val fresh = fixture(targetReplyAvailable = { false })
        val rejected = fresh.controller.requestComposerStart(ACCOUNT, GROUP, TextFieldValue(""), "removed")
        assertEquals(ConversationDictationComposerPhase.Protected, rejected.phase)
    }

    @Test
    fun failedAvailabilityReadProducesInspectableAccessWithoutStartingCapture() {
        var throwOnRead = false
        val f = fixture(targetAvailable = { if (throwOnRead) error("unavailable") else true })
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

    /** Only background protection expires; explicit dismissal owns destruction of retained PCM. */
    @Test
    fun recoveryProtectionExpiresWithoutDiscardingPcmAndExplicitDismissalClearsIt() {
        var expired = 0
        var stops = 0
        val f = fixture(onRecoveryExpired = { expired++ }, stopDurableSession = { stops++ })
        f.startPendingTrackedError()
        f.scheduler.advanceBy(30 * 60 * 1_000L - 1L)
        assertTrue(f.platform.pendingCallerAudio)
        assertTrue(f.controller.hasDurableSession)
        f.scheduler.advanceBy(1L)
        assertTrue(f.isFailed)
        assertTrue(f.platform.pendingCallerAudio)
        assertEquals(0, f.platform.discardedCallerAudio)
        assertFalse(f.controller.hasDurableSession)
        assertEquals(1, stops)
        assertEquals(1, expired)
        assertEquals("", f.text)
        f.controller.dismissFailure()
        assertEquals(1, f.platform.discardedCallerAudio)
        f.start()
        f.platform.pendingCallerAudio = true
        f.onError(ConversationDictationFailure.ProviderUnavailable)
        f.controller.dismissFailure()
        f.scheduler.advanceBy(30 * 60 * 1_000L)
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
                            draft = draftOf("Draft", atEnd = true),
                            targetValidationScope = this,
                            startDurableSession = { _, ready ->
                                starts++
                                ready()
                                true
                            },
                            onRecoveryExpired = { expired++ },
                            sendTranscriptIfOriginUnchanged = countSend(accept = false) { sends++ },
                        )
                    f.sendAndResult("retained")
                    advanceUntilIdle()
                    assertEquals(1, sends)
                    f.editDraft(edited)
                    f.controller.onAppForegrounded()
                    assertFalse(f.controller.hasUnrecoveredTranscript)
                    assertFalse(f.controller.canRetryRecoveredSend)
                    assertFalse(f.controller.hasDurableSession)
                    if (paste) f.controller.paste() else repeat(2) { f.controller.retry() }
                    advanceUntilIdle()
                    f.assertIdle(edited, expectedWrites = 1)
                    assertFalse(f.controller.hasDurableSession)
                    assertEquals(1, starts)
                    assertEquals(1, sends)
                    f.scheduler.sleepWithoutDispatch(30 * 60 * 1_000L)
                    f.controller.onAppForegrounded()
                    assertTrue(f.isIdle)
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
                        draft = draftOf("Draft", atEnd = true),
                        targetValidationScope = this,
                        onDraftRead = { check(!readUnavailable) },
                        onRecoveryExpired = { expired++ },
                    )
                f.sendAndResult("retained")
                advanceUntilIdle()
                assertTrue(f.isIdle)
                f.editDraft(edited)
                readUnavailable = true
                f.controller.paste()
                f.controller.retry()
                f.controller.onAppForegrounded()
                f.scheduler.sleepWithoutDispatch(30 * 60 * 1_000L)
                f.controller.onAppForegrounded()
                f.assertIdle(edited, expectedWrites = 1)
                assertFalse(f.controller.hasDurableSession)
                assertEquals(0, expired)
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
                    draft = draftOf("Draft", atEnd = true),
                    targetValidationScope = this,
                    onDraftRead = { check(!readUnavailable) },
                    startDurableSession = { _, ready ->
                        starts++
                        ready()
                        true
                    },
                    sendTranscriptIfOriginUnchanged = countSend(accept = false) { sends++ },
                )
            f.sendAndResult("retained")
            advanceUntilIdle()
            f.editDraft("Edited saved text")
            val recognizers = f.platform.sessions.size
            readUnavailable = true
            repeat(2) { f.controller.retry() }
            f.controller.onAppForegrounded()
            f.assertIdle("Edited saved text")
            assertFalse(f.controller.hasDurableSession)
            assertEquals(1, starts)
            assertEquals(1, sends)
            assertEquals(recognizers, f.platform.sessions.size)
        }

    /** An involuntary replay teardown respects saved edits while protecting any unrecognized PCM. */
    @Test
    fun serviceTeardownCompletesSupersededPasteOnlyWithoutPendingAudio() {
        for (audioPending in listOf(false, true)) {
            val platform = callerAudioPlatform()
            val f = fixture(draft = draftOf("Draft", atEnd = true), platform = platform)
            f.startSegment("recognized prefix")
            f.controller.paste()
            platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
            assertTrue(f.isFailed)
            assertEquals("Draft recognized prefix", f.text)
            f.editDraft("Edited saved text")
            f.controller.retry()
            val token = checkNotNull(f.controller.notificationSessionToken)
            platform.pendingCallerAudio = audioPending
            f.controller.onDurableServiceDestroyed(token)
            assertEquals(!audioPending, f.isIdle)
            assertEquals(audioPending, f.controller.canRetryRetainedAudio)
            assertEquals("Edited saved text", f.text)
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
                fixture(targetValidationScope = this, allowDraftWrite = { false }, onRecoveryExpired = { expired++ })
            f.sendAndResult("unsaved")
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
            f.assertFailed(retained = "unsaved")
            assertFalse(f.start())
        }

    /** A storage exception leaves Paste's words in fenced recovery instead of completing a partial draft. */
    @Test
    fun throwingPasteWriteRetainsRecognizedTranscript() {
        val f =
            fixture(
                draft = draftOf("Draft", atEnd = true),
                allowDraftWrite = { throw IllegalStateException("draft store unavailable") },
            )
        f.pasteAndResult("recognized")
        f.assertFailed(retained = "recognized", expectedText = "Draft")
        assertTrue(f.controller.hasUnrecoveredTranscript)
        assertEquals(0, f.writes)
    }

    /** A sleeping device cannot reattach expired PCM before its delayed timer is dispatched. */
    @Test
    fun foregroundReturnExpiresProtectionAfterSleepWithoutDiscardingOrReattaching() {
        var starts = 0
        var expired = 0
        val f =
            fixture(onRecoveryExpired = { expired++ }, startDurableSession = { _, ready ->
                starts++
                ready()
                true
            })
        f.startPendingTrackedError()
        val delayedExpiry = f.scheduler.latestCallback()
        f.destroyService()
        f.scheduler.sleepWithoutDispatch(30 * 60 * 1_000L)
        f.controller.onAppForegrounded()
        delayedExpiry()
        f.controller.onAppForegrounded()
        assertTrue(f.isFailed)
        assertTrue(f.platform.pendingCallerAudio)
        assertFalse(f.controller.hasDurableSession)
        assertEquals(0, f.platform.discardedCallerAudio)
        assertEquals(1, starts)
        assertEquals(1, expired)
        assertEquals(0, f.writes)
    }

    /** An explicit Retry reacquires foreground protection for retained PCM after sleep. */
    @Test
    fun retryReacquiresProtectionForRetainedPcmAfterSleep() {
        var expired = 0
        val f = fixture(onRecoveryExpired = { expired++ })
        f.startPendingTrackedError()
        val sessions = f.platform.sessions.size
        f.scheduler.sleepWithoutDispatch(35 * 60 * 1_000L)
        f.controller.retry()
        assertTrue(f.isStarting)
        assertTrue(f.platform.pendingCallerAudio)
        assertTrue(f.controller.hasDurableSession)
        assertFalse(f.controller.foregroundMicrophoneRequired)
        assertEquals(sessions, f.platform.sessions.size)
        f.controller.onAppBackgrounded()
        assertTrue(f.isStarting)
        assertEquals(0, f.platform.discardedCallerAudio)
        f.scheduler.runDelay(500L)
        assertEquals(sessions + 1, f.platform.sessions.size)
        assertEquals(1, expired)
        assertEquals(0, f.writes)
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
                    startDurableSession = { _, ready ->
                        starts++
                        if (holdPromotion) acknowledgePromotion = ready else ready()
                        true
                    },
                )
            f.startPendingTrackedError()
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
                startDurableSession = { _, ready ->
                    ready()
                    acceptsPromotion
                },
            )
        f.startPendingTrackedError()
        f.scheduler.sleepWithoutDispatch(35 * 60 * 1_000L)
        acceptsPromotion = false
        val sessions = f.platform.sessions.size
        f.controller.retry()
        assertTrue(f.isFailed)
        assertFalse(f.controller.hasDurableSession)
        assertTrue(f.platform.pendingCallerAudio)
        assertEquals(0, f.platform.discardedCallerAudio)
        f.scheduler.advanceBy(500L)
        assertEquals(sessions, f.platform.sessions.size)
        assertTrue(f.isFailed)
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
                val f =
                    fixture(
                        targetValidationScope = this,
                        onRecoveryExpired = { expired++ },
                        sendTranscriptIfOriginUnchanged = countSend(accept = false) { sends++ },
                    )
                f.sendAndResult("retained body")
                advanceUntilIdle()
                assertTrue(f.isIdle)
                assertEquals(1, sends)
                f.scheduler.sleepWithoutDispatch(30 * 60 * 1_000L)
                if (paste) f.controller.paste() else f.controller.retry()
                advanceUntilIdle()
                f.assertIdle("retained body", expectedWrites = 1)
                assertEquals(1, sends)
                assertEquals(0, expired)
            }
        }

    /** Expiry cannot authorize a new recording; explicit discard fences the queued old timer. */
    @Test
    fun freshStartAfterSleepCannotBeExpiredByOldRecoveryCallback() {
        var expired = 0
        val f = fixture(onRecoveryExpired = { expired++ })
        f.startPendingTrackedError()
        val delayedExpiry = f.scheduler.latestCallback()
        f.scheduler.sleepWithoutDispatch(30 * 60 * 1_000L)
        assertFalse(f.start())
        assertTrue(f.platform.pendingCallerAudio)
        f.controller.dismissFailure()
        assertTrue(f.start())
        val replacement = f.controller.state
        assertTrue(replacement is ConversationDictationState.Starting)
        delayedExpiry()
        assertTrue(f.controller.state === replacement)
        assertTrue(f.controller.hasDurableSession)
        assertEquals(1, expired)
    }

    /** Recovery remains usable just before the elapsed deadline, including after deep sleep. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun pasteBeforeElapsedDeadlineCompletesAndFencesOldExpiry() =
        runTest {
            var expired = 0
            var allowWrite = false
            val f =
                fixture(
                    targetValidationScope = this,
                    onRecoveryExpired = { expired++ },
                    allowDraftWrite = { allowWrite },
                )
            f.sendAndResult("retained body")
            advanceUntilIdle()
            assertTrue(f.isFailed)
            val delayedExpiry = f.scheduler.latestCallback()
            f.scheduler.sleepWithoutDispatch(30 * 60 * 1_000L - 1L)
            allowWrite = true
            f.controller.paste()
            advanceUntilIdle()
            f.scheduler.sleepWithoutDispatch(1L)
            delayedExpiry()
            f.assertIdle("retained body", expectedWrites = 1)
            assertEquals(0, expired)
        }

    private fun retainedComposerFixture(
        platform: FakePlatform = FakePlatform(),
        deferredClosure: Boolean = false,
    ): Fixture {
        val f = fixture(draft = draftOf("Draft", atEnd = true), platform = platform)
        platform.pendingCallerAudio = true
        platform.deferCallerAudioFinish = deferredClosure
        f.start()
        platform.tracksCallerAudioDisposal = true
        platform.listener.onResult("first")
        f.scheduler.runDelay(500L)
        f.controller.paste()
        platform.session.callerAudioFinalChunk = true
        exhaustFinalNoMatch(f)
        return f
    }

    private fun Fixture.startDeferredFinishError() {
        platform.deferCallerAudioFinish = true
        startPending()
        onError(ConversationDictationFailure.ProviderUnavailable)
    }

    private fun Fixture.startPendingTrackedError() {
        startPending()
        platform.tracksCallerAudioDisposal = true
        onError(ConversationDictationFailure.ProviderUnavailable)
    }
}
