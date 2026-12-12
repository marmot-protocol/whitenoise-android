package dev.ipf.whitenoise.android.audio

import android.speech.SpeechRecognizer
import androidx.compose.ui.text.TextRange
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
class ConversationDictationControllerProviderPlaybackTest : ConversationDictationControllerHarness() {
    @Test
    fun disappearanceOfPinnedProviderRejectsItsLateResultVisibly() {
        val platform = FakePlatform()
        val f = fixture(draft = TextFieldValue("Keep"), platform = platform)
        f.start()
        platform.pinnedProviderPresent = false
        platform.listener.onResult("late")
        f.assertFailed(reason = ConversationDictationFailure.ProviderUnavailable, expectedText = "Keep")
    }

    @Test
    fun ambiguousProviderRequiresChoiceBeforeMicrophoneAndCancelPreservesDraft() {
        val platform = FakePlatform(needsProviderChoice = true)
        val f = fixture(draft = TextFieldValue("Keep"), platform = platform)
        f.start()
        assertTrue(f.controller.state is ConversationDictationState.ProviderSelectionRequired)
        assertFalse(f.controller.ownsMicrophone)
        assertTrue(platform.sessions.isEmpty())
        assertEquals(0, platform.callerAudioProbes)
        f.controller.cancel()
        assertEquals("Keep", f.text)
        assertTrue(platform.sessions.isEmpty())
    }

    /** A stale reply must be rejected before a provider chooser can own the dictation gesture. */
    @Test
    fun invalidReplyDoesNotOfferProviderSelection() {
        val platform = FakePlatform(needsProviderChoice = true)
        val f = fixture(TextFieldValue("Keep"), targetReplyAvailable = { false }, platform = platform)
        assertFalse(f.startReply())
        f.assertIdle("Keep")
        assertFalse(f.controller.ownsMicrophone)
        assertTrue(platform.sessions.isEmpty())
    }

    /** Choosing a provider must not bypass reply validation on the required next gesture. */
    @Test
    fun replyChangedDuringProviderSelectionIsRejectedOnTheNextGesture() {
        var replyAvailable = true
        val platform = FakePlatform(needsProviderChoice = true)
        val f = fixture(TextFieldValue("Keep"), targetReplyAvailable = { replyAvailable }, platform = platform)
        f.startReply()
        val pending = f.controller.state as ConversationDictationState.ProviderSelectionRequired
        assertEquals(REPLY_MESSAGE_ID, pending.target.replyToMessageIdHex)

        replyAvailable = false
        platform.needsProviderChoice = false
        f.controller.onProviderSelected()

        assertFalse(f.startReply())
        f.assertIdle(expectedWrites = 0)
        assertFalse(f.controller.ownsMicrophone)
        assertTrue(platform.sessions.isEmpty())
    }

    @Test
    fun selectingProviderPersistsButRequiresANewGestureWithoutCapturingOrChangingDraft() {
        val platform = FakePlatform(needsProviderChoice = true)
        val f = fixture(draft = TextFieldValue("Keep"), platform = platform)
        f.start()
        f.controller.onProviderSelected()
        f.assertIdle("Keep")
        assertFalse(f.controller.ownsMicrophone)
        assertTrue(platform.sessions.isEmpty())
    }

    @Test
    fun staleActivityRequestCannotWriteIntoANewerSession() {
        val f = fixture(draft = TextFieldValue("Keep"))
        val controller = f.controller
        f.startProviderActivity(launch = false)
        val old = controller.providerActivityRequestId
        controller.beginProviderActivityLaunch(old)
        controller.cancel()
        f.startProviderActivity()
        controller.onProviderActivityResult("stale", old)
        controller.onProviderActivityCancelled(old)
        assertTrue(controller.state is ConversationDictationState.ProviderActivityActive)
        assertEquals("Keep", f.text)
    }

    /** A provider that accepted the session and then failed is the provider's to fix, not the network's. */
    @Test
    fun serverFailureOffersProviderSetupInsteadOfNetworkRetry() {
        assertEquals(
            ConversationDictationFailure.ProviderUnavailable,
            SpeechRecognizer.ERROR_SERVER.toConversationDictationFailure(),
        )
        assertEquals(
            ConversationDictationRecovery.SpeechProviderSetup,
            dictationFailureRecovery(SpeechRecognizer.ERROR_SERVER.toConversationDictationFailure()),
        )
    }

