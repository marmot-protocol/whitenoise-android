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
class ConversationDictationControllerChunkETest : ConversationDictationControllerHarness() {
    @Test
    fun grantedPermissionRejectedByRecognitionServiceRetriesOnceWithoutProviderActivity() {
        var microphoneReleases = 0
        var durableStops = 0
        val fixture =
            fixture(
                draft = TextFieldValue("Keep", TextRange(4)),
                releaseMicrophone = { microphoneReleases += 1 },
                stopDurableSession = { durableStops += 1 },
            )
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        val rejectedSession = fixture.platform.session
        fixture.platform.configured = false

        fixture.platform.listener.onError(ConversationDictationFailure.PermissionDenied)

        assertTrue(fixture.controller.state is ConversationDictationState.Starting)
        assertEquals(0L, fixture.controller.providerActivityRequestId)
        assertFalse(fixture.controller.ownsMicrophone)
        assertTrue(fixture.controller.hasDurableSession)
        assertTrue(rejectedSession.destroyed)
        assertEquals(1, fixture.platform.recognitionConfigurationChecks)
        fixture.scheduler.runDelay(500L)
        assertEquals(2, fixture.platform.sessions.size)
        assertTrue(fixture.controller.ownsMicrophone)

        fixture.platform.listener.onError(ConversationDictationFailure.PermissionDenied)

        assertEquals(
            ConversationDictationFailure.ProviderAccessRejected,
            (fixture.controller.state as ConversationDictationState.Failed).reason,
        )
        assertEquals(0L, fixture.controller.providerActivityRequestId)
        assertEquals(2, microphoneReleases)
        assertEquals(1, durableStops)
    }

    @Test
    fun completionDuringPermissionRetryPreservesProviderFailureWithoutDelivery() {
        listOf("stop", "paste", "send").forEach { action ->
            var sends = 0
            val fixture =
                fixture(
                    draft = TextFieldValue("Keep"),
                    sendTranscriptIfOriginUnchanged = {
                        sends += 1
                        true
                    },
                )
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            val stale = fixture.platform.listener
            stale.onError(ConversationDictationFailure.PermissionDenied)

            when (action) {
                "paste" -> fixture.controller.paste()
                "send" -> fixture.controller.send()
                else -> fixture.controller.stop()
            }
            fixture.scheduler.advanceBy(1_000L)
            stale.onReady()
            stale.onResult("late words")

            assertEquals(
                ConversationDictationFailure.ProviderAccessRejected,
                (fixture.controller.state as ConversationDictationState.Failed).reason,
            )
            assertEquals(1, fixture.platform.sessions.size)
            assertEquals(0, fixture.writes)
            assertEquals(0, sends)
            assertEquals("Keep", fixture.drafts.getValue(key()).text)
            assertFalse(fixture.controller.ownsMicrophone)
            assertFalse(fixture.controller.hasDurableSession)
        }
    }

    @Test
    fun fatalErrorAfterCompletionPreservesCauseInsteadOfNoSpeech() {
        listOf(ConversationDictationFailure.PermissionDenied, ConversationDictationFailure.Network).forEach { error ->
            val fixture = fixture(draft = TextFieldValue("Keep"))
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.controller.paste()
            fixture.platform.listener.onError(error)

            val expected =
                if (error == ConversationDictationFailure.PermissionDenied) {
                    ConversationDictationFailure.ProviderAccessRejected
                } else {
                    error
                }
            assertEquals(expected, (fixture.controller.state as ConversationDictationState.Failed).reason)
            assertEquals(0, fixture.writes)
            assertFalse(fixture.controller.ownsMicrophone)
            assertFalse(fixture.controller.hasDurableSession)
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
            val fixture = fixture(draft = TextFieldValue("Keep"))
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.platform.listener.onError(ConversationDictationFailure.PermissionDenied)
            fixture.scheduler.runDelay(500L)
            fixture.platform.microphoneAccessOverride = access
            fixture.platform.listener.onError(ConversationDictationFailure.PermissionDenied)

            assertEquals(expected, (fixture.controller.state as ConversationDictationState.Failed).reason)
            assertEquals(0, fixture.writes)
            assertFalse(fixture.controller.ownsMicrophone)
        }
    }

