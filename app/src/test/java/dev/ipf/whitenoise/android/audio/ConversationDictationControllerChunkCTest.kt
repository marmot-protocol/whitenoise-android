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
class ConversationDictationControllerChunkCTest : ConversationDictationControllerHarness() {
    @Test
    fun disappearanceOfPinnedProviderRejectsItsLateResultVisibly() {
        val platform = FakePlatform()
        val fixture = fixture(draft = TextFieldValue("Keep"), platform = platform)
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        platform.pinnedProviderPresent = false
        platform.listener.onResult("late")
        assertEquals(
            ConversationDictationFailure.ProviderUnavailable,
            (fixture.controller.state as ConversationDictationState.Failed).reason,
        )
        assertEquals("Keep", fixture.drafts.getValue(key()).text)
    }

    @Test
    fun ambiguousProviderRequiresChoiceBeforeMicrophoneAndCancelPreservesDraft() {
        val platform = FakePlatform(needsProviderChoice = true)
        val fixture = fixture(draft = TextFieldValue("Keep"), platform = platform)
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        assertTrue(fixture.controller.state is ConversationDictationState.ProviderSelectionRequired)
        assertFalse(fixture.controller.ownsMicrophone)
        assertTrue(platform.sessions.isEmpty())
        assertEquals(0, platform.callerAudioProbes)
        fixture.controller.cancel()
        assertEquals("Keep", fixture.drafts.getValue(key()).text)
        assertTrue(platform.sessions.isEmpty())
    }

