package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.translation.ComposerTranslationState
import dev.ipf.whitenoise.android.translation.TranslationEngine
import dev.ipf.whitenoise.android.translation.TranslationEngineIdentity
import dev.ipf.whitenoise.android.translation.TranslationTrust
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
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
class ConversationDictationControllerTailSendOnFinishTest : ConversationDictationControllerHarness() {
    /** A resolved chunk cannot consume the retry budget of the next caller-audio chunk. */
    @Test
    fun stopResetsRetainedCallerAudioRetryBudgetForTheNextChunk() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.platform.pendingCallerAudio = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onResult("first")
        fixture.scheduler.runDelay(500L)
        fixture.controller.paste()

        fixture.platform.listener.onError(ConversationDictationFailure.NoSpeech)
        fixture.scheduler.runDelay(50L)
        fixture.platform.session.callerAudioHasSpeech = false
        fixture.platform.listener.onResult(null)
        fixture.scheduler.runDelay(50L)

        repeat(2) {
            fixture.platform.listener.onError(ConversationDictationFailure.NoSpeech)
            assertTrue(fixture.controller.state is ConversationDictationState.Starting)
            fixture.scheduler.runDelay(50L)
        }
        fixture.platform.listener.onError(ConversationDictationFailure.NoSpeech)

        assertEquals("first", fixture.drafts.getValue(key()).text)
        assertTrue(fixture.controller.hasDurableSession)
        val failed = fixture.controller.state as ConversationDictationState.Failed
        assertEquals("first", failed.retainedTranscript)
    }

    /** Confirmed silence-only tail audio is consumed once instead of retrying until the drain timeout. */
    @Test
    fun stopAcknowledgesBlankSilenceOnlyTailAndFinalizesAccumulatedSpeech() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.platform.pendingCallerAudio = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onResult("first")
        fixture.scheduler.runDelay(500L)

        fixture.controller.stop()
        val silentTailSession = fixture.platform.session
        silentTailSession.callerAudioHasSpeech = false
        fixture.platform.pendingCallerAudio = false
        fixture.platform.listener.onResult(null)

        assertEquals(1, silentTailSession.acknowledgedCallerAudio)
        assertEquals(0, silentTailSession.retriedCallerAudio)
        assertEquals("first", fixture.drafts.getValue(key()).text)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
    }

    /** Even fully fed silence cannot bypass exact-chunk ownership when acknowledgement fails. */
    @Test
    fun unacknowledgedSilentTailIsRetainedForEitherEmptyProviderOutcome() {
        listOf(false, true).forEach { noSpeech ->
            val fixture = fixture(draft = TextFieldValue(""))
            fixture.platform.pendingCallerAudio = true
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.controller.paste()
            val session = fixture.platform.session
            session.callerAudioHasSpeech = false
            session.callerAudioAcknowledgmentAvailable = false
            if (noSpeech) {
                fixture.platform.listener.onError(ConversationDictationFailure.NoSpeech)
            } else {
                fixture.platform.listener.onResult(null)
            }
            assertEquals(0, session.acknowledgedCallerAudio)
            assertEquals(1, session.retriedCallerAudio)
            assertTrue(fixture.controller.state is ConversationDictationState.Starting)
            assertTrue(fixture.controller.hasDurableSession)
            assertEquals("", fixture.drafts.getValue(key()).text)
        }
    }

    /** A normal no-match for a fully supplied silent tail completes the already recognized text. */
    @Test
    fun pasteAcknowledgesNoSpeechSilentTailWithoutReopeningProvider() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.platform.pendingCallerAudio = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onResult("first")
        fixture.scheduler.runDelay(500L)
        fixture.controller.paste()
        val silentTail = fixture.platform.session
        silentTail.callerAudioHasSpeech = false
        fixture.platform.pendingCallerAudio = false

        fixture.platform.listener.onError(ConversationDictationFailure.NoSpeech)

        assertEquals(1, silentTail.acknowledgedCallerAudio)
        assertEquals(0, silentTail.retriedCallerAudio)
        assertEquals("first", fixture.drafts.getValue(key()).text)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
    }

    /** Even the first final-drain request lets Android finish the preceding recognizer teardown. */
    @Test
    fun finalDrainWaitsForRecognizerTeardownBeforeCreatingNextGeneration() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.platform.pendingCallerAudio = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.controller.paste()
        fixture.platform.listener.onResult("first")

        assertEquals(1, fixture.platform.sessions.size)
        fixture.scheduler.advanceBy(49L)
        assertEquals(1, fixture.platform.sessions.size)
        fixture.scheduler.advanceBy(1L)
        assertEquals(2, fixture.platform.sessions.size)
    }

    /** An early no-match is not permission to acknowledge silence the provider never received fully. */
    @Test
    fun noSpeechRetainsSilentChunkAfterIncompleteFeed() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.platform.pendingCallerAudio = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.controller.paste()
        val incomplete = fixture.platform.session
        incomplete.callerAudioHasSpeech = false
        incomplete.callerAudioFeedComplete = false
        fixture.platform.listener.onError(ConversationDictationFailure.NoSpeech)
        assertEquals(0, incomplete.acknowledgedCallerAudio)
        assertEquals(1, incomplete.retriedCallerAudio)
        assertEquals(1, fixture.platform.sessions.size)
        fixture.scheduler.advanceBy(49L)
        assertEquals(1, fixture.platform.sessions.size)
        fixture.scheduler.advanceBy(1L)
        assertEquals(2, fixture.platform.sessions.size)
    }

    /** The logged 300 ms tail may be quiet speech; retry pacing must preserve it on disconnect. */
    @Test
    fun noSpeechThenDisconnectRetriesRetainedTailWithPacing() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.platform.pendingCallerAudio = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.controller.paste()
        fixture.platform.listener.onResult("recognized body")
        fixture.scheduler.runDelay(50L)
        fixture.platform.listener.onError(ConversationDictationFailure.NoSpeech)
        assertEquals(2, fixture.platform.sessions.size)
        fixture.scheduler.runDelay(50L)
        fixture.platform.listener.onError(ConversationDictationFailure.ProviderDisconnected)
        assertEquals(3, fixture.platform.sessions.size)
        fixture.scheduler.runDelay(500L)
        fixture.platform.pendingCallerAudio = false
        fixture.platform.listener.onResult("quiet last words")
        assertEquals("recognized body quiet last words", fixture.drafts.getValue(key()).text)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
    }

    /** Cancelling a delayed final drain prevents a stale callback or timer from starting capture. */
    @Test
    fun cancelFencesDelayedFinalDrainAndItsLateResult() {
        val fixture = fixture(draft = TextFieldValue("Keep"))
        fixture.platform.pendingCallerAudio = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.controller.paste()
        val oldListener = fixture.platform.listener
        oldListener.onResult("recognized body")
        fixture.controller.cancel()
        oldListener.onResult("late duplicate")
        fixture.scheduler.advanceBy(1_000L)
        assertEquals(1, fixture.platform.sessions.size)
        assertEquals("Keep", fixture.drafts.getValue(key()).text)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
    }

    /** Timeouts retain unrecognized audio and a manual retry receives its own finite drain deadline. */
    @Test
    fun processingTimeoutRetainsTailAndExplicitRetryIsBounded() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.platform.pendingCallerAudio = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onResult("body")
        fixture.scheduler.runDelay(500L)
        fixture.controller.paste()
        fixture.scheduler.advanceBy(90_000L)
        val failed = fixture.controller.state as ConversationDictationState.Failed
        assertEquals("body", failed.retainedTranscript)
        assertEquals("body", fixture.drafts.getValue(key()).text)
        assertTrue(fixture.controller.hasDurableSession)
        fixture.controller.retry()
        fixture.scheduler.runDelay(500L)
        fixture.platform.listener.onReady()
        fixture.scheduler.advanceBy(90_000L)
        assertTrue(fixture.controller.state is ConversationDictationState.Failed)
        assertEquals("body", fixture.drafts.getValue(key()).text)
        assertTrue(fixture.controller.hasDurableSession)
    }

    /** A send request with only confirmed silence fails visibly and never dispatches an empty message. */
    @Test
    fun sendAcknowledgesBlankSilenceOnlyAudioAndFailsNoSpeechWithoutDispatching() {
        var sendCalls = 0
        val fixture =
            fixture(
                draft = TextFieldValue(""),
                sendTranscriptIfOriginUnchanged = {
                    sendCalls += 1
                    true
                },
            )
        fixture.platform.pendingCallerAudio = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))

        fixture.controller.send()
        val silentSession = fixture.platform.session
        silentSession.callerAudioHasSpeech = false
        fixture.platform.pendingCallerAudio = false
        fixture.platform.listener.onResult(null)

        assertEquals(1, silentSession.acknowledgedCallerAudio)
        assertEquals(0, silentSession.retriedCallerAudio)
        assertEquals(0, sendCalls)
        val failed = fixture.controller.state as ConversationDictationState.Failed
        assertEquals(ConversationDictationFailure.NoSpeech, failed.reason)
    }

    /** A transient final-chunk failure retries retained PCM instead of delivering earlier text alone. */
    @Test
    fun stopRetriesDisconnectedCallerAudioChunkWithoutFinalizingPartialText() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.platform.pendingCallerAudio = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onResult("first")
        fixture.scheduler.runDelay(500L)

        fixture.controller.stop()
        val failedSession = fixture.platform.session
        fixture.platform.listener.onError(ConversationDictationFailure.ProviderDisconnected)

        assertEquals(1, failedSession.retriedCallerAudio)
        assertTrue(fixture.controller.state is ConversationDictationState.Starting)
        assertEquals("", fixture.drafts.getValue(key()).text)

        fixture.scheduler.runDelay(500L)
        fixture.platform.pendingCallerAudio = false
        fixture.platform.listener.onResult("recovered tail")

        assertEquals("first recovered tail", fixture.drafts.getValue(key()).text)
    }

    /** Captured tail audio survives a stop request that lands between provider generations. */
    @Test
    fun stopDuringRestartGapSealsAndDrainsCallerAudioTail() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.platform.pendingCallerAudio = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))

        fixture.platform.listener.onResult("first")
        fixture.controller.stop()

        assertEquals(1, fixture.platform.sessions.size)
        fixture.scheduler.runDelay(50L)
        assertEquals(2, fixture.platform.sessions.size)
        fixture.platform.pendingCallerAudio = false
        fixture.platform.listener.onResult("tail")
        assertEquals("first tail", fixture.drafts.getValue(key()).text)
    }

    /** Capture closure releases playback and the logical lease before sealed tail transcription finishes. */
    @Test
    fun restartGapCaptureCloseRestoresPlaybackBeforeTailDrainCompletes() {
        var releases = 0
        var resumes = 0
        val fixture =
            fixture(
                draft = TextFieldValue(""),
                releaseMicrophone = { releases += 1 },
                onAfterAudioCapture = { resumes += 1 },
            )
        fixture.platform.pendingCallerAudio = true
        fixture.platform.deferCallerAudioFinish = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))

        fixture.platform.listener.onResult("first")
        fixture.controller.stop()

        assertEquals(0, releases)
        assertEquals(0, resumes)
        assertEquals("", fixture.drafts.getValue(key()).text)

        checkNotNull(fixture.platform.callerAudioFinishCallback).invoke()

        assertEquals(1, releases)
        assertEquals(1, resumes)
        assertEquals("", fixture.drafts.getValue(key()).text)
        fixture.scheduler.runDelay(50L)
        assertEquals(2, fixture.platform.sessions.size)

        fixture.platform.pendingCallerAudio = false
        fixture.platform.listener.onResult("tail")

        assertEquals("first tail", fixture.drafts.getValue(key()).text)
        assertEquals(1, fixture.writes)
        assertEquals(1, releases)
        assertEquals(1, resumes)
    }

    /** A stop before the next provider's speech callback still drains its captured caller-audio chunk. */
    @Test
    fun stopBeforeSpeechCallbackDoesNotDiscardCallerAudioTail() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.platform.pendingCallerAudio = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onResult("first")
        fixture.scheduler.runDelay(500L)

        fixture.controller.stop()

        assertEquals(
            0,
            fixture.platform.sessions
                .last()
                .cancelCalls,
        )
        fixture.platform.pendingCallerAudio = false
        fixture.platform.listener.onResult("tail")
        assertEquals("first tail", fixture.drafts.getValue(key()).text)
    }

    /** A stuck capture close retains unresolved PCM within the bound and fences its late callback. */
    @Test
    fun stuckCallerAudioCloseTimesOutAndFencesItsLateCallback() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.platform.pendingCallerAudio = true
        fixture.platform.deferCallerAudioFinish = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onResult("first")

        fixture.controller.stop()
        fixture.scheduler.runThrough(90_000L)

        assertEquals("first", fixture.drafts.getValue(key()).text)
        assertEquals("first", (fixture.controller.state as ConversationDictationState.Failed).retainedTranscript)
        assertTrue(fixture.controller.hasDurableSession)
        val sessionsBeforeLateClose = fixture.platform.sessions.size
        checkNotNull(fixture.platform.callerAudioFinishCallback).invoke()
        assertEquals(sessionsBeforeLateClose, fixture.platform.sessions.size)
    }

    /** The total drain bound survives a ready callback, both during active capture and restart gaps. */
    @Test
    fun drainWatchdogSurvivesReplacementRecognizerReady() {
        listOf(false, true).forEach { stopInRestartGap ->
            var microphoneAcquisitions = 0
            val fixture =
                fixture(
                    draft = TextFieldValue(""),
                    tryAcquireMicrophone = {
                        microphoneAcquisitions += 1
                        true
                    },
                )
            fixture.platform.pendingCallerAudio = true
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.platform.listener.onReady()
            if (stopInRestartGap) fixture.platform.listener.onResult("first")
            fixture.controller.stop()
            if (!stopInRestartGap) fixture.platform.listener.onResult("first")
            fixture.scheduler.runDelay(50L)
            fixture.platform.listener.onReady()

            fixture.scheduler.runThrough(90_000L)

            assertEquals("first", fixture.drafts.getValue(key()).text)
            assertEquals("first", (fixture.controller.state as ConversationDictationState.Failed).retainedTranscript)
            assertTrue(fixture.controller.hasDurableSession)
            assertEquals(1, fixture.writes)
            assertEquals(1, microphoneAcquisitions)
        }
    }

    /** A one-hour capture remains admitted, while the 65-minute safety bound still fails closed. */
    @Test
    fun oneHourSessionRemainsActiveUntilTheSixtyFiveMinuteDeadline() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onReady()

        fixture.scheduler.runThrough(60L * 60L * 1_000L)

        assertTrue(fixture.controller.state is ConversationDictationState.Listening)
        fixture.scheduler.runThrough(5L * 60L * 1_000L)
        assertTrue(fixture.controller.state is ConversationDictationState.Processing)
        assertTrue(fixture.platform.session.stopped)
    }

    /** Each provider-owned capture releases its microphone lease during the processing gap. */
    @Test
    fun microphoneLeaseTracksProviderCaptureGenerationsAndTeardown() {
        var acquisitions = 0
        var releases = 0
        val fixture =
            fixture(
                draft = TextFieldValue(""),
                tryAcquireMicrophone = {
                    acquisitions += 1
                    true
                },
                releaseMicrophone = { releases += 1 },
            )
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))

        fixture.platform.listener.onResult("first")
        fixture.scheduler.advanceBy(500L)
        fixture.platform.listener.onResult("second")
        fixture.scheduler.advanceBy(500L)

        assertEquals(3, acquisitions)
        assertEquals(2, releases)
        assertEquals(3, fixture.platform.sessions.size)
        assertTrue(
            fixture.platform.sessions
                .take(2)
                .all { it.destroyed },
        )

        fixture.controller.cancel()
        fixture.controller.cancel()

        assertEquals(3, releases)
        assertEquals(
            1,
            fixture.platform.sessions
                .last()
                .cancelCalls,
        )
        assertEquals(
            1,
            fixture.platform.sessions
                .last()
                .destroyCalls,
        )
    }

    /** Verifies send-on-finish uses the captured origin revision, text, target, and immutable payload. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sendOnFinishUsesImmutableOriginPayloadAfterDurableAcceptance() =
        runTest {
            val sent = mutableListOf<Triple<String, String, String>>()
            val fixture =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        assertEquals(0L, request.expectedDraftRevision)
                        assertEquals("Draft", request.expectedDraftText)
                        sent += Triple(request.accountRef, request.groupIdHex, request.payload)
                        true
                    },
                )
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.controller.send()
            val listener = fixture.platform.listener
            listener.onResult("dictated")
            listener.onResult("duplicate")
            advanceUntilIdle()

            assertEquals(listOf(Triple(ACCOUNT, GROUP, "Draft dictated")), sent)
            assertEquals("", fixture.drafts.getValue(key()).text)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        }

    /**
     * The exact final draft goes through translation before one origin-fenced send. Translation keeps
     * its own provider deadline, so a result after the 20-second handoff bound is still sent.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sendOnFinishWaitsForOneTranslationOfTheCombinedDraft() =
        runTest {
            val reply = CompletableDeferred<String>()
            val translatedSources = mutableListOf<String>()
            val sent = mutableListOf<String>()
            val translation =
                ConversationDictationTranslation(
                    choice = ConversationDictationTranslationChoice("de"),
                    currentEpoch = { 0L },
                ) { source ->
                    translatedSources += source
                    reply.await()
                }
            val f =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        assertEquals("Draft", request.expectedDraftText)
                        request.beginDispatch().also { if (it) sent += request.payload }
                    },
                )
            f.startTranslatedDictation(translation)
            f.controller.send()
            f.platform.listener.onResult("dictated")
            runCurrent()
            assertEquals(listOf("Draft dictated"), translatedSources)
            assertTrue(sent.isEmpty())
            assertEquals("Draft", f.drafts.getValue(key()).text)

            advanceTimeBy(21_000L)
            runCurrent()
            assertTrue(sent.isEmpty())
            assertEquals("Draft", f.drafts.getValue(key()).text)

            reply.complete("Entwurf diktiert")
            advanceUntilIdle()
            assertEquals(listOf("Entwurf diktiert"), sent)
            assertEquals("", f.drafts.getValue(key()).text)
        }

    /** Failed or superseded translation keeps the source instead of bypassing translation. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sendOnFinishRetainsTheSourceAfterTranslationFailureOrOwnerChange() =
        runTest {
            for (ownerChanges in listOf(false, true)) {
                var ownerCurrent = true
                var dispatchCalls = 0
                val reply = CompletableDeferred<String?>()
                val f =
                    fixture(
                        draft = TextFieldValue("Draft", TextRange(5)),
                        targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                        targetValidationScope = this,
                        sendTranscriptIfOriginUnchanged = {
                            dispatchCalls += 1
                            false
                        },
                    )
                val translation =
                    ConversationDictationTranslation(
                        ConversationDictationTranslationChoice("de"),
                        currentEpoch = { 0L.takeIf { ownerCurrent } },
                    ) { reply.await() }
                f.startTranslatedDictation(translation)
                f.controller.send()
                f.platform.listener.onResult("dictated")
                runCurrent()
                ownerCurrent = !ownerChanges
                reply.complete(if (ownerChanges) "Entwurf diktiert" else null)
                advanceUntilIdle()

                assertEquals(0, dispatchCalls)
                assertEquals("Draft dictated", f.drafts.getValue(key()).text)
            }
        }

    /** An edit made while translation waits still supersedes the send's draft snapshot. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sendOnFinishRetainsAnEditMadeWhileTranslating() =
        runTest {
            val reply = CompletableDeferred<String>()
            val sent = mutableListOf<String>()
            val f =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        request.beginDispatch().also { if (it) sent += request.payload }
                    },
                )
            val translation =
                ConversationDictationTranslation(
                    choice = ConversationDictationTranslationChoice("de"),
                    currentEpoch = { 0L },
                    translate = { reply.await() },
                )
            f.startTranslatedDictation(translation)
            f.controller.send()
            f.platform.listener.onResult("dictated")
            runCurrent()
            f.edit(key(), TextFieldValue("Draft later"))
            reply.complete("Entwurf diktiert")
            advanceUntilIdle()

            assertTrue(sent.isEmpty())
            assertEquals("Draft dictated later", f.drafts.getValue(key()).text)
        }

    /** Retry uses the current composer choice and retains the source if that composer is gone. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun permissionRetryDoesNotDropTheOriginTranslationChoice() =
        runTest {
            for ((retryLanguage, composerMounted, expected) in listOf(
                Triple("de", true, "de: dictated"),
                Triple("fr", true, "fr: dictated"),
                Triple(null, true, "dictated"),
                Triple("de", false, null),
            )) {
                var language: String? = "de"
                val sent = mutableListOf<String>()
                val platform = FakePlatform(hasPermission = false)
                val f =
                    fixture(
                        draft = TextFieldValue(""),
                        platform = platform,
                        targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                        targetValidationScope = this,
                        sendTranscriptIfOriginUnchanged = { request ->
                            request.beginDispatch().also { if (it) sent += request.payload }
                        },
                    )
                f.controller.composerTranslationBinding =
                    ConversationDictationTranslationBinding(ConversationDictationKey.from(ACCOUNT, GROUP)) {
                        language?.let { code ->
                            ConversationDictationTranslation(ConversationDictationTranslationChoice(code), { 0L }) {
                                "$code: $it"
                            }
                        }
                    }
                f.controller.requestStart(
                    ACCOUNT,
                    GROUP,
                    TextFieldValue(""),
                    outgoingTranslation = ConversationDictationTranslationChoice("de"),
                )
                assertTrue(f.controller.beginPermissionRequest(f.controller.permissionRequestId))
                f.controller.onPermissionResult(granted = false)
                assertEquals(
                    ConversationDictationFailure.PermissionDenied,
                    (f.controller.state as ConversationDictationState.Failed).reason,
                )
                assertFalse(f.controller.foregroundMicrophoneRequired)

                language = retryLanguage
                if (!composerMounted) f.controller.composerTranslationBinding = null
                platform.hasPermission = true
                f.controller.retry()
                assertEquals(2, platform.captureSessionsStarted)
                assertTrue(platform.session.started)
                f.controller.send()
                platform.listener.onResult("dictated")
                advanceUntilIdle()

                assertEquals(listOfNotNull(expected), sent)
                assertEquals(if (expected == null) "dictated" else "", f.drafts.getValue(key()).text)
            }
        }

    private fun Fixture.startTranslatedDictation(translation: ConversationDictationTranslation) {
        controller.composerTranslationBinding =
            ConversationDictationTranslationBinding(ConversationDictationKey.from(ACCOUNT, GROUP)) { translation }
        controller.requestStart(ACCOUNT, GROUP, drafts.getValue(key()), outgoingTranslation = translation.choice)
    }

    /** Text pasted, typed, or removed while speaking is sent once together with the transcript. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sendOnFinishSendsComposerEditsMadeWhileSpeaking() =
        runTest {
            val cases =
                listOf(
                    Triple(TextFieldValue(""), TextFieldValue("Pasted text"), "Pasted text dictated"),
                    Triple(
                        TextFieldValue("Hi there", TextRange(2)),
                        TextFieldValue("Hi there, friend"),
                        "Hi dictated there, friend",
                    ),
                    Triple(TextFieldValue("Draft", TextRange(5)), TextFieldValue(""), "dictated"),
                )
            for ((captured, edited, expected) in cases) {
                val sent = mutableListOf<String>()
                val f =
                    fixture(
                        draft = captured,
                        targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                        targetValidationScope = this,
                        sendTranscriptIfOriginUnchanged = { request ->
                            assertEquals(1L, request.expectedDraftRevision)
                            assertEquals(edited.text, request.expectedDraftText)
                            request.beginDispatch().also { if (it) sent += request.payload }
                        },
                    )
                f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
                f.controller.send()
                f.edit(key(), edited)
                f.platform.listener.onResult("dictated")
                advanceUntilIdle()

                assertEquals(listOf(expected), sent)
                assertEquals("", f.drafts.getValue(key()).text)
                assertTrue(f.controller.state is ConversationDictationState.Idle)
            }
        }

    /** An edit landing after Send read the composer is never cleared or sent; both texts stay in the draft. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sendOnFinishKeepsAnEditThatRacesTheDispatch() =
        runTest {
            lateinit var f: Fixture
            var sendCalls = 0
            f =
                fixture(
                    draft = TextFieldValue(""),
                    targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        sendCalls++
                        f.edit(key(), TextFieldValue("Pasted text later"))
                        assertFalse(request.beginDispatch())
                        false
                    },
                )
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            f.controller.send()
            f.edit(key(), TextFieldValue("Pasted text"))
            f.platform.listener.onResult("dictated")
            advanceUntilIdle()

            assertEquals(1, sendCalls)
            // The racing edit stays whole; the transcript goes back where it was going to be sent.
            assertEquals("Pasted text dictated later", f.drafts.getValue(key()).text)
        }

    /** Uncertain delivery puts the edited composer and transcript back exactly as they were sent. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sendOnFinishRestoresEditedComposerWhenDeliveryStaysUnknown() =
        runTest {
            val f =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        assertTrue(request.beginDispatch())
                        false
                    },
                )
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            f.controller.send()
            f.edit(key(), TextFieldValue("New draft"))
            f.platform.listener.onResult("dictated")
            advanceUntilIdle()

            assertEquals("New draft dictated", f.drafts.getValue(key()).text)
            val failed = f.controller.state as ConversationDictationState.Failed
            assertEquals(ConversationDictationFailure.DeliveryUnknown, failed.reason)
        }

    /** The composer empties in the frame the dispatch is claimed, never beside its own pending row. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sendOnFinishEmptiesTheComposerWhenTheDispatchIsClaimed() =
        runTest {
            lateinit var drafts: MutableMap<Pair<String, String>, TextFieldValue>
            var draftAtDispatch: String? = null
            val fixture =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        assertTrue(request.beginDispatch())
                        draftAtDispatch = drafts.getValue(key()).text
                        true
                    },
                )
            drafts = fixture.drafts
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.controller.send()
            fixture.platform.listener.onResult("dictated")
            advanceUntilIdle()

            assertEquals("", draftAtDispatch)
            assertEquals("", fixture.drafts.getValue(key()).text)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        }

    /** Uncertain delivery restores available recognized text immediately and keeps the warning visible. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sendOnFinishRestoresTheRecognizedTextWhenDeliveryStaysUnknown() =
        runTest {
            val fixture =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        assertTrue(request.beginDispatch())
                        false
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
        }

    /** Explicit Paste wins over the stored automatic-send preference for this one session. */
    @Test
    fun pasteActionOverridesStoredSendPreference() {
        var sendCalls = 0
        val fixture =
            fixture(
                draft = TextFieldValue("Draft", TextRange(5)),
                sendTranscriptIfOriginUnchanged = {
                    sendCalls += 1
                    true
                },
            )

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.controller.paste()
        fixture.platform.listener.onResult("dictated")

        assertEquals("Draft dictated", fixture.drafts.getValue(key()).text)
        assertEquals(0, sendCalls)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
    }

    /** Once all PCM settles, the audio deadline cannot interrupt an independently bounded send. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun completedAudioReleasesItsDeadlineBeforeDelayedDispatch() =
        runTest {
            ShadowLog.clear()
            val accepted = CompletableDeferred<Boolean>()
            val payloads = mutableListOf<String>()
            val platform = FakePlatform().apply { pendingCallerAudio = true }
            val f =
                fixture(
                    draft = TextFieldValue(""),
                    platform = platform,
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        if (request.beginDispatch()) {
                            payloads += request.payload
                            accepted.await().also { if (it) request.onPendingShown() }
                        } else {
                            false
                        }
                    },
                )
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            platform.listener.onReady()
            f.controller.send()
            f.scheduler.advanceBy(89_000L)
            platform.pendingCallerAudio = false
            platform.listener.onResult("complete recording")
            runCurrent()
            assertEquals(listOf("complete recording"), payloads)
            assertTrue(f.controller.deliveryInProgress)
            f.scheduler.advanceBy(2_000L)
            assertTrue(f.controller.state is ConversationDictationState.Processing)
            val logs = ShadowLog.getLogsForTag("WNDictation").joinToString("\n") { it.msg }
            val drainTimeoutFired =
                logs.lineSequence().any { "event=watchdog_fired" in it && "phase=caller_audio_drain" in it }
            assertFalse(drainTimeoutFired)
            accepted.complete(true)
            advanceUntilIdle()
            assertEquals(listOf("complete recording"), payloads)
            assertTrue(f.controller.state is ConversationDictationState.Idle)
        }

    /** Send before Ready keeps startup bounded and acknowledges readiness without reopening capture. */
    @Test
    fun callerAudioSendBeforeReadyKeepsTheRightDeadline() {
        listOf(false, true).forEach { readyArrives ->
            val platform = FakePlatform().apply { pendingCallerAudio = true }
            val f = fixture(draft = TextFieldValue(""), platform = platform)
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            f.controller.send()
            f.scheduler.advanceBy(1_000L)
            if (readyArrives) platform.listener.onReady()
            f.scheduler.advanceBy(28_999L)
            assertFalse(f.controller.state is ConversationDictationState.Failed)
            f.scheduler.advanceBy(1L)
            if (readyArrives) {
                assertTrue(f.controller.state is ConversationDictationState.Processing)
                f.scheduler.advanceBy(20_000L)
                assertTrue(f.controller.state is ConversationDictationState.Processing)
                assertEquals(ConversationDictationDeliveryMode.SendOnFinish, f.controller.processingDeliveryMode)
                f.controller.cancel()
                platform.listener.onResult("late")
                assertEquals("", f.drafts.getValue(key()).text)
                assertTrue(f.controller.state is ConversationDictationState.Idle)
            } else {
                assertTrue(f.controller.state is ConversationDictationState.Failed)
                platform.listener.onReady()
                assertTrue(f.controller.state is ConversationDictationState.Failed)
            }
        }
    }

    /** A real hang retains the prefix and PCM one full limit after the last recognized chunk. */
    @Test
    fun callerAudioHangRetainsRecoveryAtTheDeadlineOfTheLastProgress() {
        val platform = FakePlatform().apply { pendingCallerAudio = true }
        val f = fixture(draft = TextFieldValue(""), platform = platform)
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        platform.listener.onReady()
        f.controller.send()
        f.scheduler.advanceBy(30_000L)
        platform.listener.onResult("prefix")
        f.scheduler.runDelay(50L)
        platform.listener.onReady()
        platform.listener.onEndOfSpeech()
        f.scheduler.advanceBy(89_949L)
        assertFalse(f.controller.state is ConversationDictationState.Failed)
        f.scheduler.advanceBy(1L)
        val failed = f.controller.state as ConversationDictationState.Failed
        assertEquals(ConversationDictationFailure.SendBlocked, failed.reason)
        assertEquals(ConversationDictationFailure.TimedOut, failed.cause)
        assertEquals("prefix", failed.retainedTranscript)
        assertEquals("prefix", f.drafts.getValue(key()).text)
        assertTrue(platform.pendingCallerAudio)
        f.controller.retry()
        f.scheduler.runDelay(500L)
        platform.listener.onReady()
        f.scheduler.advanceBy(20_000L)
        assertFalse(f.controller.state is ConversationDictationState.Failed)
        f.scheduler.advanceBy(70_000L)
        assertTrue(f.controller.state is ConversationDictationState.Failed)
    }

    /** Leaving a reply chat after tapping Send finishes draining every chunk and sends the full reply directly. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun detachedReplySendDrainsRemainingCallerAudioAndSendsFullTranscript() =
        runTest {
            var replyAvailable: Boolean? = true
            val sent = mutableListOf<ConversationDictationSendRequest>()
            val buffer = ConversationDictationAudioChunkBuffer(1L, chunkBytes = 8, maxBufferedBytes = 32)
            assertTrue(buffer.append(ByteArray(8) { 1 }, 8, hasSpeech = true))
            assertTrue(buffer.append(ByteArray(8) { 2 }, 8, hasSpeech = true))
            buffer.finish()
            val platform =
                FakePlatform(callerAudio = ConversationDictationCallerAudioRequirement.Supported).apply {
                    audioBuffer = buffer
                    pendingCallerAudio = true
                    sessionCallerAudioOwnedOverride = true
                }
            val f =
                fixture(
                    draft = TextFieldValue(""),
                    platform = platform,
                    targetReplyAvailable = { replyAvailable },
                    targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        request.beginDispatch().also { if (it) sent += request }
                    },
                )
            val replyId = "c3".repeat(32)
            assertTrue(f.controller.requestStart(ACCOUNT, GROUP, TextFieldValue(""), replyToMessageIdHex = replyId))
            platform.listener.onReady()
            f.controller.send()
            // User leaves the conversation while Chunk 1 is still decoding and Chunk 2 is still queued.
            replyAvailable = null

            platform.listener.onResult("first chunk")
            assertFalse(f.controller.state is ConversationDictationState.Failed)
            f.scheduler.runDelay(50L)
            platform.listener.onReady()
            platform.listener.onResult("second chunk")
            advanceUntilIdle()

            assertEquals(1, sent.size)
            assertEquals("first chunk second chunk", sent.single().payload)
            assertEquals(replyId, sent.single().replyToMessageIdHex)
            assertEquals("", f.drafts.getValue(key()).text)
            assertTrue(f.controller.state is ConversationDictationState.Idle)
            assertFalse(buffer.hasPending)
        }

    /** Leaving a chat with outgoing translation active still translates and sends through the detached translator. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun detachedOutgoingTranslationSendsTranslatedTranscriptAfterLeavingChat() =
        runTest {
            val sent = mutableListOf<String>()
            val f =
                fixture(
                    draft = TextFieldValue(""),
                    targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        request.beginDispatch().also { if (it) sent += request.payload }
                    },
                    detachedTranslation = { _, choice ->
                        ConversationDictationTranslation(choice, { 1L }) { source ->
                            "${choice.target}: $source"
                        }
                    },
                )
            val choice = ConversationDictationTranslationChoice("de")
            f.startTranslatedDictation(
                ConversationDictationTranslation(choice, { 0L }) { "mounted: $it" },
            )
            f.controller.send()
            // Composer unmounts when the user leaves the conversation.
            f.controller.composerTranslationBinding = null

            f.platform.listener.onResult("dictated")
            advanceUntilIdle()

            assertEquals(listOf("de: dictated"), sent)
            assertEquals("", f.drafts.getValue(key()).text)
            assertTrue(f.controller.state is ConversationDictationState.Idle)
        }

    /** Returning to the chat and changing or turning off translation while detached translation runs blocks Send. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun detachedOutgoingTranslationFailsClosedWhenRemountedComposerChangesChoice() =
        runTest {
            for (remountedLanguage in listOf("fr", null)) {
                val reply = CompletableDeferred<String>()
                val sent = mutableListOf<String>()
                val f =
                    fixture(
                        draft = TextFieldValue(""),
                        targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                        targetValidationScope = this,
                        sendTranscriptIfOriginUnchanged = { request ->
                            request.beginDispatch().also { if (it) sent += request.payload }
                        },
                        detachedTranslation = { _, choice ->
                            ConversationDictationTranslation(choice, { 1L }) { reply.await() }
                        },
                    )
                val choice = ConversationDictationTranslationChoice("de")
                f.startTranslatedDictation(ConversationDictationTranslation(choice, { 0L }) { "mounted: $it" })
                f.controller.send()
                f.controller.composerTranslationBinding = null
                f.platform.listener.onResult("dictated")
                runCurrent()

                f.controller.composerTranslationBinding =
                    ConversationDictationTranslationBinding(ConversationDictationKey.from(ACCOUNT, GROUP)) {
                        remountedLanguage?.let { code ->
                            ConversationDictationTranslation(ConversationDictationTranslationChoice(code), { 2L }) {
                                "$code: $it"
                            }
                        }
                    }
                reply.complete("de: dictated")
                advanceUntilIdle()

                assertTrue(sent.isEmpty())
                assertEquals("dictated", f.drafts.getValue(key()).text)
            }
        }

    /** Removing a reply while mounted latches the mismatch even if the user leaves the chat before Send settles. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun replyCancelledWhileMountedStillFailsClosedAfterDetaching() =
        runTest {
            var replyAvailable: Boolean? = true
            val sent = mutableListOf<ConversationDictationSendRequest>()
            val f =
                fixture(
                    draft = TextFieldValue(""),
                    targetReplyAvailable = { replyAvailable },
                    targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        request.beginDispatch().also { if (it) sent += request }
                    },
                )
            val replyId = "c3".repeat(32)
            assertTrue(f.controller.requestStart(ACCOUNT, GROUP, TextFieldValue(""), replyToMessageIdHex = replyId))
            f.controller.send()
            // User cancelled the reply preview before leaving the chat.
            f.controller.noteMountedOriginDetaching(ACCOUNT, GROUP, replyToMessageIdHex = null, editingMessageId = null)
            replyAvailable = null

            f.platform.listener.onResult("must not send as reply")
            advanceUntilIdle()

            assertTrue(sent.isEmpty())
            assertEquals("must not send as reply", f.drafts.getValue(key()).text)
        }

    /** Remounting with a changed/disabled translation and leaving again keeps the invalidation latched. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun detachedOutgoingTranslationRemountInvalidateThenSecondUnmountFailsClosed() =
        runTest {
            val reply = CompletableDeferred<String>()
            val sent = mutableListOf<String>()
            val f =
                fixture(
                    draft = TextFieldValue(""),
                    targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        request.beginDispatch().also { if (it) sent += request.payload }
                    },
                    detachedTranslation = { _, choice ->
                        ConversationDictationTranslation(choice, { 1L }) { reply.await() }
                    },
                )
            val choice = ConversationDictationTranslationChoice("de")
            f.startTranslatedDictation(ConversationDictationTranslation(choice, { 0L }) { "mounted: $it" })
            f.controller.send()
            f.controller.composerTranslationBinding = null
            f.platform.listener.onResult("dictated")
            runCurrent()

            // User remounts the chat (translate disabled), then leaves a second time before translation returns.
            f.controller.composerTranslationBinding =
                ConversationDictationTranslationBinding(ConversationDictationKey.from(ACCOUNT, GROUP)) { null }
            f.controller.composerTranslationBinding = null
            reply.complete("de: dictated")
            advanceUntilIdle()

            assertTrue(sent.isEmpty())
            assertEquals("dictated", f.drafts.getValue(key()).text)
        }

    /** Leaving the chat while a mounted translation is running still sends once detached validation succeeds. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun leavingDuringMountedOutgoingTranslationFallsBackToDetachedValidation() =
        runTest {
            val reply = CompletableDeferred<String>()
            val sent = mutableListOf<String>()
            val f =
                fixture(
                    draft = TextFieldValue(""),
                    targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        request.beginDispatch().also { if (it) sent += request.payload }
                    },
                    detachedTranslation = { _, choice ->
                        ConversationDictationTranslation(choice, { 1L }) { error("already translated") }
                    },
                )
            val choice = ConversationDictationTranslationChoice("de")
            f.startTranslatedDictation(ConversationDictationTranslation(choice, { 0L }) { reply.await() })
            f.controller.send()
            f.platform.listener.onResult("dictated")
            runCurrent()

            // User leaves the chat cleanly while mounted translation is still in flight.
            f.controller.composerTranslationBinding = null
            reply.complete("de: dictated")
            advanceUntilIdle()

            assertEquals(listOf("de: dictated"), sent)
            assertEquals("", f.drafts.getValue(key()).text)
            assertTrue(f.controller.state is ConversationDictationState.Idle)
        }

    /** Removing a reply preview during an in-flight translation still latches invalidation on detach. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun replyCancelledDuringInFlightTranslationStillFailsClosedAfterDetaching() =
        runTest {
            var replyAvailable: Boolean? = true
            val translated = CompletableDeferred<String>()
            val sent = mutableListOf<ConversationDictationSendRequest>()
            val f =
                fixture(
                    draft = TextFieldValue(""),
                    targetReplyAvailable = { replyAvailable },
                    targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        request.beginDispatch().also { if (it) sent += request }
                    },
                    detachedTranslation = { _, choice ->
                        ConversationDictationTranslation(choice, { 1L }) { error("already translated") }
                    },
                )
            val replyId = "d4".repeat(32)
            val choice = ConversationDictationTranslationChoice("de")
            f.controller.composerTranslationBinding =
                ConversationDictationTranslationBinding(ConversationDictationKey.from(ACCOUNT, GROUP)) {
                    ConversationDictationTranslation(choice, { 0L }) { translated.await() }
                }
            assertTrue(
                f.controller.requestStart(
                    ACCOUNT,
                    GROUP,
                    TextFieldValue(""),
                    replyToMessageIdHex = replyId,
                    outgoingTranslation = choice,
                ),
            )
            f.controller.send()
            f.platform.listener.onResult("dictated")
            runCurrent()

            // Translation is suspended before beginDispatch; user removes the reply preview and leaves the chat.
            assertFalse(f.controller.deliveryInProgress)
            f.controller.noteMountedOriginDetaching(ACCOUNT, GROUP, replyToMessageIdHex = null, editingMessageId = null)
            replyAvailable = null
            f.controller.composerTranslationBinding = null
            translated.complete("de: dictated")
            advanceUntilIdle()

            assertTrue(sent.isEmpty())
            assertEquals("dictated", f.drafts.getValue(key()).text)
        }

    /** Real composer disposal during translation sends once; explicit close or target switch fails closed. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun realComposerTranslationDisposalSendsOnceAndExplicitInvalidationFailsClosed() =
        runTest {
            for (action in listOf("dispose", "explicit_close", "switch_target")) {
                val reply = CompletableDeferred<String>()
                val sent = mutableListOf<String>()
                val f =
                    fixture(
                        draft = TextFieldValue(""),
                        targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                        targetValidationScope = this,
                        sendTranscriptIfOriginUnchanged = { request ->
                            request.beginDispatch().also { if (it) sent += request.payload }
                        },
                        detachedTranslation = { _, choice ->
                            ConversationDictationTranslation(choice, { 1L }) { error("already translated") }
                        },
                    )
                val composerState = testComposerTranslationState(this, reply, f.controller)
                f.controller.composerTranslationBinding =
                    ConversationDictationTranslationBinding(ConversationDictationKey.from(ACCOUNT, GROUP)) {
                        composerState.dictationTranslation { true }
                    }
                val choice = checkNotNull(composerState.dictationTranslation { true }).choice
                assertTrue(f.controller.requestStart(ACCOUNT, GROUP, TextFieldValue(""), outgoingTranslation = choice))
                f.controller.send()
                f.platform.listener.onResult("dictated")
                runCurrent()

                when (action) {
                    "dispose" -> composerState.close(userInitiated = false)
                    "explicit_close" -> composerState.close(userInitiated = true)
                    "switch_target" -> composerState.selectTarget("fr")
                }
                f.controller.composerTranslationBinding = null
                reply.complete("de: dictated")
                advanceUntilIdle()

                if (action == "dispose") {
                    assertEquals(listOf("de: dictated"), sent)
                    assertEquals("", f.drafts.getValue(key()).text)
                    assertTrue(f.controller.state is ConversationDictationState.Idle)
                } else {
                    assertTrue(sent.isEmpty())
                    assertEquals("dictated", f.drafts.getValue(key()).text)
                }
            }
        }

    private fun testComposerTranslationState(
        scope: CoroutineScope,
        reply: CompletableDeferred<String>,
        controller: ConversationDictationController,
    ): ComposerTranslationState {
        val engine =
            object : TranslationEngine {
                override val identity = TranslationEngineIdentity("dev.test.translator", "sig", 1L)
                override val trust = TranslationTrust.LOCAL

                override suspend fun translate(
                    text: String,
                    source: String,
                    target: String,
                ): String = reply.await()
            }
        return ComposerTranslationState(
            scope = scope,
            engine = { engine },
            ownerCurrent = { true },
            initialTarget = "de",
            onChoiceInvalidated = { controller.noteOriginTranslationChoiceInvalidated(ACCOUNT, GROUP) },
        ).apply {
            toggle()
            assertTrue(active)
        }
    }

    /** A latched reply invalidation on a departing session never blocks starting dictation in another chat. */
    @Test
    fun latchedReplyInvalidationDoesNotBlockNewSessionInAnotherChat() {
        val f = fixture(draft = TextFieldValue(""), targetReplyAvailable = { true })
        val replyId = "e5".repeat(32)
        assertTrue(f.controller.requestStart(ACCOUNT, GROUP, TextFieldValue(""), replyToMessageIdHex = replyId))
        f.controller.noteMountedOriginDetaching(ACCOUNT, GROUP, replyToMessageIdHex = null, editingMessageId = null)

        val otherGroup = "other-group"
        f.edit(ACCOUNT to otherGroup, TextFieldValue(""))
        assertTrue(f.controller.requestStart(ACCOUNT, otherGroup, TextFieldValue("")))
        val started = f.controller.state as ConversationDictationState.Starting
        assertEquals(otherGroup, started.target.groupIdHex)
    }

    /** Bumping the detached runtime epoch while mounted translation runs fails closed after unmounting. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun leavingDuringMountedTranslationFailsClosedWhenDetachedEpochChanges() =
        runTest {
            val reply = CompletableDeferred<String>()
            val sent = mutableListOf<String>()
            var runtimeEpoch = 1L
            val f =
                fixture(
                    draft = TextFieldValue(""),
                    targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        request.beginDispatch().also { if (it) sent += request.payload }
                    },
                    detachedTranslation = { _, choice ->
                        val captured = runtimeEpoch
                        ConversationDictationTranslation(
                            choice = choice,
                            currentEpoch = { captured.takeIf { runtimeEpoch == captured } },
                        ) { error("already translated") }
                    },
                )
            val choice = ConversationDictationTranslationChoice("de")
            f.startTranslatedDictation(ConversationDictationTranslation(choice, { 0L }) { reply.await() })
            f.controller.send()
            f.platform.listener.onResult("dictated")
            runCurrent()

            // Composer unmounts cleanly AND runtimeGeneration advances before translation finishes.
            f.controller.composerTranslationBinding = null
            runtimeEpoch += 1L
            reply.complete("de: dictated")
            advanceUntilIdle()

            assertTrue(sent.isEmpty())
            assertEquals("dictated", f.drafts.getValue(key()).text)
        }
}