    @Test
    fun successfulRetryAndCancellationClearPriorProviderFailure() {
        val fixture = fixture(draft = TextFieldValue("Keep"))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onError(ConversationDictationFailure.PermissionDenied)
        fixture.scheduler.runDelay(500L)
        fixture.platform.listener.onReady()
        fixture.controller.paste()
        fixture.platform.listener.onResult(null)
        assertEquals(
            ConversationDictationFailure.NoSpeech,
            (fixture.controller.state as ConversationDictationState.Failed).reason,
        )

        fixture.controller.dismissFailure()
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onError(ConversationDictationFailure.PermissionDenied)
        fixture.controller.cancel()
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.controller.paste()
        fixture.platform.listener.onResult(null)
        assertEquals(
            ConversationDictationFailure.NoSpeech,
            (fixture.controller.state as ConversationDictationState.Failed).reason,
        )
    }

    @Test
    fun sendDuringFailedRecoveryKeepsRecoveredTextWithoutDispatching() {
        var sends = 0
        val fixture =
            fixture(
                draft = TextFieldValue("Keep"),
                sendTranscriptIfOriginUnchanged = {
                    sends += 1
                    true
                },
            )
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onResult("first segment")
        fixture.scheduler.advanceBy(500L)
        fixture.platform.listener.onError(ConversationDictationFailure.PermissionDenied)
        fixture.controller.send()

        assertEquals("first segment Keep", fixture.drafts.getValue(key()).text)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        assertEquals(0, sends)
        assertEquals(1, fixture.writes)
        assertFalse(fixture.controller.ownsMicrophone)
        assertFalse(fixture.controller.hasDurableSession)
    }

    @Test
    fun emptyRetryCompletionBeforeReadyPreservesOriginalProviderFailure() {
        listOf(false, true).forEach { errorCallback ->
            val fixture = fixture(draft = TextFieldValue("Keep"))
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.platform.listener.onError(ConversationDictationFailure.PermissionDenied)
            fixture.scheduler.runDelay(500L)
            fixture.controller.paste()
            if (errorCallback) {
                fixture.platform.listener.onError(ConversationDictationFailure.NoSpeech)
            } else {
                fixture.platform.listener.onResult(null)
            }

            assertEquals(
                ConversationDictationFailure.ProviderAccessRejected,
                (fixture.controller.state as ConversationDictationState.Failed).reason,
            )
            assertEquals(0, fixture.writes)
            assertFalse(fixture.controller.ownsMicrophone)
        }
    }

    @Test
    fun confirmedSilentRetryCompletionPreservesOriginalProviderFailure() {
        val fixture = fixture(draft = TextFieldValue("Keep"))
        fixture.platform.pendingCallerAudio = true
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onError(ConversationDictationFailure.PermissionDenied)
        fixture.scheduler.runDelay(500L)

        fixture.controller.paste()
        val silentRetrySession = fixture.platform.session
        silentRetrySession.callerAudioHasSpeech = false
        fixture.platform.pendingCallerAudio = false
        fixture.platform.listener.onResult(null)

        assertEquals(1, silentRetrySession.acknowledgedCallerAudio)
        assertEquals(
            ConversationDictationFailure.ProviderAccessRejected,
            (fixture.controller.state as ConversationDictationState.Failed).reason,
        )
        assertEquals(0, fixture.writes)
        assertEquals("Keep", fixture.drafts.getValue(key()).text)
        assertFalse(fixture.controller.ownsMicrophone)
    }

    @Test
    fun emptyDisconnectCompletionPreservesCauseWithoutSending() {
        val fixture = fixture(draft = TextFieldValue("Keep"))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onError(ConversationDictationFailure.ProviderDisconnected)
        fixture.controller.send()
        fixture.scheduler.advanceBy(1_000L)

        assertEquals(
            ConversationDictationFailure.ProviderDisconnected,
            (fixture.controller.state as ConversationDictationState.Failed).reason,
        )
        assertEquals(0, fixture.writes)
        assertEquals(1, fixture.platform.sessions.size)
        assertFalse(fixture.controller.ownsMicrophone)
    }