    /** A stale reply must be rejected before a provider chooser can own the dictation gesture. */
    @Test
    fun invalidReplyDoesNotOfferProviderSelection() {
        val platform = FakePlatform(needsProviderChoice = true)
        val fixture = fixture(TextFieldValue("Keep"), targetReplyAvailable = { false }, platform = platform)

        assertFalse(
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()), REPLY_MESSAGE_ID),
        )

        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        assertFalse(fixture.controller.ownsMicrophone)
        assertTrue(platform.sessions.isEmpty())
        assertEquals("Keep", fixture.drafts.getValue(key()).text)
    }

    /** Choosing a provider must not bypass reply validation on the required next gesture. */
    @Test
    fun replyChangedDuringProviderSelectionIsRejectedOnTheNextGesture() {
        var replyAvailable = true
        val platform = FakePlatform(needsProviderChoice = true)
        val fixture = fixture(TextFieldValue("Keep"), targetReplyAvailable = { replyAvailable }, platform = platform)
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()), REPLY_MESSAGE_ID)
        val pending = fixture.controller.state as ConversationDictationState.ProviderSelectionRequired
        assertEquals(REPLY_MESSAGE_ID, pending.target.replyToMessageIdHex)

        replyAvailable = false
        platform.needsProviderChoice = false
        fixture.controller.onProviderSelected()

        assertFalse(
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()), REPLY_MESSAGE_ID),
        )
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        assertFalse(fixture.controller.ownsMicrophone)
        assertTrue(platform.sessions.isEmpty())
        assertEquals(0, fixture.writes)
    }

    @Test
    fun selectingProviderPersistsButRequiresANewGestureWithoutCapturingOrChangingDraft() {
        val platform = FakePlatform(needsProviderChoice = true)
        val fixture = fixture(draft = TextFieldValue("Keep"), platform = platform)
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.controller.onProviderSelected()
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        assertFalse(fixture.controller.ownsMicrophone)
        assertTrue(platform.sessions.isEmpty())
        assertEquals("Keep", fixture.drafts.getValue(key()).text)
    }

    @Test
    fun staleActivityRequestCannotWriteIntoANewerSession() {
        val fixture = fixture(draft = TextFieldValue("Keep"))
        val controller = fixture.controller
        controller.requestProviderActivityStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        val old = controller.providerActivityRequestId
        controller.beginProviderActivityLaunch(old)
        controller.cancel()
        controller.requestProviderActivityStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        controller.beginProviderActivityLaunch(controller.providerActivityRequestId)
        controller.onProviderActivityResult("stale", old)
        controller.onProviderActivityCancelled(old)
        assertTrue(controller.state is ConversationDictationState.ProviderActivityActive)
        assertEquals("Keep", fixture.drafts.getValue(key()).text)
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
        val fixture = fixture(draft = TextFieldValue("Keep", TextRange(4)))

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        val staleListener = fixture.platform.listener
        fixture.controller.cancel()
        staleListener.onReady()
        staleListener.onResult("must not land")

        assertTrue(fixture.platform.session.cancelled)
        assertTrue(fixture.platform.session.destroyed)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        assertEquals("Keep", fixture.drafts.getValue(key()).text)
    }

    @Test
    fun pasteDuringRecognizerPreparationCompletesWithoutWaitingForCapture() {
        val platform = FakePlatform(completePreparationOnStop = true)
        val fixture = fixture(draft = TextFieldValue("Keep", TextRange(4)), platform = platform)

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.controller.paste()

        assertEquals(
            ConversationDictationFailure.NoSpeech,
            (fixture.controller.state as ConversationDictationState.Failed).reason,
        )
        assertEquals("Keep", fixture.drafts.getValue(key()).text)
        assertTrue(platform.session.stopped)
        assertTrue(platform.session.destroyed)
    }

    @Test
    fun sendDuringRecognizerPreparationCompletesWithoutDispatching() {
        val platform = FakePlatform(completePreparationOnStop = true)
        var sendCalls = 0
        val fixture =
            fixture(
                draft = TextFieldValue("Keep", TextRange(4)),
                platform = platform,
                sendTranscriptIfOriginUnchanged = {
                    sendCalls += 1
                    true
                },
            )

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.controller.send()

        assertEquals(
            ConversationDictationFailure.NoSpeech,
            (fixture.controller.state as ConversationDictationState.Failed).reason,
        )
        assertEquals(0, sendCalls)
        assertEquals("Keep", fixture.drafts.getValue(key()).text)
    }

    @Test
    fun resultPopulatesAnEmptyDraftAndLeavesItEditable() {
        val fixture = fixture(draft = TextFieldValue("", TextRange.Zero))

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.controller.stop()
        fixture.platform.listener.onResult("editable words")

        assertEquals("editable words", fixture.drafts.getValue(key()).text)
        assertEquals(TextRange("editable words".length), fixture.drafts.getValue(key()).selection)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
    }

    @Test
    fun appOwnedStartPinsTheInAppModeBeforeCreatingARecognizer() {
        val fixture = fixture(draft = TextFieldValue("Keep", TextRange(4)))

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))

        assertEquals(
            ConversationDictationMode.InApp,
            fixture.controller.state.target
                ?.mode,
        )
        assertTrue(fixture.platform.session.started)
    }

    @Test
    fun providerBindingFailureDoesNotFallBackToAnImplicitRecognizer() {
        val fixture =
            fixture(
                draft = TextFieldValue("Keep", TextRange(4)),
                platform = FakePlatform(createFailure = ConversationDictationProviderUnavailableException()),
            )

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))

        assertEquals(
            ConversationDictationFailure.ProviderUnavailable,
            (fixture.controller.state as ConversationDictationState.Failed).reason,
        )
        assertEquals("Keep", fixture.drafts.getValue(key()).text)
        assertFalse(fixture.controller.ownsMicrophone)
    }

    @Test
    fun resultIsInsertedAtCapturedSelectionAndNeverSent() {
        val fixture = fixture(draft = TextFieldValue("Hello world", TextRange(6, 11)))

        assertTrue(fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key())))
        fixture.platform.listener.onReady()
        fixture.controller.stop()
        fixture.platform.listener.onResult("Marmot")

        assertEquals("Hello Marmot", fixture.drafts.getValue(key()).text)
        assertEquals(TextRange(12), fixture.drafts.getValue(key()).selection)
        assertEquals(1, fixture.writes)
        assertEquals(1, fixture.controller.completionRevision(ACCOUNT, GROUP))
        assertEquals(0, fixture.controller.pendingSendRevision(ACCOUNT, GROUP))
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
    }

    @Test
    fun resultSeparatesTranscriptFromAdjacentUnicodeLetters() {
        val cases =
            listOf(
                "A\uD840\uDC00" to "A dictated \uD840\uDC00",
                "אב" to "א dictated ב",
            )

        cases.forEach { (draft, expected) ->
            val fixture = fixture(draft = TextFieldValue(draft, TextRange(1)))

            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.controller.stop()
            fixture.platform.listener.onResult("dictated")

            assertEquals(expected, fixture.drafts.getValue(key()).text)
        }
    }

    @Test
    fun resultKeepsAdjacentPunctuationTight() {
        val fixture = fixture(draft = TextFieldValue("Hello,", TextRange(5)))

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.controller.stop()
        fixture.platform.listener.onResult("dictated")

        assertEquals("Hello dictated,", fixture.drafts.getValue(key()).text)
    }

    @Test
    fun concurrentSuffixEditKeepsTheCapturedInsertionAnchor() {
        val fixture = fixture(draft = TextFieldValue("First", TextRange(5)))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onReady()
        fixture.edit(key(), TextFieldValue("First plus typed", TextRange(16)))

        fixture.controller.stop()
        fixture.platform.listener.onResult("dictated")

        assertEquals("First dictated plus typed", fixture.drafts.getValue(key()).text)
    }

    @Test
    fun resultAlwaysBelongsToOriginatingConversationAfterNavigation() {
        val fixture = fixture(draft = TextFieldValue("Source ", TextRange(7)))
        fixture.drafts[OTHER_ACCOUNT to OTHER_GROUP] = TextFieldValue("Other", TextRange(5))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onReady()

        fixture.controller.stop()
        fixture.platform.listener.onResult("message")

        assertEquals("Source message", fixture.drafts.getValue(key()).text)
        assertEquals("Other", fixture.drafts.getValue(OTHER_ACCOUNT to OTHER_GROUP).text)
    }

    @Test
    fun cancellationMakesLateCallbacksNoOps() {
        val fixture = fixture(draft = TextFieldValue("Keep", TextRange(4)))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        val staleListener = fixture.platform.listener
        staleListener.onReady()

        fixture.controller.cancel()
        staleListener.onResult("discard me")

        assertEquals("Keep", fixture.drafts.getValue(key()).text)
        assertEquals(0, fixture.writes)
        assertTrue(fixture.platform.session.cancelled)
        assertTrue(fixture.platform.session.destroyed)
    }

    @Test
    fun accountBecomingUnavailableCancelsOwnedSession() {
        val fixture = fixture(draft = TextFieldValue("Keep", TextRange(4)))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onReady()

        fixture.controller.onAccountUnavailable(ACCOUNT)

        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        assertTrue(fixture.platform.session.cancelled)
    }

    @Test
    fun removedSourceConversationRetainsCompletedResultWithoutRecreatingDraft() {
        var targetAvailable = true
        val fixture = fixture(draft = TextFieldValue("Keep", TextRange(4)), targetAvailable = { targetAvailable })
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onReady()
        targetAvailable = false

        fixture.platform.listener.onResult("recover me")

        assertEquals("Keep", fixture.drafts.getValue(key()).text)
        assertEquals(0, fixture.writes)
        val failure = fixture.controller.state as ConversationDictationState.Failed
        assertEquals("recover me", failure.retainedTranscript)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun nonReplyPasteSurvivesOriginControllerDetachment() =
        runTest {
            var originControllerAttached = true
            val fixture =
                fixture(
                    draft = TextFieldValue("Keep", TextRange(4)),
                    targetReplyAvailable = { originControllerAttached.takeIf { it } },
                    targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                    targetValidationScope = this,
                )
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.platform.listener.onReady()

            originControllerAttached = false
            fixture.controller.paste()
            fixture.platform.listener.onResult("all of it")
            advanceUntilIdle()

            assertEquals("Keep all of it", fixture.drafts.getValue(key()).text)
            assertEquals(1, fixture.writes)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun pasteIntoEmptyComposerDoesNotStartRemoteTargetValidation() =
        runTest {
            var validationCalls = 0
            val fixture =
                fixture(
                    draft = TextFieldValue(""),
                    targetValidator = { _, _ ->
                        validationCalls += 1
                        ConversationDictationTargetValidation.Indeterminate
                    },
                    targetValidationScope = this,
                )
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.platform.listener.onReady()

            fixture.controller.paste()
            fixture.platform.listener.onResult("complete words")
            advanceUntilIdle()

            assertEquals("complete words", fixture.drafts.getValue(key()).text)
            assertEquals(1, fixture.writes)
            assertEquals(0, validationCalls)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun preTransportSendRejectionRestoresDraftAndPreservesTranscript() =
        runTest {
            val fixture =
                fixture(
                    draft = TextFieldValue("Keep", TextRange(4)),
                    targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        assertTrue(request.beginDispatch())
                        request.onDispatchRejectedBeforeTransport()
                        false
                    },
                )
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.platform.listener.onReady()

            fixture.controller.send()
            fixture.platform.listener.onResult("all of it")
            advanceUntilIdle()

            assertEquals("Keep all of it", fixture.drafts.getValue(key()).text)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
            fixture.controller.paste()
            assertEquals("Keep all of it", fixture.drafts.getValue(key()).text)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun detachedNonReplyPasteBypassesRemoteValidationWhileSendStillFailsClosed() =
        runTest {
            listOf(
                ConversationDictationTargetValidation.DefinitelyRemoved,
                ConversationDictationTargetValidation.Indeterminate,
            ).forEach { validation ->
                val pasted =
                    fixture(
                        draft = TextFieldValue("Keep", TextRange(4)),
                        targetReplyAvailable = { null },
                        targetValidator = { _, _ -> validation },
                        targetValidationScope = this,
                    )
                pasted.controller.requestStart(ACCOUNT, GROUP, pasted.drafts.getValue(key()))
                pasted.platform.listener.onReady()
                pasted.controller.paste()
                pasted.platform.listener.onResult("recover me")
                advanceUntilIdle()

                assertEquals("Keep recover me", pasted.drafts.getValue(key()).text)
                assertEquals(1, pasted.writes)
                assertTrue(pasted.controller.state is ConversationDictationState.Idle)

                val sent =
                    fixture(
                        draft = TextFieldValue("Keep", TextRange(4)),
                        targetReplyAvailable = { null },
                        targetValidator = { _, _ -> validation },
                        targetValidationScope = this,
                    )
                sent.controller.requestStart(ACCOUNT, GROUP, sent.drafts.getValue(key()))
                sent.platform.listener.onReady()
                sent.controller.send()
                sent.platform.listener.onResult("recover me")
                advanceUntilIdle()

                val removed = validation == ConversationDictationTargetValidation.DefinitelyRemoved
                assertEquals(if (removed) "Keep" else "Keep recover me", sent.drafts.getValue(key()).text)
                assertEquals(if (removed) 0 else 1, sent.writes)
                if (removed) {
                    assertEquals(
                        "recover me",
                        (sent.controller.state as ConversationDictationState.Failed).retainedTranscript,
                    )
                } else {
                    assertTrue(sent.controller.state is ConversationDictationState.Idle)
                }
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun attachedNonReplyPasteBypassesRemoteValidationWhileSendStillFailsClosed() =
        runTest {
            listOf(
                ConversationDictationTargetValidation.DefinitelyRemoved,
                ConversationDictationTargetValidation.Indeterminate,
            ).forEach { validation ->
                val pasted =
                    fixture(
                        draft = TextFieldValue("Keep", TextRange(4)),
                        targetValidator = { _, _ -> validation },
                        targetValidationScope = this,
                    )
                pasted.controller.requestStart(ACCOUNT, GROUP, pasted.drafts.getValue(key()))
                pasted.platform.listener.onReady()
                pasted.controller.paste()
                pasted.platform.listener.onResult("recover me")
                advanceUntilIdle()

                assertEquals("Keep recover me", pasted.drafts.getValue(key()).text)
                assertEquals(1, pasted.writes)
                assertTrue(pasted.controller.state is ConversationDictationState.Idle)

                val sent =
                    fixture(
                        draft = TextFieldValue("Keep", TextRange(4)),
                        targetValidator = { _, _ -> validation },
                        targetValidationScope = this,
                    )
                sent.controller.requestStart(ACCOUNT, GROUP, sent.drafts.getValue(key()))
                sent.platform.listener.onReady()
                sent.controller.send()
                sent.platform.listener.onResult("recover me")
                advanceUntilIdle()

                val removed = validation == ConversationDictationTargetValidation.DefinitelyRemoved
                assertEquals(if (removed) "Keep" else "Keep recover me", sent.drafts.getValue(key()).text)
                assertEquals(if (removed) 0 else 1, sent.writes)
                if (removed) {
                    assertEquals(
                        "recover me",
                        (sent.controller.state as ConversationDictationState.Failed).retainedTranscript,
                    )
                } else {
                    assertTrue(sent.controller.state is ConversationDictationState.Idle)
                }
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun authoritativeValidationExceptionAndTimeoutRetainCompletedResults() =
        runTest {
            val validators =
                listOf<suspend (String, String) -> ConversationDictationTargetValidation>(
                    { _, _ -> error("MDK validation failed") },
                    { _, _ -> CompletableDeferred<ConversationDictationTargetValidation>().await() },
                )
            validators.forEach { validator ->
                val fixture =
                    fixture(
                        draft = TextFieldValue("Keep", TextRange(4)),
                        targetValidator = validator,
                        targetValidationScope = this,
                    )
                fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
                fixture.controller.send()
                fixture.platform.listener.onResult("recover me")
                advanceUntilIdle()

                assertEquals("Keep recover me", fixture.drafts.getValue(key()).text)
                assertTrue(fixture.controller.state is ConversationDictationState.Idle)
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun interruptedProviderActivityValidationRetainsResultAndFencesLateSuccess() =
        runTest {
            val validation = CompletableDeferred<ConversationDictationTargetValidation>()
            val fixture =
                fixture(
                    draft = TextFieldValue("Keep", TextRange(4)),
                    targetValidator = { _, _ -> validation.await() },
                    targetValidationScope = this,
                )
            fixture.controller.requestProviderActivityStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.controller.beginProviderActivityLaunch(fixture.controller.providerActivityRequestId)
            fixture.controller.onProviderActivityResult("recover me")
            runCurrent()

            fixture.controller.onAppBackgrounded()
            validation.complete(ConversationDictationTargetValidation.Available)
            advanceUntilIdle()

            assertEquals("Keep recover me", fixture.drafts.getValue(key()).text)
            assertEquals(1, fixture.writes)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun automaticFallbackKeepsTranscriptWhenTheTargetDisappears() =
        runTest {
            var targetExists = true
            val fixture =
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
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.edit(key(), TextFieldValue("Completely rewritten", TextRange(20)))
            fixture.controller.stop()
            targetExists = false
            fixture.platform.listener.onResult("dictated words")
            advanceUntilIdle()
            assertTrue(fixture.controller.state is ConversationDictationState.Failed)

            assertEquals("Completely rewritten", fixture.drafts.getValue(key()).text)
            assertEquals(0, fixture.writes)
            val failure = fixture.controller.state as ConversationDictationState.Failed
            assertEquals("dictated words", failure.retainedTranscript)
        }

    @Test
    fun playbackIsStoppedBeforeRecognizerStarts() {
        var playbackStopped = false
        val fixture =
            fixture(
                draft = TextFieldValue("", TextRange.Zero),
                onBeforeRecognition = { playbackStopped = true },
            )

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))

        assertTrue(playbackStopped)
        assertTrue(fixture.platform.session.started)
    }

    /** A denied enabled audio-focus policy must never start a recognizer or retain the microphone lease. */
    @Test
    fun deniedAudioFocusRestoresPlaybackAndFailsBeforeCapture() {
        val events = mutableListOf<String>()
        val fixture =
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

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))

        assertEquals(listOf("lease", "pause", "release", "restore"), events)
        assertEquals(
            ConversationDictationFailure.AudioFocusUnavailable,
            (fixture.controller.state as ConversationDictationState.Failed).reason,
        )
        assertFalse(fixture.controller.ownsMicrophone)
        assertTrue(fixture.platform.sessions.isEmpty())
        assertEquals("typed", fixture.drafts.getValue(key()).text)
    }

    /** A settings change after the gesture cannot silently change the active attempt's media policy. */
    @Test
    fun pauseOtherAudioIsCapturedBeforeDeferredServiceReadiness() {
        var pauseOtherAudio = true
        var ready: (() -> Unit)? = null
        var observed: Boolean? = null
        val fixture =
            fixture(
                draft = TextFieldValue(""),
                pauseOtherAudio = { pauseOtherAudio },
                startDurableSession = { _, callback ->
                    ready = callback
                    true
                },
                onBeforeRecognition = { observed = it.pauseOtherAudio },
            )

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        pauseOtherAudio = false
        assertTrue(
            fixture.controller.state.target
                ?.pauseOtherAudio == true,
        )
        ready?.invoke()

        assertEquals(true, observed)
        assertTrue(fixture.platform.session.started)
    }

    /** Opting out of external focus never disables the app-owned playback safety handoff. */
    @Test
    fun disabledExternalFocusStillPausesAndRestoresAppPlayback() {
        val events = mutableListOf<String>()
        val fixture =
            fixture(
                draft = TextFieldValue(""),
                pauseOtherAudio = { false },
                onBeforeRecognition = { target ->
                    assertFalse(target.pauseOtherAudio)
                    events += "pause_app_playback"
                },
                onAfterAudioCapture = { events += "restore_app_playback" },
            )

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        assertTrue(fixture.platform.session.started)
        fixture.controller.cancel()

        assertEquals(listOf("pause_app_playback", "restore_app_playback"), events)
    }

    @Test
    fun grantedRuntimePermissionStartsRecognizerWithoutTreatingEffectivePrivacyDenialAsAppDenial() {
        val platform = FakePlatform(microphoneAccessOverride = ConversationDictationMicrophoneAccess.Granted)
        val fixture = fixture(draft = TextFieldValue(""), platform = platform)

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))

        assertTrue(platform.session.started)
        assertEquals(0L, fixture.controller.permissionRequestId)
        assertFalse(fixture.controller.state is ConversationDictationState.PermissionRequired)
        assertFalse(fixture.controller.state is ConversationDictationState.Failed)
    }

    /** Verifies capture closure restores playback before authoritative transcript validation starts. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun doneResumesPlaybackAfterCaptureEndsAndBeforeTranscriptValidation() =
        runTest {
            val events = mutableListOf<String>()
            val platform = FakePlatform(deferCaptureCompletion = true)
            val fixture =
                fixture(
                    draft = TextFieldValue("", TextRange.Zero),
                    platform = platform,
                    targetValidator = { _, _ ->
                        events += "validate"
                        ConversationDictationTargetValidation.Available
                    },
                    targetValidationScope = this,
                    onBeforeRecognition = { events += "pause" },
                    onAfterAudioCapture = { events += "resume" },
                )

            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.controller.stop()
            assertEquals(listOf("pause"), events)
            platform.session.completeCapture()
            assertEquals(listOf("pause", "resume"), events)
            fixture.platform.listener.onResult("dictated words")
            advanceUntilIdle()

            assertEquals(listOf("pause", "resume", "validate"), events)
        }

    /** Provider-owned capture has ended before result processing; the next generation pauses media again. */
    @Test
    fun providerEndOfSpeechResumesMediaDuringProcessingAndRepausesOnRestart() {
        val events = mutableListOf<String>()
        val fixture =
            fixture(
                draft = TextFieldValue(""),
                onBeforeRecognition = { events += "pause" },
                onAfterAudioCapture = { events += "resume" },
            )

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onEndOfSpeech()

        assertTrue(fixture.controller.state is ConversationDictationState.Processing)
        assertFalse(fixture.controller.ownsMicrophone)
        assertEquals(listOf("pause", "resume"), events)

        fixture.platform.listener.onResult("first phrase")
        fixture.scheduler.advanceBy(500L)
        assertEquals(listOf("pause", "resume", "pause"), events)
        assertTrue(fixture.controller.ownsMicrophone)
    }

    /** A provider may return a final result without an end-of-speech callback. */
    @Test
    fun providerResultWithoutEndOfSpeechResumesMediaBeforeRestart() {
        val events = mutableListOf<String>()
        val fixture =
            fixture(
                draft = TextFieldValue(""),
                onBeforeRecognition = { events += "pause" },
                onAfterAudioCapture = { events += "resume" },
            )

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onResult("first phrase")

        assertEquals(listOf("pause", "resume"), events)
        assertFalse(fixture.controller.ownsMicrophone)
        fixture.scheduler.advanceBy(500L)
        assertEquals(listOf("pause", "resume", "pause"), events)
    }

    /** Terminal provider errors also close their microphone before retry decisions. */
    @Test
    fun providerErrorWithoutEndOfSpeechResumesMedia() {
        val events = mutableListOf<String>()
        val fixture =
            fixture(
                draft = TextFieldValue(""),
                onBeforeRecognition = { events += "pause" },
                onAfterAudioCapture = { events += "resume" },
            )

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onError(ConversationDictationFailure.NoSpeech)

        assertEquals(listOf("pause", "resume"), events)
        assertFalse(fixture.controller.ownsMicrophone)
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
        val events = mutableListOf<String>()
        val fixture =
            fixture(
                draft = TextFieldValue(""),
                platform = platform,
                onBeforeRecognition = { events += "pause" },
                onAfterAudioCapture = { events += "resume" },
            )

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        platform.listener.onEndOfSpeech()
        platform.listener.onResult("first phrase")

        assertEquals(listOf("pause"), events)
        assertTrue(fixture.controller.ownsMicrophone)
        fixture.controller.stop()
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
            val fixture =
                fixture(
                    draft = TextFieldValue("", TextRange.Zero),
                    platform = platform,
                    onAfterAudioCapture = { resumes += 1 },
                )

            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            platform.listener.onEndOfSpeech()
            fixture.controller.stop()

            assertEquals(0, resumes)
            platform.session.completeCapture()
            assertEquals(1, resumes)
        }

    /** Verifies repeated cancellation or failure cleanup restores interrupted playback once. */
    @Test
    fun cancelAndFailureEachResumePlaybackExactlyOnce() {
        listOf<(Fixture) -> Unit>(
            { it.controller.cancel() },
            { it.platform.listener.onError(ConversationDictationFailure.Unknown) },
        ).forEach { finish ->
            var resumes = 0
            val fixture =
                fixture(
                    draft = TextFieldValue("", TextRange.Zero),
                    onAfterAudioCapture = { resumes += 1 },
                )

            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            finish(fixture)
            fixture.controller.cancel()

            assertEquals(1, resumes)
        }
    }

    /** Verifies explicit cancellation retains the playback pause until physical capture closes. */
    @Test
    fun cancellationDefersPlaybackUntilCallerOwnedCaptureCloses() {
        val platform = FakePlatform(deferCaptureCompletion = true)
        var resumes = 0
        val fixture =
            fixture(
                draft = TextFieldValue("", TextRange.Zero),
                platform = platform,
                onAfterAudioCapture = { resumes += 1 },
            )

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.controller.cancel()

        assertEquals(0, resumes)
        platform.session.completeCapture()
        fixture.controller.cancel()
        assertEquals(1, resumes)
    }

    /** Verifies a terminal provider error is withheld until caller-owned capture closes. */
    @Test
    fun providerErrorDefersPlaybackUntilCallerOwnedCaptureCloses() {
        val platform = FakePlatform(deferCaptureCompletion = true)
        var resumes = 0
        val fixture =
            fixture(
                draft = TextFieldValue("", TextRange.Zero),
                platform = platform,
                onAfterAudioCapture = { resumes += 1 },
            )

        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        platform.session.providerError(ConversationDictationFailure.Unknown)

        assertEquals(0, resumes)
        platform.session.completeCapture()
        assertEquals(1, resumes)
        assertTrue(fixture.controller.state is ConversationDictationState.Failed)
    }

    /** Verifies Paste and Send restore playback before their longer delivery work begins. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun pasteAndSendResumePlaybackAfterCaptureEndsAndBeforeDeliveryWork() =
        runTest {
            listOf<(ConversationDictationController) -> Unit>(
                { it.paste() },
                { it.send() },
            ).forEach { finish ->
                val events = mutableListOf<String>()
                val platform = FakePlatform(deferCaptureCompletion = true)
                val fixture =
                    fixture(
                        draft = TextFieldValue("", TextRange.Zero),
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

                fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
                finish(fixture.controller)
                assertEquals(emptyList<String>(), events)
                platform.session.completeCapture()
                assertEquals(listOf("resume"), events)
                fixture.platform.listener.onResult("dictated words")
                advanceUntilIdle()

                assertEquals("resume", events.first())
            }
        }
}