    /** Only the two codes that carry network evidence may still claim a network cause. */
    @Test
    fun onlyTheNetworkCodesKeepNetworkRecovery() {
        assertEquals(
            ConversationDictationFailure.Network,
            SpeechRecognizer.ERROR_NETWORK.toConversationDictationFailure(),
        )
        assertEquals(
            ConversationDictationFailure.Network,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT.toConversationDictationFailure(),
        )
    }

    @Test
    fun cancelDuringRecognizerPreparationDestroysSessionAndFencesLateCallbacks() {
        val f = fixture(draft = draftOf("Keep", atEnd = true))
        f.start()
        val staleListener = f.platform.listener
        f.controller.cancel()
        staleListener.onReady()
        staleListener.onResult("must not land")

        assertTrue(f.platform.session.cancelled)
        assertTrue(f.platform.session.destroyed)
        f.assertIdle("Keep")
    }

    @Test
    fun pasteDuringRecognizerPreparationCompletesWithoutWaitingForCapture() {
        val platform = FakePlatform(completePreparationOnStop = true)
        val f = fixture(draft = draftOf("Keep", atEnd = true), platform = platform)
        f.start()
        f.controller.paste()

        f.assertFailed(reason = ConversationDictationFailure.NoSpeech, expectedText = "Keep")
        assertTrue(platform.session.stopped)
        assertTrue(platform.session.destroyed)
    }

    @Test
    fun sendDuringRecognizerPreparationCompletesWithoutDispatching() {
        var sendCalls = 0
        val f =
            fixture(
                draft = draftOf("Keep", atEnd = true),
                platform = FakePlatform(completePreparationOnStop = true),
                sendTranscriptIfOriginUnchanged = countSend { sendCalls += 1 },
            )
        f.start()
        f.controller.send()

        f.assertFailed(reason = ConversationDictationFailure.NoSpeech, expectedText = "Keep")
        assertEquals(0, sendCalls)
    }

    @Test
    fun resultPopulatesAnEmptyDraftAndLeavesItEditable() {
        val f = fixture()
        f.stopAndResult("editable words")
        f.assertIdle("editable words")
        assertEquals(TextRange("editable words".length), f.drafts.getValue(key()).selection)
    }

    @Test
    fun appOwnedStartPinsTheInAppModeBeforeCreatingARecognizer() {
        val f = fixture(draft = draftOf("Keep", atEnd = true))
        f.start()
        assertEquals(
            ConversationDictationMode.InApp,
            f.controller.state.target
                ?.mode,
        )
        assertTrue(f.platform.session.started)
    }

    @Test
    fun providerBindingFailureDoesNotFallBackToAnImplicitRecognizer() {
        val f =
            fixture(
                draft = draftOf("Keep", atEnd = true),
                platform = FakePlatform(createFailure = ConversationDictationProviderUnavailableException()),
            )
        f.start()
        f.assertFailed(reason = ConversationDictationFailure.ProviderUnavailable, expectedText = "Keep")
        assertFalse(f.controller.ownsMicrophone)
    }

    @Test
    fun resultIsInsertedAtCapturedSelectionAndNeverSent() {
        val f = fixture(draft = TextFieldValue("Hello world", TextRange(6, 11)))
        assertTrue(f.start())
        f.platform.listener.onReady()
        f.controller.stop()
        f.onResult("Marmot")

        f.assertIdle("Hello Marmot", expectedWrites = 1)
        assertEquals(TextRange(12), f.drafts.getValue(key()).selection)
        assertEquals(1, f.controller.completionRevision(ACCOUNT, GROUP))
        assertEquals(0, f.controller.pendingSendRevision(ACCOUNT, GROUP))
    }

    @Test
    fun resultSeparatesTranscriptFromAdjacentUnicodeLetters() {
        listOf("A\uD840\uDC00" to "A dictated \uD840\uDC00", "אב" to "א dictated ב").forEach { (draft, expected) ->
            val f = fixture(draft = TextFieldValue(draft, TextRange(1)))
            f.stopAndResult("dictated")
            assertEquals(expected, f.text)
        }
    }

    @Test
    fun resultKeepsAdjacentPunctuationTight() {
        val f = fixture(draft = TextFieldValue("Hello,", TextRange(5)))
        f.stopAndResult("dictated")
        assertEquals("Hello dictated,", f.text)
    }