    @Test
    fun successfulRetryStillDeliversRecognizedTextOnce() {
        val fixture = fixture(draft = TextFieldValue("Keep", TextRange(4)))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onError(ConversationDictationFailure.PermissionDenied)
        fixture.scheduler.runDelay(500L)
        val recovered = fixture.platform.listener
        recovered.onReady()
        fixture.controller.paste()
        recovered.onResult("recovered words")
        recovered.onResult("duplicate")

        assertEquals("Keep recovered words", fixture.drafts.getValue(key()).text)
        assertEquals(1, fixture.writes)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        assertFalse(fixture.controller.ownsMicrophone)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun successfulRetryStillSendsRecognizedTextExactlyOnce() =
        runTest {
            var sends = 0
            val fixture =
                fixture(
                    draft = TextFieldValue("Keep"),
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = {
                        sends += 1
                        true
                    },
                )
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.platform.listener.onError(ConversationDictationFailure.PermissionDenied)
            fixture.scheduler.runDelay(500L)
            val recovered = fixture.platform.listener
            recovered.onReady()
            fixture.controller.send()
            recovered.onResult("recovered words")
            recovered.onResult("duplicate")
            advanceUntilIdle()

            assertEquals(1, sends)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
            assertFalse(fixture.controller.ownsMicrophone)
        }

    @Test
    fun providerRejectionAfterStopPreservesAccumulatedTextInTheDraft() {
        val fixture = fixture(draft = TextFieldValue("Keep"))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onResult("first segment")
        fixture.scheduler.advanceBy(500L)
        fixture.platform.listener.onBeginningOfSpeech()
        fixture.controller.paste()
        fixture.platform.listener.onError(ConversationDictationFailure.PermissionDenied)

        assertEquals("Keep first segment", fixture.drafts.getValue(key()).text)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        assertEquals(1, fixture.writes)
        assertFalse(fixture.controller.ownsMicrophone)
    }

    @Test
    fun rapidEmptyRetryExhaustionPreservesProviderFailureAndUsefulText() {
        listOf(false, true).forEach { withText ->
            val fixture = fixture(draft = TextFieldValue("Keep"))
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            if (withText) {
                fixture.platform.listener.onResult("first segment")
                fixture.scheduler.advanceBy(500L)
            }
            fixture.platform.listener.onError(ConversationDictationFailure.PermissionDenied)
            fixture.scheduler.runDelay(500L)
            repeat(2) {
                fixture.platform.listener.onError(ConversationDictationFailure.NoSpeech)
                fixture.scheduler.runDelay(500L)
            }
            fixture.platform.listener.onError(ConversationDictationFailure.NoSpeech)

            if (withText) {
                assertEquals("Keep first segment", fixture.drafts.getValue(key()).text)
                assertTrue(fixture.controller.state is ConversationDictationState.Idle)
            } else {
                assertEquals(
                    ConversationDictationFailure.ProviderAccessRejected,
                    (fixture.controller.state as ConversationDictationState.Failed).reason,
                )
            }
            assertEquals(if (withText) 1 else 0, fixture.writes)
            assertEquals(if (withText) "Keep first segment" else "Keep", fixture.drafts.getValue(key()).text)
            assertFalse(fixture.controller.ownsMicrophone)
            assertFalse(fixture.controller.hasDurableSession)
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
            val fixture = fixture(draft = TextFieldValue("Keep"))
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.platform.microphoneAccessOverride = access

            fixture.platform.listener.onError(ConversationDictationFailure.PermissionDenied)

            assertEquals(failure, (fixture.controller.state as ConversationDictationState.Failed).reason)
            assertEquals(0L, fixture.controller.providerActivityRequestId)
            assertFalse(fixture.controller.ownsMicrophone)
            assertFalse(fixture.controller.hasDurableSession)
            assertEquals("Keep", fixture.drafts.getValue(key()).text)
            assertEquals(0, fixture.writes)
        }
    }

    @Test
    fun providerActivityAlsoWaitsForTheSharedFirstUseDisclosure() {
        var accepted = false
        val controller =
            ConversationDictationController(
                platform = FakePlatform(hasPermission = false),
                readDraft = { _, _ -> ConversationDictationDraftSnapshot(TextFieldValue(""), 0) },
                writeDraft = { _, _, _, _ -> 0L },
                disclosureAccepted = { accepted },
                markDisclosureAccepted = { accepted = true },
            )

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
        cancelled.controller.requestProviderActivityStart(ACCOUNT, GROUP, cancelled.drafts.getValue(key()))
        cancelled.controller.beginProviderActivityLaunch(cancelled.controller.providerActivityRequestId)

        cancelled.controller.onProviderActivityCancelled()
        cancelled.controller.onProviderActivityResult("late")

        assertEquals("Keep", cancelled.drafts.getValue(key()).text)
        assertEquals(0, cancelled.writes)
        assertTrue(cancelled.controller.state is ConversationDictationState.Idle)

        val unavailable =
            fixture(
                draft = TextFieldValue("Keep"),
                platform = FakePlatform(activityAvailable = false),
            )
        unavailable.controller.requestProviderActivityStart(ACCOUNT, GROUP, unavailable.drafts.getValue(key()))

        assertEquals(
            ConversationDictationFailure.ProviderUnavailable,
            (unavailable.controller.state as ConversationDictationState.Failed).reason,
        )

        val empty = fixture(draft = TextFieldValue("Keep", TextRange(4)))
        empty.controller.requestProviderActivityStart(ACCOUNT, GROUP, empty.drafts.getValue(key()))
        empty.controller.beginProviderActivityLaunch(empty.controller.providerActivityRequestId)
        empty.controller.onProviderActivityResult("   ")
        assertEquals("Keep", empty.drafts.getValue(key()).text)
        assertEquals(
            ConversationDictationFailure.NoSpeech,
            (empty.controller.state as ConversationDictationState.Failed).reason,
        )
    }

    @Test
    fun providerActivityReadinessIsBoundedAndNeverAcquiresTheMicrophone() {
        val platform = FakePlatform(deferActivityReadiness = true)
        val events = mutableListOf<ConversationDictationReadinessEvent>()
        var microphoneAcquireCalls = 0
        val fixture =
            fixture(
                draft = TextFieldValue("Keep"),
                platform = platform,
                tryAcquireMicrophone = {
                    microphoneAcquireCalls += 1
                    true
                },
                onReadinessEvent = events::add,
            )

        fixture.controller.requestProviderActivityStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))

