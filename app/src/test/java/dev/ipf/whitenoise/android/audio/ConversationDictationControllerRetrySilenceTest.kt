package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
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
class ConversationDictationControllerRetrySilenceTest : ConversationDictationControllerHarness() {
    @Test
    fun grantedPermissionRejectedByRecognitionServiceRetriesOnceWithoutProviderActivity() {
        var microphoneReleases = 0
        var durableStops = 0
        val f =
            fixture(
                draft = draftOf("Keep", atEnd = true),
                releaseMicrophone = { microphoneReleases += 1 },
                stopDurableSession = { durableStops += 1 },
            )
        f.start()
        val rejectedSession = f.platform.session
        f.platform.configured = false
        f.onError(ConversationDictationFailure.PermissionDenied)

        assertTrue(f.isStarting)
        assertEquals(0L, f.controller.providerActivityRequestId)
        assertFalse(f.controller.ownsMicrophone)
        assertTrue(f.controller.hasDurableSession)
        assertTrue(rejectedSession.destroyed)
        assertEquals(1, f.platform.recognitionConfigurationChecks)
        f.scheduler.runDelay(500L)
        assertEquals(2, f.platform.sessions.size)
        assertTrue(f.controller.ownsMicrophone)

        f.onError(ConversationDictationFailure.PermissionDenied)
        f.assertFailed(reason = ConversationDictationFailure.ProviderAccessRejected)
        assertEquals(0L, f.controller.providerActivityRequestId)
        assertEquals(2, microphoneReleases)
        assertEquals(1, durableStops)
    }

    @Test
    fun completionDuringPermissionRetryPreservesProviderFailureWithoutDelivery() {
        listOf("stop", "paste", "send").forEach { action ->
            var sends = 0
            val f = fixture(draft = TextFieldValue("Keep"), sendTranscriptIfOriginUnchanged = countSend { sends += 1 })
            f.start()
            val stale = f.platform.listener
            stale.onError(ConversationDictationFailure.PermissionDenied)

            when (action) {
                "paste" -> f.controller.paste()
                "send" -> f.controller.send()
                else -> f.controller.stop()
            }
            f.scheduler.advanceBy(1_000L)
            stale.onReady()
            stale.onResult("late words")

            f.assertFailed(reason = ConversationDictationFailure.ProviderAccessRejected, expectedText = "Keep")
            assertEquals(1, f.platform.sessions.size)
            assertEquals(0, f.writes)
            assertEquals(0, sends)
            assertFalse(f.controller.ownsMicrophone)
            assertFalse(f.controller.hasDurableSession)
        }
    }

    @Test
    fun fatalErrorAfterCompletionPreservesCauseInsteadOfNoSpeech() {
        listOf(ConversationDictationFailure.PermissionDenied, ConversationDictationFailure.Network).forEach { error ->
            val f = fixture(draft = TextFieldValue("Keep"))
            f.start()
            f.controller.paste()
            f.onError(error)

            val expected =
                if (error == ConversationDictationFailure.PermissionDenied) {
                    ConversationDictationFailure.ProviderAccessRejected
                } else {
                    error
                }
            f.assertFailed(reason = expected)
            assertEquals(0, f.writes)
            assertFalse(f.controller.ownsMicrophone)
            assertFalse(f.controller.hasDurableSession)
        }
    }

    @Test
    fun retryExhaustionRechecksRevokedMicrophoneAccess() {
        listOf(
            ConversationDictationMicrophoneAccess.RuntimePermissionRequired to
                ConversationDictationFailure.PermissionDenied,
            ConversationDictationMicrophoneAccess.AppOpDenied to
                ConversationDictationFailure.PermissionPermanentlyDenied,
            ConversationDictationMicrophoneAccess.MicrophoneMuted to ConversationDictationFailure.MicrophoneMuted,
        ).forEach { (access, expected) ->
            val f = fixture(draft = TextFieldValue("Keep"))
            f.start()
            f.onError(ConversationDictationFailure.PermissionDenied)
            f.scheduler.runDelay(500L)
            f.platform.microphoneAccessOverride = access
            f.onError(ConversationDictationFailure.PermissionDenied)

            f.assertFailed(reason = expected)
            assertEquals(0, f.writes)
            assertFalse(f.controller.ownsMicrophone)
        }
    }