    @Test
    fun concurrentSuffixEditKeepsTheCapturedInsertionAnchor() {
        val f = fixture(draft = draftOf("First", atEnd = true))
        f.start()
        f.platform.listener.onReady()
        f.editDraft("First plus typed", atEnd = true)
        f.controller.stop()
        f.onResult("dictated")
        assertEquals("First dictated plus typed", f.text)
    }

    @Test
    fun resultAlwaysBelongsToOriginatingConversationAfterNavigation() {
        val f = fixture(draft = draftOf("Source ", atEnd = true))
        f.drafts[OTHER_ACCOUNT to OTHER_GROUP] = draftOf("Other", atEnd = true)
        f.start()
        f.platform.listener.onReady()
        f.controller.stop()
        f.onResult("message")

        assertEquals("Source message", f.text)
        assertEquals("Other", f.drafts.getValue(OTHER_ACCOUNT to OTHER_GROUP).text)
    }

    @Test
    fun cancellationMakesLateCallbacksNoOps() {
        val f = fixture(draft = draftOf("Keep", atEnd = true))
        f.start()
        val staleListener = f.platform.listener
        staleListener.onReady()
        f.controller.cancel()
        staleListener.onResult("discard me")

        assertEquals("Keep", f.text)
        assertEquals(0, f.writes)
        assertTrue(f.platform.session.cancelled)
        assertTrue(f.platform.session.destroyed)
    }

    @Test
    fun accountBecomingUnavailableCancelsOwnedSession() {
        val f = fixture(draft = draftOf("Keep", atEnd = true))
        f.start()
        f.platform.listener.onReady()
        f.controller.onAccountUnavailable(ACCOUNT)

        assertTrue(f.isIdle)
        assertTrue(f.platform.session.cancelled)
    }