        assertTrue(fixture.controller.state is ConversationDictationState.CheckingProvider)
        assertEquals(0L, fixture.controller.providerActivityRequestId)
        assertEquals(0, microphoneAcquireCalls)
        assertFalse(fixture.controller.ownsMicrophone)
        assertEquals(ConversationDictationReadinessPhase.CheckingService, events.single().phase)

        fixture.scheduler.runLatest()

        assertEquals(
            ConversationDictationFailure.TimedOut,
            (fixture.controller.state as ConversationDictationState.Failed).reason,
        )
        assertEquals(ConversationDictationReadinessPhase.TimedOut, events.last().phase)
        assertTrue(platform.readinessCancelled)
        assertEquals(0, microphoneAcquireCalls)
    }

    @Test
    fun cancelledAndStaleProviderReadinessCallbacksCannotLaunch() {
        val platform = FakePlatform(deferActivityReadiness = true)
        val fixture = fixture(draft = TextFieldValue("Keep"), platform = platform)

        fixture.controller.requestProviderActivityStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        val staleCallback = platform.activityReadinessCallback
        fixture.controller.cancel()
        staleCallback(true)

        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        assertEquals(0L, fixture.controller.providerActivityRequestId)
        assertTrue(platform.readinessCancelled)
    }

    @Test
    fun providerReadinessTransitionsToLaunchExactlyOnce() {
        val platform = FakePlatform(deferActivityReadiness = true)
        val events = mutableListOf<ConversationDictationReadinessEvent>()
        val fixture =
            fixture(
                draft = TextFieldValue("Keep"),
                platform = platform,
                onReadinessEvent = events::add,
            )

        fixture.controller.requestProviderActivityStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        val callback = platform.activityReadinessCallback
        callback(true)
        callback(true)

        assertTrue(fixture.controller.state is ConversationDictationState.ProviderActivityRequired)
        assertEquals(1L, fixture.controller.providerActivityRequestId)
        assertEquals(
            listOf(
                ConversationDictationReadinessPhase.CheckingService,
                ConversationDictationReadinessPhase.ServiceReady,
            ),
            events.map { it.phase },
        )
        assertFalse(fixture.controller.ownsMicrophone)
    }

    @Test
    fun activeProviderActivityKeepsOneStableResultOwnerUntilItReturns() {
        val fixture = fixture(draft = TextFieldValue("Origin", TextRange(6)))
        fixture.controller.requestProviderActivityStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.controller.beginProviderActivityLaunch(fixture.controller.providerActivityRequestId)

        assertFalse(
            fixture.controller.requestStart(
                OTHER_ACCOUNT,
                OTHER_GROUP,
                TextFieldValue("Other"),
            ),
        )
        fixture.controller.onProviderActivityResult("result")

        assertEquals("Origin result", fixture.drafts.getValue(key()).text)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
    }

    @Test
    fun staleResultFromReplacedFailedSessionCannotOverwriteNewDraft() {
        val fixture = fixture(draft = TextFieldValue("One", TextRange(3)))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        val firstListener = fixture.platform.listener
        firstListener.onError(ConversationDictationFailure.Network)
        assertTrue(fixture.controller.state is ConversationDictationState.Failed)

        fixture.edit(key(), TextFieldValue("Two", TextRange(3)))
        fixture.controller.retry()
        fixture.scheduler.runDelay(500L)
        val secondListener = fixture.platform.listener
        firstListener.onResult("stale")
        fixture.controller.stop()
        secondListener.onResult("fresh")

        assertEquals("Two fresh", fixture.drafts.getValue(key()).text)
    }

    @Test
    fun concurrentPrefixAndSuffixEditsKeepAUniqueContextAnchor() {
        val fixture = fixture(draft = TextFieldValue("Hello brave world", TextRange(6, 11)))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onReady()
        fixture.edit(key(), TextFieldValue("Note: Hello brave world!", TextRange(24)))

        fixture.controller.stop()
        fixture.platform.listener.onResult("calm")

        assertEquals("Note: Hello calm world!", fixture.drafts.getValue(key()).text)
    }

    @Test
    fun incompatibleConcurrentEditAppendsAutomaticallyAndPreservesBothValues() {
        val fixture = fixture(draft = TextFieldValue("Original anchor", TextRange(8)))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onReady()
        fixture.edit(key(), TextFieldValue("Completely rewritten", TextRange(20)))

        fixture.controller.stop()
        fixture.platform.listener.onResult("dictated words")

        assertEquals("Completely rewritten dictated words", fixture.drafts.getValue(key()).text)
        assertEquals(1, fixture.writes)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
    }

    @Test
    fun duplicateSuccessIsIdempotent() {
        val fixture = fixture(draft = TextFieldValue("Hello", TextRange(5)))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        val listener = fixture.platform.listener

        fixture.controller.stop()
        listener.onResult("there")
        listener.onResult("again")

        assertEquals("Hello there", fixture.drafts.getValue(key()).text)
        assertEquals(1, fixture.writes)
    }

    /** Verifies that provider-final speech keeps the same logical session alive until Done is requested. */
    @Test
    fun providerFinalBeforeDoneStartsANewGenerationWithoutWriting() {
        var releases = 0
        val fixture =
            fixture(
                draft = TextFieldValue("Draft", TextRange(5)),
                releaseMicrophone = { releases += 1 },
            )
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        val firstListener = fixture.platform.listener
        val firstSession = fixture.platform.session

        firstListener.onResult("early segment")

        assertEquals("Draft", fixture.drafts.getValue(key()).text)
        assertEquals(0, fixture.writes)
        assertEquals(1, releases)
        assertTrue(firstSession.destroyed)
        fixture.scheduler.advanceBy(500L)
        assertEquals(2, fixture.platform.sessions.size)
        assertTrue(fixture.controller.state is ConversationDictationState.Starting)
        assertTrue(fixture.controller.ownsMicrophone)

        firstListener.onResult("stale duplicate")
        fixture.controller.stop()

        assertEquals("Draft early segment", fixture.drafts.getValue(key()).text)
        assertEquals(1, fixture.writes)
        assertEquals(2, releases)
    }

    /** Verifies that manual completion never treats an ordinary pause as implicit consent to finish. */
    @Test
    fun manualFinishIgnoresAPauseLongerThanTwoSeconds() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.platform.listener.onReady()

        fixture.scheduler.runThrough(2_500L)

        assertTrue(fixture.controller.state is ConversationDictationState.Listening)
        assertEquals(0, fixture.writes)
    }

    /** Verifies that each supported silence preference commits accumulated speech after its exact threshold. */
    @Test
    fun configuredSilenceThresholdsFinishAccumulatedSpeech() {
        listOf(3_000L, 5_000L, 10_000L).forEach { threshold ->
            val fixture =
                fixture(
                    draft = TextFieldValue(""),
                    finishAfterSilenceMillis = { threshold },
                )
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.platform.listener.onResult("finished after silence")

            fixture.scheduler.runDelay(threshold)

            assertEquals("finished after silence", fixture.drafts.getValue(key()).text)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        }
    }

    /** A short caller-audio utterance must endpoint before any provider-final text exists. */
    @Test
    fun configuredSilenceFinishesShortCallerAudioAndPastesItsFinalTail() {
        val platform =
            FakePlatform().apply {
                pendingCallerAudio = true
                capturedSilenceMillis = 0L
            }
        val fixture =
            fixture(
                draft = TextFieldValue(""),
                platform = platform,
                finishAfterSilenceMillis = { 3_000L },
            )
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))

        fixture.scheduler.advanceBy(2_999L)
        assertFalse(platform.session.stopped)
        platform.capturedSilenceMillis = 3_000L
        fixture.scheduler.advanceBy(1L)

        assertTrue(platform.session.stopped)
        assertTrue(fixture.controller.state is ConversationDictationState.Processing)
        assertEquals(0, fixture.writes)
        platform.pendingCallerAudio = false
        platform.listener.onResult("complete short tail")

        assertEquals("complete short tail", fixture.drafts.getValue(key()).text)
        assertEquals(1, fixture.writes)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
    }

    /** Automatic endpointing waits for real PCM speech instead of timing out from capture startup. */
    @Test
    fun configuredSilenceDoesNotFinishCallerAudioBeforeSpeech() {
        val platform =
            FakePlatform().apply {
                pendingCallerAudio = true
                capturedSilenceMillis = null
            }
        val fixture =
            fixture(
                draft = TextFieldValue(""),
                platform = platform,
                finishAfterSilenceMillis = { 3_000L },
            )
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))

        fixture.scheduler.advanceBy(9_000L)

        assertFalse(platform.session.stopped)
        assertTrue(fixture.controller.state is ConversationDictationState.Starting)
        assertEquals(0, fixture.writes)
    }

    /** Capture-side speech resets the configured interval even when provider callbacks lag. */
    @Test
    fun configuredSilenceRearmsFromResumedCallerAudioSpeech() {
        val platform =
            FakePlatform().apply {
                pendingCallerAudio = true
                capturedSilenceMillis = 0L
            }
        val fixture =
            fixture(
                draft = TextFieldValue(""),
                platform = platform,
                finishAfterSilenceMillis = { 3_000L },
            )
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.scheduler.advanceBy(2_500L)
        platform.capturedSilenceMillis = 0L

        fixture.scheduler.advanceBy(500L)
        assertFalse(platform.session.stopped)
        fixture.scheduler.advanceBy(2_999L)
        assertFalse(platform.session.stopped)
        platform.capturedSilenceMillis = 3_000L
        fixture.scheduler.advanceBy(1L)

        assertTrue(platform.session.stopped)
    }

    /** A delayed provider speech callback must keep using the current capture clock and cannot rearm after stop. */
    @Test
    fun configuredSilenceFencesLaggingProviderSpeechCallbacks() {
        val platform =
            FakePlatform().apply {
                pendingCallerAudio = true
                capturedSilenceMillis = 0L
            }
        val fixture =
            fixture(
                draft = TextFieldValue(""),
                platform = platform,
                finishAfterSilenceMillis = { 3_000L },
            )
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.scheduler.advanceBy(2_500L)
        platform.capturedSilenceMillis = 0L
        platform.listener.onBeginningOfSpeech()

        fixture.scheduler.advanceBy(2_999L)
        assertFalse(platform.session.stopped)
        platform.capturedSilenceMillis = 3_000L
        fixture.scheduler.advanceBy(1L)

        assertTrue(platform.session.stopped)
        val pendingAfterStop = fixture.scheduler.liveTaskCount()
        platform.listener.onBeginningOfSpeech()
        assertEquals(pendingAfterStop, fixture.scheduler.liveTaskCount())
    }

    /** The capture clock is logical-session state even when a replacement generation has no stream. */
    @Test
    fun configuredSilenceRetainsCallerAudioClockAcrossRecognizerGenerations() {
        val platform =
            FakePlatform().apply {
                pendingCallerAudio = true
                capturedSilenceMillis = 0L
            }
        val fixture =
            fixture(
                draft = TextFieldValue(""),
                platform = platform,
                finishAfterSilenceMillis = { 3_000L },
            )
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        platform.sessionCallerAudioOwnedOverride = false
        platform.listener.onResult("first chunk")
        fixture.scheduler.advanceBy(500L)
        assertEquals(2, platform.sessions.size)

        platform.capturedSilenceMillis = 3_000L
        fixture.scheduler.advanceBy(2_750L)

        assertTrue(platform.sessions.last().stopped)
        platform.pendingCallerAudio = false
        platform.listener.onResult("final tail")
        assertEquals("first chunk final tail", fixture.drafts.getValue(key()).text)
        assertEquals(1, fixture.writes)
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
            val platform =
                FakePlatform().apply {
                    pendingCallerAudio = true
                    capturedSilenceMillis = 0L
                }
            val fixture =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    platform = platform,
                    finishAfterSilenceMillis = { 3_000L },
                    silenceDeliveryMode = { ConversationDictationDeliveryMode.SendOnFinish },
                    targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        sent += request.payload
                        true
                    },
                )
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            platform.capturedSilenceMillis = 3_000L
            fixture.scheduler.advanceBy(3_000L)
            platform.pendingCallerAudio = false
            platform.listener.onResult("complete short tail")
            advanceUntilIdle()

            assertEquals(listOf("Draft complete short tail"), sent)
            assertEquals("", fixture.drafts.getValue(key()).text)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        }

    /** Automatic completion leaves the transcript in the draft unless silence was set to send. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun configuredSilenceLeavesItsTailInTheDraftWhenPasteIsChosen() =
        runTest {
            val sent = mutableListOf<String>()
            val platform =
                FakePlatform().apply {
                    pendingCallerAudio = true
                    capturedSilenceMillis = 0L
                }
            val fixture =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    platform = platform,
                    finishAfterSilenceMillis = { 3_000L },
                    silenceDeliveryMode = { ConversationDictationDeliveryMode.PasteIntoDraft },
                    targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        sent += request.payload
                        true
                    },
                )
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            platform.capturedSilenceMillis = 3_000L
            fixture.scheduler.advanceBy(3_000L)
            platform.pendingCallerAudio = false
            platform.listener.onResult("complete short tail")
            advanceUntilIdle()

            assertEquals("the default automatic choice must not send", emptyList<String>(), sent)
            assertEquals("Draft complete short tail", fixture.drafts.getValue(key()).text)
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
            val fixture =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    finishAfterSilenceMillis = { 3_000L },
                    silenceDeliveryMode = { ConversationDictationDeliveryMode.SendOnFinish },
                    targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        sent += request.payload
                        true
                    },
                )
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.controller.stop()
            fixture.platform.listener.onResult("ended by hand")
            advanceUntilIdle()

            assertEquals("Done must not inherit the silence setting", emptyList<String>(), sent)
            assertEquals("Draft ended by hand", fixture.drafts.getValue(key()).text)
        }

    /** An explicit Paste wins over a stored send choice for the same session. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun anExplicitPasteWinsOverAStoredSendChoice() =
        runTest {
            val sent = mutableListOf<String>()
            val fixture =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    finishAfterSilenceMillis = { 3_000L },
                    silenceDeliveryMode = { ConversationDictationDeliveryMode.SendOnFinish },
                    targetValidator = { _, _ -> ConversationDictationTargetValidation.Available },
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = { request ->
                        sent += request.payload
                        true
                    },
                )
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
            fixture.controller.paste()
            fixture.platform.listener.onResult("chosen by hand")
            advanceUntilIdle()

            assertEquals("a pressed Paste must win", emptyList<String>(), sent)
            assertEquals("Draft chosen by hand", fixture.drafts.getValue(key()).text)
        }

    /** Buffered live speech must not be mistaken for provider silence between 30-second chunks. */
    @Test
    fun bufferedSpeechDefersAutomaticFinishUntilCaptureIsQuietAndTailIsRecognized() {
        val platform =
            FakePlatform().apply {
                pendingCallerAudio = true
                capturedSilenceMillis = 0L
            }
        val fixture =
            fixture(
                draft = TextFieldValue(""),
                platform = platform,
                finishAfterSilenceMillis = { 3_000L },
            )
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        platform.listener.onResult("first chunk")
        fixture.scheduler.runDelay(500L)
        platform.listener.onReady()

        fixture.scheduler.runDelay(3_000L)

        assertEquals(0, fixture.writes)
        assertTrue(fixture.controller.state is ConversationDictationState.Listening)
        platform.capturedSilenceMillis = 3_000L
        fixture.scheduler.runDelay(3_000L)
        assertTrue(fixture.controller.state is ConversationDictationState.Processing)
        assertEquals(0, fixture.writes)
        platform.pendingCallerAudio = false
        platform.listener.onResult("last chunk")

        assertEquals("first chunk last chunk", fixture.drafts.getValue(key()).text)
        assertEquals(1, fixture.writes)
    }

    /** Verifies segment spacing, punctuation attachment, and repeated speech across generations. */
    @Test
    fun segmentAccumulatorPreservesPunctuationAndRepeatedSpeechAcrossGenerations() {
        assertEquals("Hello world", appendConversationDictationSegment("Hello ", "world"))
        assertEquals("你好。世界", appendConversationDictationSegment("你好", "。世界"))
        assertEquals("مرحبا؟", appendConversationDictationSegment("مرحبا", "؟"))
        assertEquals("مرحبا،العالم", appendConversationDictationSegment("مرحبا", "،العالم"))
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))

        fixture.platform.listener.onResult("Hello")
        fixture.scheduler.advanceBy(500L)
        assertEquals(2, fixture.platform.sessions.size)
        fixture.platform.listener.onResult("Hello")
        fixture.scheduler.advanceBy(500L)
        assertEquals(3, fixture.platform.sessions.size)
        fixture.platform.listener.onResult(",")
        fixture.scheduler.advanceBy(500L)
        fixture.platform.listener.onResult("world")
        fixture.scheduler.advanceBy(500L)
        fixture.platform.listener.onResult("world")
        fixture.controller.stop()

        assertEquals("Hello Hello, world world", fixture.drafts.getValue(key()).text)
        assertEquals(1, fixture.writes)
    }

    /** A duplicate callback from a completed generation is stale and must not append twice. */
    @Test
    fun staleDuplicateFinalFromCompletedGenerationIsIgnored() {
        val fixture = fixture(draft = TextFieldValue(""))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        val firstGeneration = fixture.platform.listener

        firstGeneration.onResult("Hello")
        fixture.scheduler.advanceBy(500L)
        assertEquals(2, fixture.platform.sessions.size)
        firstGeneration.onResult("Hello")
        fixture.controller.stop()

        assertEquals("Hello", fixture.drafts.getValue(key()).text)
    }
}
