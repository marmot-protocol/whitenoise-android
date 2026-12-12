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
        val f = fixture()
        f.startPendingSegment("first")
        f.controller.paste()

        f.onError(ConversationDictationFailure.NoSpeech)
        f.scheduler.runDelay(50L)
        f.platform.session.callerAudioHasSpeech = false
        f.onResult(null)
        f.scheduler.runDelay(50L)

        repeat(2) {
            f.onError(ConversationDictationFailure.NoSpeech)
            assertTrue(f.isStarting)
            f.scheduler.runDelay(50L)
        }
        f.onError(ConversationDictationFailure.NoSpeech)

        assertTrue(f.controller.hasDurableSession)
        f.assertFailed(retained = "first", expectedText = "first")
    }

    /** Confirmed silence-only tail audio is consumed once instead of retrying until the drain timeout. */
    @Test
    fun stopAcknowledgesBlankSilenceOnlyTailAndFinalizesAccumulatedSpeech() {
        verifySilentTailFinalizes(usePaste = false, emitNoSpeech = false)
    }

    /** Even fully fed silence cannot bypass exact-chunk ownership when acknowledgement fails. */
    @Test
    fun unacknowledgedSilentTailIsRetainedForEitherEmptyProviderOutcome() {
        listOf(false, true).forEach { noSpeech ->
            val f = fixture()
            f.startPending()
            f.controller.paste()
            val session = f.platform.session
            session.callerAudioHasSpeech = false
            session.callerAudioAcknowledgmentAvailable = false
            if (noSpeech) f.onError(ConversationDictationFailure.NoSpeech) else f.onResult(null)
            assertEquals(0, session.acknowledgedCallerAudio)
            assertEquals(1, session.retriedCallerAudio)
            assertTrue(f.isStarting)
            assertTrue(f.controller.hasDurableSession)
            assertEquals("", f.text)
        }
    }

    /** A normal no-match for a fully supplied silent tail completes the already recognized text. */
    @Test
    fun pasteAcknowledgesNoSpeechSilentTailWithoutReopeningProvider() {
        verifySilentTailFinalizes(usePaste = true, emitNoSpeech = true)
    }

    private fun verifySilentTailFinalizes(
        usePaste: Boolean,
        emitNoSpeech: Boolean,
    ) {
        val f = fixture()
        f.startPendingSegment("first")
        if (usePaste) f.controller.paste() else f.controller.stop()
        val silentTail = f.platform.session
        silentTail.callerAudioHasSpeech = false
        f.platform.pendingCallerAudio = false
        if (emitNoSpeech) f.onError(ConversationDictationFailure.NoSpeech) else f.onResult(null)
        assertEquals(1, silentTail.acknowledgedCallerAudio)
        assertEquals(0, silentTail.retriedCallerAudio)
        f.assertIdle("first")
    }

    /** Even the first final-drain request lets Android finish the preceding recognizer teardown. */
    @Test
    fun finalDrainWaitsForRecognizerTeardownBeforeCreatingNextGeneration() {
        val f = fixture()
        f.startPending()
        f.controller.paste()
        f.onResult("first")

        assertEquals(1, f.platform.sessions.size)
        f.scheduler.advanceBy(49L)
        assertEquals(1, f.platform.sessions.size)
        f.scheduler.advanceBy(1L)
        assertEquals(2, f.platform.sessions.size)
    }

    /** An early no-match is not permission to acknowledge silence the provider never received fully. */
    @Test
    fun noSpeechRetainsSilentChunkAfterIncompleteFeed() {
        val f = fixture()
        f.startPending()
        f.controller.paste()
        val incomplete = f.platform.session
        incomplete.callerAudioHasSpeech = false
        incomplete.callerAudioFeedComplete = false
        f.onError(ConversationDictationFailure.NoSpeech)
        assertEquals(0, incomplete.acknowledgedCallerAudio)
        assertEquals(1, incomplete.retriedCallerAudio)
        assertEquals(1, f.platform.sessions.size)
        f.scheduler.advanceBy(49L)
        assertEquals(1, f.platform.sessions.size)
        f.scheduler.advanceBy(1L)
        assertEquals(2, f.platform.sessions.size)
    }

    /** The logged 300 ms tail may be quiet speech; retry pacing must preserve it on disconnect. */
    @Test
    fun noSpeechThenDisconnectRetriesRetainedTailWithPacing() {
        val f = fixture()
        f.startPending()
        f.controller.paste()
        f.onResult("recognized body")
        f.scheduler.runDelay(50L)
        f.onError(ConversationDictationFailure.NoSpeech)
        assertEquals(2, f.platform.sessions.size)
        f.scheduler.runDelay(50L)
        f.onError(ConversationDictationFailure.ProviderDisconnected)
        assertEquals(3, f.platform.sessions.size)
        f.scheduler.runDelay(500L)
        f.finishPending("quiet last words")
        f.assertIdle("recognized body quiet last words")
    }

    /** Cancelling a delayed final drain prevents a stale callback or timer from starting capture. */
    @Test
    fun cancelFencesDelayedFinalDrainAndItsLateResult() {
        val f = fixture(draft = TextFieldValue("Keep"))
        f.startPending()
        f.controller.paste()
        val oldListener = f.platform.listener
        oldListener.onResult("recognized body")
        f.controller.cancel()
        oldListener.onResult("late duplicate")
        f.scheduler.advanceBy(1_000L)
        assertEquals(1, f.platform.sessions.size)
        f.assertIdle("Keep")
    }

    /** Timeouts retain unrecognized audio and a manual retry receives its own finite drain deadline. */
    @Test
    fun processingTimeoutRetainsTailAndExplicitRetryIsBounded() {
        val f = fixture()
        f.startPendingSegment("body")
        f.controller.paste()
        f.scheduler.advanceBy(90_000L)
        f.assertFailed(retained = "body", expectedText = "body")
        assertTrue(f.controller.hasDurableSession)
        f.controller.retry()
        f.scheduler.runDelay(500L)
        f.platform.listener.onReady()
        f.scheduler.advanceBy(90_000L)
        assertTrue(f.isFailed)
        assertEquals("body", f.text)
        assertTrue(f.controller.hasDurableSession)
    }

    /** A send request with only confirmed silence fails visibly and never dispatches an empty message. */
    @Test
    fun sendAcknowledgesBlankSilenceOnlyAudioAndFailsNoSpeechWithoutDispatching() {
        var sendCalls = 0
        val f = fixture(sendTranscriptIfOriginUnchanged = countSend { sendCalls += 1 })
        f.startPending()

        f.controller.send()
        val silentSession = f.platform.session
        silentSession.callerAudioHasSpeech = false
        f.platform.pendingCallerAudio = false
        f.onResult(null)

        assertEquals(1, silentSession.acknowledgedCallerAudio)
        assertEquals(0, silentSession.retriedCallerAudio)
        assertEquals(0, sendCalls)
        f.assertFailed(reason = ConversationDictationFailure.NoSpeech)
    }

    /** A transient final-chunk failure retries retained PCM instead of delivering earlier text alone. */
    @Test
    fun stopRetriesDisconnectedCallerAudioChunkWithoutFinalizingPartialText() {
        val f = fixture()
        f.startPendingSegment("first")

        f.controller.stop()
        val failedSession = f.platform.session
        f.onError(ConversationDictationFailure.ProviderDisconnected)

        assertEquals(1, failedSession.retriedCallerAudio)
        assertTrue(f.isStarting)
        assertEquals("", f.text)

        f.scheduler.runDelay(500L)
        f.finishPending("recovered tail")
        assertEquals("first recovered tail", f.text)
    }

    /** Captured tail audio survives a stop request that lands between provider generations. */
    @Test
    fun stopDuringRestartGapSealsAndDrainsCallerAudioTail() {
        val f = fixture()
        f.startPending()
        f.onResult("first")
        f.controller.stop()

        assertEquals(1, f.platform.sessions.size)
        f.scheduler.runDelay(50L)
        assertEquals(2, f.platform.sessions.size)
        f.finishPending("tail")
        assertEquals("first tail", f.text)
    }

    /** Capture closure releases playback and the logical lease before sealed tail transcription finishes. */
    @Test
    fun restartGapCaptureCloseRestoresPlaybackBeforeTailDrainCompletes() {
        var releases = 0
        var resumes = 0
        val f = fixture(releaseMicrophone = { releases += 1 }, onAfterAudioCapture = { resumes += 1 })
        f.platform.deferCallerAudioFinish = true
        f.startPending()

        f.onResult("first")
        f.controller.stop()
        assertEquals(0, releases)
        assertEquals(0, resumes)
        assertEquals("", f.text)

        checkNotNull(f.platform.callerAudioFinishCallback).invoke()
        assertEquals(1, releases)
        assertEquals(1, resumes)
        assertEquals("", f.text)
        f.scheduler.runDelay(50L)
        assertEquals(2, f.platform.sessions.size)

        f.finishPending("tail")
        assertEquals("first tail", f.text)
        assertEquals(1, f.writes)
        assertEquals(1, releases)
        assertEquals(1, resumes)
    }

    /** A stop before the next provider's speech callback still drains its captured caller-audio chunk. */
    @Test
    fun stopBeforeSpeechCallbackDoesNotDiscardCallerAudioTail() {
        val f = fixture()
        f.startPendingSegment("first")
        f.controller.stop()
        assertEquals(
            0,
            f.platform.sessions
                .last()
                .cancelCalls,
        )
        f.finishPending("tail")
        assertEquals("first tail", f.text)
    }

    /** A stuck capture close retains unresolved PCM within the bound and fences its late callback. */
    @Test
    fun stuckCallerAudioCloseTimesOutAndFencesItsLateCallback() {
        val f = fixture()
        f.platform.deferCallerAudioFinish = true
        f.startPending()
        f.onResult("first")

        f.controller.stop()
        f.scheduler.runThrough(90_000L)

        f.assertFailed(retained = "first", expectedText = "first")
        assertTrue(f.controller.hasDurableSession)
        val sessionsBeforeLateClose = f.platform.sessions.size
        checkNotNull(f.platform.callerAudioFinishCallback).invoke()
        assertEquals(sessionsBeforeLateClose, f.platform.sessions.size)
    }

    /** The total drain bound survives a ready callback, both during active capture and restart gaps. */
    @Test
    fun drainWatchdogSurvivesReplacementRecognizerReady() {
        listOf(false, true).forEach { stopInRestartGap ->
            var microphoneAcquisitions = 0
            val f =
                fixture(
                    tryAcquireMicrophone = {
                        microphoneAcquisitions += 1
                        true
                    },
                )
            f.startPending()
            f.platform.listener.onReady()
            if (stopInRestartGap) f.onResult("first")
            f.controller.stop()
            if (!stopInRestartGap) f.onResult("first")
            f.scheduler.runDelay(50L)
            f.platform.listener.onReady()
            f.scheduler.runThrough(90_000L)

            f.assertFailed(retained = "first", expectedText = "first")
            assertTrue(f.controller.hasDurableSession)
            assertEquals(1, f.writes)
            assertEquals(1, microphoneAcquisitions)
        }
    }

    /** A one-hour capture remains admitted, while the 65-minute safety bound still fails closed. */
    @Test
    fun oneHourSessionRemainsActiveUntilTheSixtyFiveMinuteDeadline() {
        val f = fixture()
        f.start()
        f.platform.listener.onReady()

        f.scheduler.runThrough(60L * 60L * 1_000L)
        assertTrue(f.isListening)
        f.scheduler.runThrough(5L * 60L * 1_000L)
        assertTrue(f.isProcessing)
        assertTrue(f.platform.session.stopped)
    }

    /** Each provider-owned capture releases its microphone lease during the processing gap. */
    @Test
    fun microphoneLeaseTracksProviderCaptureGenerationsAndTeardown() {
        var acquisitions = 0
        var releases = 0
        val f =
            fixture(
                tryAcquireMicrophone = {
                    acquisitions += 1
                    true
                },
                releaseMicrophone = { releases += 1 },
            )
        f.startSegment("first")
        f.onResult("second")
        f.scheduler.advanceBy(500L)

        assertEquals(3, acquisitions)
        assertEquals(2, releases)
        assertEquals(3, f.platform.sessions.size)
        assertTrue(
            f.platform.sessions
                .take(2)
                .all { it.destroyed },
        )

        f.controller.cancel()
        f.controller.cancel()
        assertEquals(3, releases)
        assertEquals(
            1,
            f.platform.sessions
                .last()
                .cancelCalls,
        )
        assertEquals(
            1,
            f.platform.sessions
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
            val f =
                sendFixture(this, targetValidator = AVAILABLE_TARGET) { request ->
                    assertEquals(0L, request.expectedDraftRevision)
                    assertEquals("Draft", request.expectedDraftText)
                    sent += Triple(request.accountRef, request.groupIdHex, request.payload)
                    true
                }
            f.start()
            f.controller.send()
            val listener = f.platform.listener
            listener.onResult("dictated")
            listener.onResult("duplicate")
            advanceUntilIdle()

            assertEquals(listOf(Triple(ACCOUNT, GROUP, "Draft dictated")), sent)
            f.assertIdle("")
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
            val f =
                sendFixture(this, targetValidator = AVAILABLE_TARGET) { request ->
                    assertEquals("Draft", request.expectedDraftText)
                    request.beginDispatch().also { if (it) sent += request.payload }
                }
            f.startTranslatedDictation(
                translation("de") { source ->
                    translatedSources += source
                    reply.await()
                },
            )
            f.controller.send()
            f.onResult("dictated")
            runCurrent()
            assertEquals(listOf("Draft dictated"), translatedSources)
            assertTrue(sent.isEmpty())
            assertEquals("Draft", f.text)

            advanceTimeBy(21_000L)
            runCurrent()
            assertTrue(sent.isEmpty())
            assertEquals("Draft", f.text)

            reply.complete("Entwurf diktiert")
            advanceUntilIdle()
            assertEquals(listOf("Entwurf diktiert"), sent)
            assertEquals("", f.text)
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
                    sendFixture(
                        this,
                        targetValidator = AVAILABLE_TARGET,
                        send = countSend(accept = false) { dispatchCalls += 1 },
                    )
                f.startTranslatedDictation(translation("de", epoch = { 0L.takeIf { ownerCurrent } }) { reply.await() })
                f.controller.send()
                f.onResult("dictated")
                runCurrent()
                ownerCurrent = !ownerChanges
                reply.complete(if (ownerChanges) "Entwurf diktiert" else null)
                advanceUntilIdle()

                assertEquals(0, dispatchCalls)
                assertEquals("Draft dictated", f.text)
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
                sendFixture(
                    this,
                    targetValidator = AVAILABLE_TARGET,
                    send = recordPayloads(sent, claimDispatch = true),
                )
            f.startTranslatedDictation(translation("de") { reply.await() })
            f.controller.send()
            f.onResult("dictated")
            runCurrent()
            f.editDraft("Draft later")
            reply.complete("Entwurf diktiert")
            advanceUntilIdle()

            assertTrue(sent.isEmpty())
            assertEquals("Draft dictated later", f.text)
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
                    sendFixture(
                        this,
                        draft = TextFieldValue(""),
                        platform = platform,
                        targetValidator = AVAILABLE_TARGET,
                        send = recordPayloads(sent, claimDispatch = true),
                    )
                f.bindTranslation { language?.let { code -> translation(code) { "$code: $it" } } }
                f.controller.requestStart(
                    ACCOUNT,
                    GROUP,
                    TextFieldValue(""),
                    outgoingTranslation = ConversationDictationTranslationChoice("de"),
                )
                assertTrue(f.controller.beginPermissionRequest(f.controller.permissionRequestId))
                f.controller.onPermissionResult(granted = false)
                f.assertFailed(reason = ConversationDictationFailure.PermissionDenied)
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
                assertEquals(if (expected == null) "dictated" else "", f.text)
            }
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
                    Triple(draftOf("Draft", atEnd = true), TextFieldValue(""), "dictated"),
                )
            for ((captured, edited, expected) in cases) {
                val sent = mutableListOf<String>()
                val f =
                    sendFixture(this, draft = captured, targetValidator = AVAILABLE_TARGET) { request ->
                        assertEquals(1L, request.expectedDraftRevision)
                        assertEquals(edited.text, request.expectedDraftText)
                        request.beginDispatch().also { if (it) sent += request.payload }
                    }
                f.start()
                f.controller.send()
                f.edit(key(), edited)
                f.onResult("dictated")
                advanceUntilIdle()

                assertEquals(listOf(expected), sent)
                f.assertIdle("")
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
                sendFixture(this, draft = TextFieldValue(""), targetValidator = AVAILABLE_TARGET) { request ->
                    sendCalls++
                    f.editDraft("Pasted text later")
                    assertFalse(request.beginDispatch())
                    false
                }
            f.start()
            f.controller.send()
            f.editDraft("Pasted text")
            f.onResult("dictated")
            advanceUntilIdle()

            assertEquals(1, sendCalls)
            assertEquals("Pasted text dictated later", f.text)
        }

    /** Uncertain delivery puts the edited composer and transcript back exactly as they were sent. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sendOnFinishRestoresEditedComposerWhenDeliveryStaysUnknown() =
        runTest {
            val f = sendFixture(this, targetValidator = AVAILABLE_TARGET, send = dispatchUnknownSend())
            f.start()
            f.controller.send()
            f.editDraft("New draft")
            f.onResult("dictated")
            advanceUntilIdle()

            f.assertFailed(reason = ConversationDictationFailure.DeliveryUnknown, expectedText = "New draft dictated")
        }

    /** The composer empties in the frame the dispatch is claimed, never beside its own pending row. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sendOnFinishEmptiesTheComposerWhenTheDispatchIsClaimed() =
        runTest {
            lateinit var drafts: MutableMap<Pair<String, String>, TextFieldValue>
            var draftAtDispatch: String? = null
            val f =
                sendFixture(this, targetValidator = AVAILABLE_TARGET) { request ->
                    assertTrue(request.beginDispatch())
                    draftAtDispatch = drafts.getValue(key()).text
                    true
                }
            drafts = f.drafts
            f.sendAndResult("dictated")
            advanceUntilIdle()

            assertEquals("", draftAtDispatch)
            f.assertIdle("")
        }

    /** Uncertain delivery restores available recognized text immediately and keeps the warning visible. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sendOnFinishRestoresTheRecognizedTextWhenDeliveryStaysUnknown() =
        runTest {
            val f = sendFixture(this, targetValidator = AVAILABLE_TARGET, send = dispatchUnknownSend())
            f.sendAndResult("dictated")
            advanceUntilIdle()

            f.assertFailed(
                reason = ConversationDictationFailure.DeliveryUnknown,
                retained = "dictated",
                expectedText = "Draft dictated",
            )
        }

    /** Explicit Paste wins over the stored automatic-send preference for this one session. */
    @Test
    fun pasteActionOverridesStoredSendPreference() {
        var sendCalls = 0
        val f =
            fixture(
                draft = draftOf("Draft", atEnd = true),
                sendTranscriptIfOriginUnchanged = countSend { sendCalls += 1 },
            )
        f.pasteAndResult("dictated")
        assertEquals(0, sendCalls)
        f.assertIdle("Draft dictated")
    }

    /** Once all PCM settles, the audio deadline cannot interrupt an independently bounded send. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun completedAudioReleasesItsDeadlineBeforeDelayedDispatch() =
        runTest {
            ShadowLog.clear()
            val accepted = CompletableDeferred<Boolean>()
            val payloads = mutableListOf<String>()
            val platform = callerAudioPlatform()
            val f =
                sendFixture(this, draft = TextFieldValue(""), platform = platform) { request ->
                    if (request.beginDispatch()) {
                        payloads += request.payload
                        accepted.await().also { if (it) request.onPendingShown() }
                    } else {
                        false
                    }
                }
            f.start()
            platform.listener.onReady()
            f.controller.send()
            f.scheduler.advanceBy(89_000L)
            f.finishPending("complete recording")
            runCurrent()
            assertEquals(listOf("complete recording"), payloads)
            assertTrue(f.controller.deliveryInProgress)
            f.scheduler.advanceBy(2_000L)
            assertTrue(f.isProcessing)
            val logs = ShadowLog.getLogsForTag("WNDictation").joinToString("\n") { it.msg }
            assertFalse(logs.lineSequence().any { "event=watchdog_fired" in it && "phase=caller_audio_drain" in it })
            accepted.complete(true)
            advanceUntilIdle()
            assertEquals(listOf("complete recording"), payloads)
            assertTrue(f.isIdle)
        }

    /** Send before Ready keeps startup bounded and acknowledges readiness without reopening capture. */
    @Test
    fun callerAudioSendBeforeReadyKeepsTheRightDeadline() {
        listOf(false, true).forEach { readyArrives ->
            val platform = callerAudioPlatform()
            val f = fixture(platform = platform)
            f.start()
            f.controller.send()
            f.scheduler.advanceBy(1_000L)
            if (readyArrives) platform.listener.onReady()
            f.scheduler.advanceBy(9_000L)
            if (readyArrives) {
                assertTrue(f.isProcessing)
                f.scheduler.advanceBy(20_000L)
                assertTrue(f.isProcessing)
                assertEquals(ConversationDictationDeliveryMode.SendOnFinish, f.controller.processingDeliveryMode)
                f.controller.cancel()
                platform.listener.onResult("late")
                f.assertIdle("")
            } else {
                assertTrue(f.isFailed)
                platform.listener.onReady()
                assertTrue(f.isFailed)
            }
        }
    }

    /** A real hang retains the prefix and PCM at the original total drain deadline. */
    @Test
    fun callerAudioHangRetainsRecoveryAtOneTotalDeadline() {
        val platform = callerAudioPlatform()
        val f = fixture(platform = platform)
        f.start()
        platform.listener.onReady()
        f.controller.send()
        f.scheduler.advanceBy(30_000L)
        platform.listener.onResult("prefix")
        f.scheduler.runDelay(50L)
        platform.listener.onReady()
        platform.listener.onEndOfSpeech()
        f.scheduler.advanceBy(59_949L)
        assertFalse(f.isFailed)
        f.scheduler.advanceBy(1L)
        f.assertFailed(
            reason = ConversationDictationFailure.SendBlocked,
            cause = ConversationDictationFailure.TimedOut,
            retained = "prefix",
            expectedText = "prefix",
        )
        assertTrue(platform.pendingCallerAudio)
        f.controller.retry()
        f.scheduler.runDelay(500L)
        platform.listener.onReady()
        f.scheduler.advanceBy(20_000L)
        assertFalse(f.isFailed)
        f.scheduler.advanceBy(70_000L)
        assertTrue(f.isFailed)
    }

    /** Leaving a reply chat after tapping Send finishes draining every chunk and sends the full reply directly. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun detachedReplySendDrainsRemainingCallerAudioAndSendsFullTranscript() =
        runTest {
            var replyAvailable: Boolean? = true
            val sent = mutableListOf<ConversationDictationSendRequest>()
            val platform =
                FakePlatform(callerAudio = ConversationDictationCallerAudioRequirement.Supported).apply {
                    sessionCallerAudioOwnedOverride = true
                }
            val f =
                fixture(
                    platform = platform,
                    targetReplyAvailable = { replyAvailable },
                    targetValidator = AVAILABLE_TARGET,
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { req -> req.beginDispatch().also { if (it) sent += req } },
                )
            val buffer =
                f.attachRealBuffer(
                    ByteArray(8) { 1 },
                    ByteArray(8) { 2 },
                    maxBufferedBytes = 32,
                    realSettlements = false,
                )
            val replyId = "c3".repeat(32)
            assertTrue(f.startReply(replyId))
            platform.listener.onReady()
            f.controller.send()
            replyAvailable = null

            platform.listener.onResult("first chunk")
            assertFalse(f.isFailed)
            f.scheduler.runDelay(50L)
            platform.listener.onReady()
            platform.listener.onResult("second chunk")
            advanceUntilIdle()

            assertEquals(1, sent.size)
            assertEquals("first chunk second chunk", sent.single().payload)
            assertEquals(replyId, sent.single().replyToMessageIdHex)
            f.assertIdle("")
            assertFalse(buffer.hasPending)
        }

    /** Leaving a chat with outgoing translation active still translates and sends through the detached translator. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun detachedOutgoingTranslationSendsTranslatedTranscriptAfterLeavingChat() =
        runTest {
            val sent = mutableListOf<String>()
            val f =
                detachedTranslationFixture(this, sent) { _, choice ->
                    translation(choice.target, epoch = { 1L }) { "${choice.target}: $it" }
                }
            f.startTranslatedDictation(translation("de") { "mounted: $it" })
            f.controller.send()
            f.controller.composerTranslationBinding = null
            f.onResult("dictated")
            advanceUntilIdle()

            assertEquals(listOf("de: dictated"), sent)
            f.assertIdle("")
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
                    detachedTranslationFixture(this, sent) { _, choice ->
                        translation(choice.target, epoch = { 1L }) { reply.await() }
                    }
                f.startTranslatedDictation(translation("de") { "mounted: $it" })
                f.controller.send()
                f.controller.composerTranslationBinding = null
                f.onResult("dictated")
                runCurrent()

                f.bindTranslation { remountedLanguage?.let { c -> translation(c, epoch = { 2L }) { "$c: $it" } } }
                reply.complete("de: dictated")
                advanceUntilIdle()

                assertTrue(sent.isEmpty())
                assertEquals("dictated", f.text)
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
                    targetReplyAvailable = { replyAvailable },
                    targetValidator = AVAILABLE_TARGET,
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { req -> req.beginDispatch().also { if (it) sent += req } },
                )
            assertTrue(f.startReply("c3".repeat(32)))
            f.controller.send()
            f.controller.noteMountedOriginDetaching(ACCOUNT, GROUP, replyToMessageIdHex = null, editingMessageId = null)
            replyAvailable = null

            f.onResult("must not send as reply")
            advanceUntilIdle()
            assertTrue(sent.isEmpty())
            assertEquals("must not send as reply", f.text)
        }

    /** Remounting with a changed/disabled translation and leaving again keeps the invalidation latched. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun detachedOutgoingTranslationRemountInvalidateThenSecondUnmountFailsClosed() =
        runTest {
            val reply = CompletableDeferred<String>()
            val sent = mutableListOf<String>()
            val f =
                detachedTranslationFixture(this, sent) { _, choice ->
                    translation(choice.target, epoch = { 1L }) { reply.await() }
                }
            f.startTranslatedDictation(translation("de") { "mounted: $it" })
            f.controller.send()
            f.controller.composerTranslationBinding = null
            f.onResult("dictated")
            runCurrent()

            f.bindTranslation { null }
            f.controller.composerTranslationBinding = null
            reply.complete("de: dictated")
            advanceUntilIdle()

            assertTrue(sent.isEmpty())
            assertEquals("dictated", f.text)
        }

    /** Leaving the chat while a mounted translation is running still sends once detached validation succeeds. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun leavingDuringMountedOutgoingTranslationFallsBackToDetachedValidation() =
        runTest {
            val reply = CompletableDeferred<String>()
            val sent = mutableListOf<String>()
            val f =
                detachedTranslationFixture(this, sent) { _, choice ->
                    translation(choice.target, epoch = { 1L }) { error("already translated") }
                }
            f.startTranslatedDictation(translation("de") { reply.await() })
            f.controller.send()
            f.onResult("dictated")
            runCurrent()

            f.controller.composerTranslationBinding = null
            reply.complete("de: dictated")
            advanceUntilIdle()

            assertEquals(listOf("de: dictated"), sent)
            f.assertIdle("")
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
                    targetReplyAvailable = { replyAvailable },
                    targetValidator = AVAILABLE_TARGET,
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { req -> req.beginDispatch().also { if (it) sent += req } },
                    detachedTranslation = { _, choice ->
                        translation(choice.target, epoch = { 1L }) { error("already translated") }
                    },
                )
            val choice = ConversationDictationTranslationChoice("de")
            f.bindTranslation { translation("de") { translated.await() } }
            assertTrue(
                f.controller.requestStart(
                    ACCOUNT,
                    GROUP,
                    TextFieldValue(""),
                    replyToMessageIdHex = "d4".repeat(32),
                    outgoingTranslation = choice,
                ),
            )
            f.controller.send()
            f.onResult("dictated")
            runCurrent()

            assertFalse(f.controller.deliveryInProgress)
            f.controller.noteMountedOriginDetaching(ACCOUNT, GROUP, replyToMessageIdHex = null, editingMessageId = null)
            replyAvailable = null
            f.controller.composerTranslationBinding = null
            translated.complete("de: dictated")
            advanceUntilIdle()

            assertTrue(sent.isEmpty())
            assertEquals("dictated", f.text)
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
                    detachedTranslationFixture(this, sent) { _, choice ->
                        translation(choice.target, epoch = { 1L }) { error("already translated") }
                    }
                val composerState = testComposerTranslationState(this, reply, f.controller)
                f.bindTranslation { composerState.dictationTranslation { true } }
                val choice = checkNotNull(composerState.dictationTranslation { true }).choice
                assertTrue(f.controller.requestStart(ACCOUNT, GROUP, TextFieldValue(""), outgoingTranslation = choice))
                f.controller.send()
                f.onResult("dictated")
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
                    f.assertIdle("")
                } else {
                    assertTrue(sent.isEmpty())
                    assertEquals("dictated", f.text)
                }
            }
        }

    /** A latched reply invalidation on a departing session never blocks starting dictation in another chat. */
    @Test
    fun latchedReplyInvalidationDoesNotBlockNewSessionInAnotherChat() {
        val f = fixture(targetReplyAvailable = { true })
        assertTrue(f.startReply("e5".repeat(32)))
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
                detachedTranslationFixture(this, sent) { _, choice ->
                    val captured = runtimeEpoch
                    translation(choice.target, epoch = { captured.takeIf { runtimeEpoch == captured } }) {
                        error("already translated")
                    }
                }
            f.startTranslatedDictation(translation("de") { reply.await() })
            f.controller.send()
            f.onResult("dictated")
            runCurrent()

            f.controller.composerTranslationBinding = null
            runtimeEpoch += 1L
            reply.complete("de: dictated")
            advanceUntilIdle()

            assertTrue(sent.isEmpty())
            assertEquals("dictated", f.text)
        }

    private fun detachedTranslationFixture(
        scope: CoroutineScope,
        sent: MutableList<String>,
        detached: (
            ConversationDictationTarget,
            ConversationDictationTranslationChoice,
        ) -> ConversationDictationTranslation?,
    ): Fixture =
        fixture(
            targetValidator = AVAILABLE_TARGET,
            targetValidationScope = scope,
            sendTranscriptIfOriginUnchanged = recordPayloads(sent, claimDispatch = true),
            detachedTranslation = detached,
        )

    private fun translation(
        target: String?,
        epoch: () -> Long? = { 0L },
        translate: suspend (String) -> String?,
    ): ConversationDictationTranslation =
        ConversationDictationTranslation(
            ConversationDictationTranslationChoice(target),
            epoch,
            translate,
        )

    private fun Fixture.bindTranslation(provider: () -> ConversationDictationTranslation?) {
        controller.composerTranslationBinding =
            ConversationDictationTranslationBinding(ConversationDictationKey.from(ACCOUNT, GROUP), provider)
    }

    private fun Fixture.startTranslatedDictation(translation: ConversationDictationTranslation) {
        bindTranslation { translation }
        controller.requestStart(ACCOUNT, GROUP, drafts.getValue(key()), outgoingTranslation = translation.choice)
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
}