    @Test
    fun removedSourceConversationRetainsCompletedResultWithoutRecreatingDraft() {
        var targetAvailable = true
        val f = fixture(draft = draftOf("Keep", atEnd = true), targetAvailable = { targetAvailable })
        f.start()
        f.platform.listener.onReady()
        targetAvailable = false
        f.onResult("recover me")

        assertEquals(0, f.writes)
        f.assertFailed(retained = "recover me", expectedText = "Keep")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun nonReplyPasteSurvivesOriginControllerDetachment() =
        runTest {
            var originControllerAttached = true
            val f =
                fixture(
                    draft = draftOf("Keep", atEnd = true),
                    targetReplyAvailable = { originControllerAttached.takeIf { it } },
                    targetValidator = AVAILABLE_TARGET,
                    targetValidationScope = this,
                )
            f.start()
            f.platform.listener.onReady()
            originControllerAttached = false
            f.controller.paste()
            f.onResult("all of it")
            advanceUntilIdle()
            f.assertIdle("Keep all of it", expectedWrites = 1)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun pasteIntoEmptyComposerDoesNotStartRemoteTargetValidation() =
        runTest {
            var validationCalls = 0
            val f =
                fixture(
                    targetValidator = { _, _ ->
                        validationCalls += 1
                        ConversationDictationTargetValidation.Indeterminate
                    },
                    targetValidationScope = this,
                )
            f.start()
            f.platform.listener.onReady()
            f.controller.paste()
            f.onResult("complete words")
            advanceUntilIdle()

            f.assertIdle("complete words", expectedWrites = 1)
            assertEquals(0, validationCalls)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun preTransportSendRejectionRestoresDraftAndPreservesTranscript() =
        runTest {
            val f =
                sendFixture(
                    this,
                    draft = draftOf("Keep", atEnd = true),
                    targetValidator = AVAILABLE_TARGET,
                    send = preTransportRejectSend(),
                )
            f.start()
            f.platform.listener.onReady()
            f.controller.send()
            f.onResult("all of it")
            advanceUntilIdle()

            f.assertIdle("Keep all of it")
            f.controller.paste()
            f.assertIdle("Keep all of it")
        }

    /** A paste skips remote target validation while a send is refused once the target is definitely removed. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun nonReplyPasteBypassesRemoteValidationWhileSendStillFailsClosed() =
        runTest {
            val validations =
                listOf(
                    ConversationDictationTargetValidation.DefinitelyRemoved,
                    ConversationDictationTargetValidation.Indeterminate,
                )
            val replyAvailability: List<(String?) -> Boolean?> = listOf({ null }, { true })
            validations.flatMap { v -> replyAvailability.map { v to it } }.forEach { (validation, replyAvailable) ->
                fun validatedFixture() =
                    fixture(
                        draft = draftOf("Keep", atEnd = true),
                        targetReplyAvailable = replyAvailable,
                        targetValidator = { _, _ -> validation },
                        targetValidationScope = this,
                    )

                val pasted = validatedFixture()
                pasted.start()
                pasted.platform.listener.onReady()
                pasted.controller.paste()
                pasted.onResult("recover me")
                advanceUntilIdle()
                pasted.assertIdle("Keep recover me", expectedWrites = 1)

                val sent = validatedFixture()
                sent.start()
                sent.platform.listener.onReady()
                sent.controller.send()
                sent.onResult("recover me")
                advanceUntilIdle()

                val removed = validation == ConversationDictationTargetValidation.DefinitelyRemoved
                assertEquals(if (removed) "Keep" else "Keep recover me", sent.text)
                assertEquals(if (removed) 0 else 1, sent.writes)
                if (removed) sent.assertFailed(retained = "recover me") else assertTrue(sent.isIdle)
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun authoritativeValidationExceptionAndTimeoutRetainCompletedResults() =
        runTest {
            listOf<suspend (String, String) -> ConversationDictationTargetValidation>(
                { _, _ -> error("MDK validation failed") },
                { _, _ -> CompletableDeferred<ConversationDictationTargetValidation>().await() },
            ).forEach { validator ->
                val f =
                    fixture(
                        draft = draftOf("Keep", atEnd = true),
                        targetValidator = validator,
                        targetValidationScope = this,
                    )
                f.sendAndResult("recover me")
                advanceUntilIdle()
                f.assertIdle("Keep recover me")
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun interruptedProviderActivityValidationRetainsResultAndFencesLateSuccess() =
        runTest {
            val validation = CompletableDeferred<ConversationDictationTargetValidation>()
            val f =
                fixture(
                    draft = draftOf("Keep", atEnd = true),
                    targetValidator = { _, _ -> validation.await() },
                    targetValidationScope = this,
                )
            f.startProviderActivity()
            f.controller.onProviderActivityResult("recover me")
            runCurrent()

            f.controller.onAppBackgrounded()
            validation.complete(ConversationDictationTargetValidation.Available)
            advanceUntilIdle()
            f.assertIdle("Keep recover me", expectedWrites = 1)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun automaticFallbackKeepsTranscriptWhenTheTargetDisappears() =
        runTest {
            var targetExists = true
            val f =
                fixture(
                    draft = TextFieldValue("Original anchor", TextRange(8)),
                    targetValidator = { _, _ ->
                        if (targetExists) {
                            ConversationDictationTargetValidation.Available
                        } else {
                            ConversationDictationTargetValidation.DefinitelyRemoved
                        }
                    },
                    targetValidationScope = this,
                )
            f.start()
            f.editDraft("Completely rewritten", atEnd = true)
            f.controller.stop()
            targetExists = false
            f.onResult("dictated words")
            advanceUntilIdle()
            assertEquals(0, f.writes)
            f.assertFailed(retained = "dictated words", expectedText = "Completely rewritten")
        }

    @Test
    fun playbackIsStoppedBeforeRecognizerStarts() {
        var playbackStopped = false
        val f = fixture(onBeforeRecognition = { playbackStopped = true })
        f.start()
        assertTrue(playbackStopped)
        assertTrue(f.platform.session.started)
    }

    /** A denied enabled audio-focus policy must never start a recognizer or retain the microphone lease. */
    @Test
    fun deniedAudioFocusRestoresPlaybackAndFailsBeforeCapture() {
        val events = mutableListOf<String>()
        val f =
            fixture(
                draft = TextFieldValue("typed"),
                tryAcquireMicrophone = {
                    events += "lease"
                    true
                },
                onBeforeRecognition = {
                    events += "pause"
                    throw ConversationDictationAudioFocusDenied()
                },
                releaseMicrophone = { events += "release" },
                onAfterAudioCapture = { events += "restore" },
            )
        f.start()

        assertEquals(listOf("lease", "pause", "release", "restore"), events)
        f.assertFailed(reason = ConversationDictationFailure.AudioFocusUnavailable, expectedText = "typed")
        assertFalse(f.controller.ownsMicrophone)
        assertTrue(f.platform.sessions.isEmpty())
    }

    /** A settings change after the gesture cannot silently change the active attempt's media policy. */
    @Test
    fun pauseOtherAudioIsCapturedBeforeDeferredServiceReadiness() {
        var pauseOtherAudio = true
        var ready: (() -> Unit)? = null
        var observed: Boolean? = null
        val f =
            fixture(
                pauseOtherAudio = { pauseOtherAudio },
                startDurableSession = { _, callback ->
                    ready = callback
                    true
                },
                onBeforeRecognition = { observed = it.pauseOtherAudio },
            )
        f.start()
        pauseOtherAudio = false
        assertTrue(
            f.controller.state.target
                ?.pauseOtherAudio == true,
        )
        ready?.invoke()

        assertEquals(true, observed)
        assertTrue(f.platform.session.started)
    }

    /** Opting out of external focus never disables the app-owned playback safety handoff. */
    @Test
    fun disabledExternalFocusStillPausesAndRestoresAppPlayback() {
        val events = mutableListOf<String>()
        val f =
            fixture(
                pauseOtherAudio = { false },
                onBeforeRecognition = { target ->
                    assertFalse(target.pauseOtherAudio)
                    events += "pause_app_playback"
                },
                onAfterAudioCapture = { events += "restore_app_playback" },
            )
        f.start()
        assertTrue(f.platform.session.started)
        f.controller.cancel()
        assertEquals(listOf("pause_app_playback", "restore_app_playback"), events)
    }

    @Test
    fun grantedRuntimePermissionStartsRecognizerWithoutTreatingEffectivePrivacyDenialAsAppDenial() {
        val platform = FakePlatform(microphoneAccessOverride = ConversationDictationMicrophoneAccess.Granted)
        val f = fixture(platform = platform)
        f.start()

        assertTrue(platform.session.started)
        assertEquals(0L, f.controller.permissionRequestId)
        assertFalse(f.controller.state is ConversationDictationState.PermissionRequired)
        assertFalse(f.isFailed)
    }

    /** Verifies capture closure restores playback before authoritative transcript validation starts. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun doneResumesPlaybackAfterCaptureEndsAndBeforeTranscriptValidation() =
        runTest {
            val events = mutableListOf<String>()
            val platform = FakePlatform(deferCaptureCompletion = true)
            val f =
                fixture(
                    platform = platform,
                    targetValidator = { _, _ ->
                        events += "validate"
                        ConversationDictationTargetValidation.Available
                    },
                    targetValidationScope = this,
                    onBeforeRecognition = { events += "pause" },
                    onAfterAudioCapture = { events += "resume" },
                )
            f.start()
            f.controller.stop()
            assertEquals(listOf("pause"), events)
            platform.session.completeCapture()
            assertEquals(listOf("pause", "resume"), events)
            f.onResult("dictated words")
            advanceUntilIdle()
            assertEquals(listOf("pause", "resume", "validate"), events)
        }

    /** Provider-owned capture has ended before result processing; the next generation pauses media again. */
    @Test
    fun providerEndOfSpeechResumesMediaDuringProcessingAndRepausesOnRestart() {
        val (f, events) = playbackEventsFixture()
        f.start()
        f.platform.listener.onEndOfSpeech()

        assertTrue(f.isProcessing)
        assertFalse(f.controller.ownsMicrophone)
        assertEquals(listOf("pause", "resume"), events)

        f.onResult("first phrase")
        f.scheduler.advanceBy(500L)
        assertEquals(listOf("pause", "resume", "pause"), events)
        assertTrue(f.controller.ownsMicrophone)
    }

    /** A provider may return a final result without an end-of-speech callback. */
    @Test
    fun providerResultWithoutEndOfSpeechResumesMediaBeforeRestart() {
        val (f, events) = playbackEventsFixture()
        f.start()
        f.onResult("first phrase")

        assertEquals(listOf("pause", "resume"), events)
        assertFalse(f.controller.ownsMicrophone)
        f.scheduler.advanceBy(500L)
        assertEquals(listOf("pause", "resume", "pause"), events)
    }

    /** Terminal provider errors also close their microphone before retry decisions. */
    @Test
    fun providerErrorWithoutEndOfSpeechResumesMedia() {
        val (f, events) = playbackEventsFixture()
        f.start()
        f.onError(ConversationDictationFailure.NoSpeech)

        assertEquals(listOf("pause", "resume"), events)
        assertFalse(f.controller.ownsMicrophone)
    }

    /** Provider callbacks cannot release media while White Noise still owns the recorder. */
    @Test
    fun callerOwnedCaptureWaitsForRecorderClosureDespiteProviderResult() {
        val platform =
            FakePlatform(deferCaptureCompletion = true).apply {
                sessionCallerAudioOwnedOverride = true
                pendingCallerAudio = true
                deferCallerAudioFinish = true
            }
        val (f, events) = playbackEventsFixture(platform)
        f.start()
        platform.listener.onEndOfSpeech()
        platform.listener.onResult("first phrase")

        assertEquals(listOf("pause"), events)
        assertTrue(f.controller.ownsMicrophone)
        f.controller.stop()
        assertEquals(listOf("pause"), events)
        platform.callerAudioFinishCallback?.invoke()
        assertEquals(listOf("pause", "resume"), events)
    }

    /** Verifies provider end-of-speech cannot bypass caller-owned capture closure. */
    @Test
    fun stopAfterProviderEndWaitsForCallerOwnedCaptureToClose() =
        runTest {
            val platform = FakePlatform(deferCaptureCompletion = true).apply { sessionCallerAudioOwnedOverride = true }
            var resumes = 0
            val f = fixture(platform = platform, onAfterAudioCapture = { resumes += 1 })
            f.start()
            platform.listener.onEndOfSpeech()
            f.controller.stop()

            assertEquals(0, resumes)
            platform.session.completeCapture()
            assertEquals(1, resumes)
        }

    /** Verifies repeated cancellation or failure cleanup restores interrupted playback once. */
    @Test
    fun cancelAndFailureEachResumePlaybackExactlyOnce() {
        listOf<(Fixture) -> Unit>(
            { it.controller.cancel() },
            { it.onError(ConversationDictationFailure.Unknown) },
        ).forEach { finish ->
            var resumes = 0
            val f = fixture(onAfterAudioCapture = { resumes += 1 })
            f.start()
            finish(f)
            f.controller.cancel()
            assertEquals(1, resumes)
        }
    }

    /** Verifies explicit cancellation retains the playback pause until physical capture closes. */
    @Test
    fun cancellationDefersPlaybackUntilCallerOwnedCaptureCloses() {
        val platform = FakePlatform(deferCaptureCompletion = true)
        var resumes = 0
        val f = fixture(platform = platform, onAfterAudioCapture = { resumes += 1 })
        f.start()
        f.controller.cancel()

        assertEquals(0, resumes)
        platform.session.completeCapture()
        f.controller.cancel()
        assertEquals(1, resumes)
    }

    /** Verifies a terminal provider error is withheld until caller-owned capture closes. */
    @Test
    fun providerErrorDefersPlaybackUntilCallerOwnedCaptureCloses() {
        val platform = FakePlatform(deferCaptureCompletion = true)
        var resumes = 0
        val f = fixture(platform = platform, onAfterAudioCapture = { resumes += 1 })
        f.start()
        platform.session.providerError(ConversationDictationFailure.Unknown)

        assertEquals(0, resumes)
        platform.session.completeCapture()
        assertEquals(1, resumes)
        assertTrue(f.isFailed)
    }

    /** Verifies Paste and Send restore playback before their longer delivery work begins. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun pasteAndSendResumePlaybackAfterCaptureEndsAndBeforeDeliveryWork() =
        runTest {
            listOf<(ConversationDictationController) -> Unit>({ it.paste() }, { it.send() }).forEach { finish ->
                val events = mutableListOf<String>()
                val platform = FakePlatform(deferCaptureCompletion = true)
                val f =
                    fixture(
                        platform = platform,
                        targetValidator = { _, _ ->
                            events += "validate"
                            ConversationDictationTargetValidation.Available
                        },
                        targetValidationScope = this,
                        onAfterAudioCapture = { events += "resume" },
                        sendTranscriptIfOriginUnchanged = {
                            events += "send"
                            true
                        },
                    )
                f.start()
                finish(f.controller)
                assertEquals(emptyList<String>(), events)
                platform.session.completeCapture()
                assertEquals(listOf("resume"), events)
                f.onResult("dictated words")
                advanceUntilIdle()
                assertEquals("resume", events.first())
            }
        }

    private fun playbackEventsFixture(platform: FakePlatform = FakePlatform()): Pair<Fixture, MutableList<String>> {
        val events = mutableListOf<String>()
        val f =
            fixture(
                platform = platform,
                onBeforeRecognition = { events += "pause" },
                onAfterAudioCapture = { events += "resume" },
            )
        return f to events
    }
}