    @Test
    fun successfulRetryAndCancellationClearPriorProviderFailure() {
        val f = fixture(draft = TextFieldValue("Keep"))
        f.start()
        f.onError(ConversationDictationFailure.PermissionDenied)
        f.scheduler.runDelay(500L)
        f.platform.listener.onReady()
        f.controller.paste()
        f.onResult(null)
        f.assertFailed(reason = ConversationDictationFailure.NoSpeech)

        f.controller.dismissFailure()
        f.start()
        f.onError(ConversationDictationFailure.PermissionDenied)
        f.controller.cancel()
        f.start()
        f.controller.paste()
        f.onResult(null)
        f.assertFailed(reason = ConversationDictationFailure.NoSpeech)
    }

    @Test
    fun sendDuringFailedRecoveryKeepsRecoveredTextWithoutDispatching() {
        var sends = 0
        val f = fixture(draft = TextFieldValue("Keep"), sendTranscriptIfOriginUnchanged = countSend { sends += 1 })
        f.startSegment("first segment")
        f.onError(ConversationDictationFailure.PermissionDenied)
        f.controller.send()

        f.assertIdle("first segment Keep", expectedWrites = 1)
        assertEquals(0, sends)
        assertFalse(f.controller.ownsMicrophone)
        assertFalse(f.controller.hasDurableSession)
    }

    @Test
    fun emptyRetryCompletionBeforeReadyPreservesOriginalProviderFailure() {
        listOf(false, true).forEach { errorCallback ->
            val f = fixture(draft = TextFieldValue("Keep"))
            f.start()
            f.onError(ConversationDictationFailure.PermissionDenied)
            f.scheduler.runDelay(500L)
            f.controller.paste()
            if (errorCallback) f.onError(ConversationDictationFailure.NoSpeech) else f.onResult(null)

            f.assertFailed(reason = ConversationDictationFailure.ProviderAccessRejected)
            assertEquals(0, f.writes)
            assertFalse(f.controller.ownsMicrophone)
        }
    }

    @Test
    fun confirmedSilentRetryCompletionPreservesOriginalProviderFailure() {
        val f = fixture(draft = TextFieldValue("Keep"))
        f.startPending()
        f.onError(ConversationDictationFailure.PermissionDenied)
        f.scheduler.runDelay(500L)

        f.controller.paste()
        val silentRetrySession = f.platform.session
        silentRetrySession.callerAudioHasSpeech = false
        f.platform.pendingCallerAudio = false
        f.onResult(null)

        assertEquals(1, silentRetrySession.acknowledgedCallerAudio)
        f.assertFailed(reason = ConversationDictationFailure.ProviderAccessRejected, expectedText = "Keep")
        assertEquals(0, f.writes)
        assertFalse(f.controller.ownsMicrophone)
    }

    @Test
    fun emptyDisconnectCompletionPreservesCauseWithoutSending() {
        val f = fixture(draft = TextFieldValue("Keep"))
        f.start()
        f.onError(ConversationDictationFailure.ProviderDisconnected)
        f.controller.send()
        f.scheduler.advanceBy(1_000L)

        f.assertFailed(reason = ConversationDictationFailure.ProviderDisconnected)
        assertEquals(0, f.writes)
        assertEquals(1, f.platform.sessions.size)
        assertFalse(f.controller.ownsMicrophone)
    }

    @Test
    fun successfulRetryStillDeliversRecognizedTextOnce() {
        val f = fixture(draft = draftOf("Keep", atEnd = true))
        f.start()
        f.onError(ConversationDictationFailure.PermissionDenied)
        f.scheduler.runDelay(500L)
        val recovered = f.platform.listener
        recovered.onReady()
        f.controller.paste()
        recovered.onResult("recovered words")
        recovered.onResult("duplicate")

        f.assertIdle("Keep recovered words", expectedWrites = 1)
        assertFalse(f.controller.ownsMicrophone)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun successfulRetryStillSendsRecognizedTextExactlyOnce() =
        runTest {
            var sends = 0
            val f = sendFixture(this, draft = TextFieldValue("Keep"), send = countSend { sends += 1 })
            f.start()
            f.onError(ConversationDictationFailure.PermissionDenied)
            f.scheduler.runDelay(500L)
            val recovered = f.platform.listener
            recovered.onReady()
            f.controller.send()
            recovered.onResult("recovered words")
            recovered.onResult("duplicate")
            advanceUntilIdle()

            assertEquals(1, sends)
            assertTrue(f.isIdle)
            assertFalse(f.controller.ownsMicrophone)
        }

    @Test
    fun providerRejectionAfterStopPreservesAccumulatedTextInTheDraft() {
        val f = fixture(draft = TextFieldValue("Keep"))
        f.startSegment("first segment")
        f.platform.listener.onBeginningOfSpeech()
        f.controller.paste()
        f.onError(ConversationDictationFailure.PermissionDenied)

        f.assertIdle("Keep first segment", expectedWrites = 1)
        assertFalse(f.controller.ownsMicrophone)
    }

    @Test
    fun rapidEmptyRetryExhaustionPreservesProviderFailureAndUsefulText() {
        listOf(false, true).forEach { withText ->
            val f = fixture(draft = TextFieldValue("Keep"))
            if (withText) f.startSegment("first segment") else f.start()
            f.onError(ConversationDictationFailure.PermissionDenied)
            f.scheduler.runDelay(500L)
            f.retryNoSpeech(delayMillis = 500L)
            f.onError(ConversationDictationFailure.NoSpeech)

            if (withText) {
                f.assertIdle("Keep first segment")
            } else {
                f.assertFailed(reason = ConversationDictationFailure.ProviderAccessRejected)
            }
            assertEquals(if (withText) 1 else 0, f.writes)
            assertEquals(if (withText) "Keep first segment" else "Keep", f.text)
            assertFalse(f.controller.ownsMicrophone)
            assertFalse(f.controller.hasDurableSession)
        }
    }

    /** Revoked access must never open another recording surface after recognition fails. */
    @Test
    fun microphoneAccessLostDuringCaptureDoesNotLaunchProviderActivity() {
        listOf(
            ConversationDictationMicrophoneAccess.RuntimePermissionRequired to
                ConversationDictationFailure.PermissionDenied,
            ConversationDictationMicrophoneAccess.AppOpDenied to
                ConversationDictationFailure.PermissionPermanentlyDenied,
            ConversationDictationMicrophoneAccess.MicrophoneMuted to ConversationDictationFailure.MicrophoneMuted,
        ).forEach { (access, failure) ->
            val f = fixture(draft = TextFieldValue("Keep"))
            f.start()
            f.platform.microphoneAccessOverride = access
            f.onError(ConversationDictationFailure.PermissionDenied)

            f.assertFailed(reason = failure, expectedText = "Keep")
            assertEquals(0L, f.controller.providerActivityRequestId)
            assertFalse(f.controller.ownsMicrophone)
            assertFalse(f.controller.hasDurableSession)
            assertEquals(0, f.writes)
        }
    }

    @Test
    fun providerActivityAlsoWaitsForTheSharedFirstUseDisclosure() {
        val controller = disclosureController(FakePlatform(hasPermission = false))
        controller.requestProviderActivityStart(ACCOUNT, GROUP, TextFieldValue(""))
        assertTrue(controller.state is ConversationDictationState.DisclosureRequired)
        assertEquals(0L, controller.providerActivityRequestId)

        controller.acceptDisclosure()
        assertTrue(controller.state is ConversationDictationState.ProviderActivityRequired)
        assertEquals(1L, controller.providerActivityRequestId)
        assertFalse(controller.ownsMicrophone)
    }

    @Test
    fun providerActivityCancellationAndUnavailableProviderAreDeterministic() {
        val cancelled = fixture(draft = TextFieldValue("Keep"))
        cancelled.startProviderActivity()
        cancelled.controller.onProviderActivityCancelled()
        cancelled.controller.onProviderActivityResult("late")
        cancelled.assertIdle("Keep", expectedWrites = 0)

        val unavailable = fixture(draft = TextFieldValue("Keep"), platform = FakePlatform(activityAvailable = false))
        unavailable.startProviderActivity(launch = false)
        unavailable.assertFailed(reason = ConversationDictationFailure.ProviderUnavailable)

        val empty = fixture(draft = draftOf("Keep", atEnd = true))
        empty.startProviderActivity()
        empty.controller.onProviderActivityResult("   ")
        empty.assertFailed(reason = ConversationDictationFailure.NoSpeech, expectedText = "Keep")
    }

    @Test
    fun providerActivityReadinessIsBoundedAndNeverAcquiresTheMicrophone() {
        val platform = FakePlatform(deferActivityReadiness = true)
        val events = mutableListOf<ConversationDictationReadinessEvent>()
        var microphoneAcquireCalls = 0
        val f =
            fixture(
                draft = TextFieldValue("Keep"),
                platform = platform,
                tryAcquireMicrophone = {
                    microphoneAcquireCalls += 1
                    true
                },
                onReadinessEvent = events::add,
            )
        f.startProviderActivity(launch = false)

        assertTrue(f.controller.state is ConversationDictationState.CheckingProvider)
        assertEquals(0L, f.controller.providerActivityRequestId)
        assertEquals(0, microphoneAcquireCalls)
        assertFalse(f.controller.ownsMicrophone)
        assertEquals(ConversationDictationReadinessPhase.CheckingService, events.single().phase)

        f.scheduler.runLatest()
        f.assertFailed(reason = ConversationDictationFailure.TimedOut)
        assertEquals(ConversationDictationReadinessPhase.TimedOut, events.last().phase)
        assertTrue(platform.readinessCancelled)
        assertEquals(0, microphoneAcquireCalls)
    }

    @Test
    fun cancelledAndStaleProviderReadinessCallbacksCannotLaunch() {
        val platform = FakePlatform(deferActivityReadiness = true)
        val f = fixture(draft = TextFieldValue("Keep"), platform = platform)
        f.startProviderActivity(launch = false)
        val staleCallback = platform.activityReadinessCallback
        f.controller.cancel()
        staleCallback(true)

        assertTrue(f.isIdle)
        assertEquals(0L, f.controller.providerActivityRequestId)
        assertTrue(platform.readinessCancelled)
    }

    @Test
    fun providerReadinessTransitionsToLaunchExactlyOnce() {
        val platform = FakePlatform(deferActivityReadiness = true)
        val events = mutableListOf<ConversationDictationReadinessEvent>()
        val f = fixture(draft = TextFieldValue("Keep"), platform = platform, onReadinessEvent = events::add)
        f.startProviderActivity(launch = false)
        val callback = platform.activityReadinessCallback
        callback(true)
        callback(true)

        assertTrue(f.controller.state is ConversationDictationState.ProviderActivityRequired)
        assertEquals(1L, f.controller.providerActivityRequestId)
        assertEquals(
            listOf(
                ConversationDictationReadinessPhase.CheckingService,
                ConversationDictationReadinessPhase.ServiceReady,
            ),
            events.map { it.phase },
        )
        assertFalse(f.controller.ownsMicrophone)
    }

    @Test
    fun activeProviderActivityKeepsOneStableResultOwnerUntilItReturns() {
        val f = fixture(draft = draftOf("Origin", atEnd = true))
        f.startProviderActivity()
        assertFalse(f.controller.requestStart(OTHER_ACCOUNT, OTHER_GROUP, TextFieldValue("Other")))
        f.controller.onProviderActivityResult("result")
        f.assertIdle("Origin result")
    }

    @Test
    fun staleResultFromReplacedFailedSessionCannotOverwriteNewDraft() {
        val f = fixture(draft = draftOf("One", atEnd = true))
        f.start()
        val firstListener = f.platform.listener
        firstListener.onError(ConversationDictationFailure.Network)
        assertTrue(f.isFailed)

        f.editDraft("Two", atEnd = true)
        f.controller.retry()
        f.scheduler.runDelay(500L)
        val secondListener = f.platform.listener
        firstListener.onResult("stale")
        f.controller.stop()
        secondListener.onResult("fresh")
        assertEquals("Two fresh", f.text)
    }

    @Test
    fun concurrentPrefixAndSuffixEditsKeepAUniqueContextAnchor() {
        val f = fixture(draft = TextFieldValue("Hello brave world", TextRange(6, 11)))
        f.start()
        f.platform.listener.onReady()
        f.editDraft("Note: Hello brave world!", atEnd = true)
        f.controller.stop()
        f.onResult("calm")
        assertEquals("Note: Hello calm world!", f.text)
    }

    @Test
    fun incompatibleConcurrentEditAppendsAutomaticallyAndPreservesBothValues() {
        val f = fixture(draft = TextFieldValue("Original anchor", TextRange(8)))
        f.start()
        f.platform.listener.onReady()
        f.editDraft("Completely rewritten", atEnd = true)
        f.controller.stop()
        f.onResult("dictated words")
        f.assertIdle("Completely rewritten dictated words", expectedWrites = 1)
    }

    @Test
    fun duplicateSuccessIsIdempotent() {
        val f = fixture(draft = draftOf("Hello", atEnd = true))
        f.start()
        val listener = f.platform.listener
        f.controller.stop()
        listener.onResult("there")
        listener.onResult("again")
        assertEquals("Hello there", f.text)
        assertEquals(1, f.writes)
    }

    /** Verifies that provider-final speech keeps the same logical session alive until Done is requested. */
    @Test
    fun providerFinalBeforeDoneStartsANewGenerationWithoutWriting() {
        var releases = 0
        val f = fixture(draft = draftOf("Draft", atEnd = true), releaseMicrophone = { releases += 1 })
        f.start()
        val firstListener = f.platform.listener
        val firstSession = f.platform.session

        firstListener.onResult("early segment")
        assertEquals("Draft", f.text)
        assertEquals(0, f.writes)
        assertEquals(1, releases)
        assertTrue(firstSession.destroyed)
        f.scheduler.advanceBy(500L)
        assertEquals(2, f.platform.sessions.size)
        assertTrue(f.isStarting)
        assertTrue(f.controller.ownsMicrophone)

        firstListener.onResult("stale duplicate")
        f.controller.stop()
        assertEquals("Draft early segment", f.text)
        assertEquals(1, f.writes)
        assertEquals(2, releases)
    }

    /** Verifies that manual completion never treats an ordinary pause as implicit consent to finish. */
    @Test
    fun manualFinishIgnoresAPauseLongerThanTwoSeconds() {
        val f = fixture()
        f.start()
        f.platform.listener.onReady()
        f.scheduler.runThrough(2_500L)
        assertTrue(f.isListening)
        assertEquals(0, f.writes)
    }

    /** Verifies that each supported silence preference commits accumulated speech after its exact threshold. */
    @Test
    fun configuredSilenceThresholdsFinishAccumulatedSpeech() {
        listOf(3_000L, 5_000L, 10_000L).forEach { threshold ->
            val f = fixture(finishAfterSilenceMillis = { threshold })
            f.start()
            f.onResult("finished after silence")
            f.scheduler.runDelay(threshold)
            f.assertIdle("finished after silence")
        }
    }

    /** A short caller-audio utterance must endpoint before any provider-final text exists. */
    @Test
    fun configuredSilenceFinishesShortCallerAudioAndPastesItsFinalTail() {
        val f = silenceCallerAudioFixture()
        f.scheduler.advanceBy(2_999L)
        assertFalse(f.platform.session.stopped)
        f.platform.capturedSilenceMillis = 3_000L
        f.scheduler.advanceBy(1L)

        assertTrue(f.platform.session.stopped)
        assertTrue(f.isProcessing)
        assertEquals(0, f.writes)
        f.finishPending("complete short tail")
        f.assertIdle("complete short tail", expectedWrites = 1)
    }

    /** Automatic endpointing waits for real PCM speech instead of timing out from capture startup. */
    @Test
    fun configuredSilenceDoesNotFinishCallerAudioBeforeSpeech() {
        val f = silenceCallerAudioFixture(silenceMillis = null)
        f.scheduler.advanceBy(9_000L)
        assertFalse(f.platform.session.stopped)
        assertTrue(f.isStarting)
        assertEquals(0, f.writes)
    }

    /** Capture-side speech resets the configured interval even when provider callbacks lag. */
    @Test
    fun configuredSilenceRearmsFromResumedCallerAudioSpeech() {
        val f = silenceCallerAudioFixture()
        f.scheduler.advanceBy(2_500L)
        f.platform.capturedSilenceMillis = 0L

        f.scheduler.advanceBy(500L)
        assertFalse(f.platform.session.stopped)
        f.scheduler.advanceBy(2_999L)
        assertFalse(f.platform.session.stopped)
        f.platform.capturedSilenceMillis = 3_000L
        f.scheduler.advanceBy(1L)
        assertTrue(f.platform.session.stopped)
    }

    /** A delayed provider speech callback must keep using the current capture clock and cannot rearm after stop. */
    @Test
    fun configuredSilenceFencesLaggingProviderSpeechCallbacks() {
        val f = silenceCallerAudioFixture()
        f.scheduler.advanceBy(2_500L)
        f.platform.capturedSilenceMillis = 0L
        f.platform.listener.onBeginningOfSpeech()

        f.scheduler.advanceBy(2_999L)
        assertFalse(f.platform.session.stopped)
        f.platform.capturedSilenceMillis = 3_000L
        f.scheduler.advanceBy(1L)

        assertTrue(f.platform.session.stopped)
        val pendingAfterStop = f.scheduler.liveTaskCount()
        f.platform.listener.onBeginningOfSpeech()
        assertEquals(pendingAfterStop, f.scheduler.liveTaskCount())
    }

    /** The capture clock is logical-session state even when a replacement generation has no stream. */
    @Test
    fun configuredSilenceRetainsCallerAudioClockAcrossRecognizerGenerations() {
        val f = silenceCallerAudioFixture()
        f.platform.sessionCallerAudioOwnedOverride = false
        f.onResult("first chunk")
        f.scheduler.advanceBy(500L)
        assertEquals(2, f.platform.sessions.size)

        f.platform.capturedSilenceMillis = 3_000L
        f.scheduler.advanceBy(2_750L)

        assertTrue(
            f.platform.sessions
                .last()
                .stopped,
        )
        f.finishPending("final tail")
        assertEquals("first chunk final tail", f.text)
        assertEquals(1, f.writes)
    }

    /**
     * Automatic completion sends its final tail when that is what the silence setting asks for.
     *
     * This is the one path allowed to send without a button press, and only because someone chose
     * it for silence specifically, so it shares the short-tail endpoint and delivery pipeline Paste
     * uses rather than a shortcut of its own.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun configuredSilenceFinishesShortCallerAudioAndSendsItsFinalTail() =
        runTest {
            val sent = mutableListOf<String>()
            val f =
                silenceDeliveryFixture(
                    this,
                    sent,
                    ConversationDictationDeliveryMode.SendOnFinish,
                    callerAudioPlatform(0L),
                )
            f.platform.capturedSilenceMillis = 3_000L
            f.scheduler.advanceBy(3_000L)
            f.finishPending("complete short tail")
            advanceUntilIdle()

            assertEquals(listOf("Draft complete short tail"), sent)
            f.assertIdle("")
        }

    /** Automatic completion leaves the transcript in the draft unless silence was set to send. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun configuredSilenceLeavesItsTailInTheDraftWhenPasteIsChosen() =
        runTest {
            val sent = mutableListOf<String>()
            val f =
                silenceDeliveryFixture(
                    this,
                    sent,
                    ConversationDictationDeliveryMode.PasteIntoDraft,
                    callerAudioPlatform(0L),
                )
            f.platform.capturedSilenceMillis = 3_000L
            f.scheduler.advanceBy(3_000L)
            f.finishPending("complete short tail")
            advanceUntilIdle()

            assertEquals("the default automatic choice must not send", emptyList<String>(), sent)
            assertEquals("Draft complete short tail", f.text)
        }

    /**
     * A stored send choice governs automatic completion only, never one a person ended by hand.
     *
     * This is the whole point of narrowing the setting: Done finishes the dictation before the
     * silence timer ever fires, so the transcript belongs in the draft even though the stored
     * choice for silence says send.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aStoredSendChoiceDoesNotReachACompletionEndedByHand() =
        runTest {
            val sent = mutableListOf<String>()
            val f = silenceDeliveryFixture(this, sent, ConversationDictationDeliveryMode.SendOnFinish)
            f.controller.stop()
            f.onResult("ended by hand")
            advanceUntilIdle()

            assertEquals("Done must not inherit the silence setting", emptyList<String>(), sent)
            assertEquals("Draft ended by hand", f.text)
        }

    /** An explicit Paste wins over a stored send choice for the same session. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun anExplicitPasteWinsOverAStoredSendChoice() =
        runTest {
            val sent = mutableListOf<String>()
            val f = silenceDeliveryFixture(this, sent, ConversationDictationDeliveryMode.SendOnFinish)
            f.controller.paste()
            f.onResult("chosen by hand")
            advanceUntilIdle()

            assertEquals("a pressed Paste must win", emptyList<String>(), sent)
            assertEquals("Draft chosen by hand", f.text)
        }

    /** Buffered live speech must not be mistaken for provider silence between 30-second chunks. */
    @Test
    fun bufferedSpeechDefersAutomaticFinishUntilCaptureIsQuietAndTailIsRecognized() {
        val f = silenceCallerAudioFixture()
        f.onResult("first chunk")
        f.scheduler.runDelay(500L)
        f.platform.listener.onReady()

        f.scheduler.runDelay(3_000L)
        assertEquals(0, f.writes)
        assertTrue(f.isListening)
        f.platform.capturedSilenceMillis = 3_000L
        f.scheduler.runDelay(3_000L)
        assertTrue(f.isProcessing)
        assertEquals(0, f.writes)
        f.finishPending("last chunk")
        assertEquals("first chunk last chunk", f.text)
        assertEquals(1, f.writes)
    }

    /** Verifies segment spacing, punctuation attachment, and repeated speech across generations. */
    @Test
    fun segmentAccumulatorPreservesPunctuationAndRepeatedSpeechAcrossGenerations() {
        assertEquals("Hello world", appendConversationDictationSegment("Hello ", "world"))
        assertEquals("你好。世界", appendConversationDictationSegment("你好", "。世界"))
        assertEquals("مرحبا؟", appendConversationDictationSegment("مرحبا", "؟"))
        assertEquals("مرحبا،العالم", appendConversationDictationSegment("مرحبا", "،العالم"))
        val f = fixture()
        f.start()
        listOf("Hello", "Hello", ",", "world").forEachIndexed { index, segment ->
            f.onResult(segment)
            f.scheduler.advanceBy(500L)
            if (index < 2) assertEquals(index + 2, f.platform.sessions.size)
        }
        f.onResult("world")
        f.controller.stop()
        assertEquals("Hello Hello, world world", f.text)
        assertEquals(1, f.writes)
    }

    /** A duplicate callback from a completed generation is stale and must not append twice. */
    @Test
    fun staleDuplicateFinalFromCompletedGenerationIsIgnored() {
        val f = fixture()
        f.start()
        val firstGeneration = f.platform.listener
        firstGeneration.onResult("Hello")
        f.scheduler.advanceBy(500L)
        assertEquals(2, f.platform.sessions.size)
        firstGeneration.onResult("Hello")
        f.controller.stop()
        assertEquals("Hello", f.text)
    }

    private fun silenceCallerAudioFixture(silenceMillis: Long? = 0L): Fixture =
        fixture(platform = callerAudioPlatform(silenceMillis = silenceMillis), finishAfterSilenceMillis = { 3_000L })
            .apply { start() }

    private fun silenceDeliveryFixture(
        scope: CoroutineScope,
        sent: MutableList<String>,
        mode: ConversationDictationDeliveryMode,
        platform: FakePlatform = FakePlatform(),
    ): Fixture =
        fixture(
            draft = draftOf("Draft", atEnd = true),
            platform = platform,
            finishAfterSilenceMillis = { 3_000L },
            silenceDeliveryMode = { mode },
            targetValidator = AVAILABLE_TARGET,
            targetValidationScope = scope,
            sendTranscriptIfOriginUnchanged = recordPayloads(sent),
        ).apply { start() }
}
