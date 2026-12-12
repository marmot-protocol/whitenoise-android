package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Keeps Send and Paste delivering past silent final tails without ever dropping possible speech. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationFinalTailCoverageTest : ConversationDictationControllerHarness() {
    /** Focus loss after Send cannot change sealed speech, so the chosen Send still completes. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun focusInterruptionAfterSendStillSendsOnce() =
        runTest {
            val validation = CompletableDeferred<ConversationDictationTargetValidation>()
            var sends = 0
            val f = sendFixture(this, targetValidator = { _, _ -> validation.await() }, send = countSend { sends++ })
            f.start()
            runCurrent()
            f.controller.send()
            f.onResult("tail")
            runCurrent()
            f.controller.interruptForAudioFocusLoss()
            assertEquals("Draft", f.text)
            validation.complete(ConversationDictationTargetValidation.Available)
            advanceUntilIdle()
            assertEquals(1, sends)
            assertEquals("", f.text)
        }

    /** Automatic silence completion is no user choice, so focus loss still keeps the draft unsent. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun focusInterruptionDuringAutomaticSendNeverSends() =
        runTest {
            val sent = mutableListOf<String>()
            val platform = callerAudioPlatform(silenceMillis = 0L)
            val f =
                fixture(
                    draft = draftOf("Draft", atEnd = true),
                    platform = platform,
                    finishAfterSilenceMillis = { 3_000L },
                    silenceDeliveryMode = { ConversationDictationDeliveryMode.SendOnFinish },
                    targetValidator = AVAILABLE_TARGET,
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = recordPayloads(sent),
                )
            f.start()
            platform.capturedSilenceMillis = 3_000L
            f.scheduler.advanceBy(3_000L)
            assertTrue(f.isProcessing)
            f.controller.interruptForAudioFocusLoss()
            f.finishPending("late tail")
            advanceUntilIdle()
            assertEquals(emptyList<String>(), sent)
            assertEquals("Draft", f.text)
        }

    /** A failed final chunk blocks every automatic partial Send; Retry includes the recovered tail. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun fullyFedFinalNoMatchNeverSendsThePrefixAndRetryIncludesTheTail() =
        runTest {
            for (mode in listOf("explicit", "automatic", "paste")) {
                val sent = mutableListOf<String>()
                val f =
                    fixture(
                        finishAfterSilenceMillis = { if (mode == "automatic") 3_000L else null },
                        silenceDeliveryMode = { ConversationDictationDeliveryMode.SendOnFinish },
                        targetValidationScope = this,
                        sendTranscriptIfOriginUnchanged = recordPayloads(sent, claimDispatch = true),
                    )
                f.startPending()
                f.platform.tracksCallerAudioDisposal = true
                f.onResult("first")
                f.scheduler.runDelay(500L)
                when (mode) {
                    "automatic" -> {
                        f.platform.capturedSilenceMillis = 3_000L
                        f.scheduler.advanceBy(3_000L)
                    }
                    "explicit" -> f.controller.send()
                    else -> f.controller.paste()
                }
                val rejected = f.platform.session
                rejected.callerAudioFinalChunk = true
                val stale = f.platform.listener
                exhaustFinalNoMatch(f)
                advanceUntilIdle()
                val failed = f.assertFailed(retained = "first", expectedText = "first")
                assertTrue(failed.recognitionIncomplete)
                assertTrue(f.controller.canRetryRetainedAudio)
                assertTrue(f.platform.pendingCallerAudio)
                assertTrue(sent.isEmpty())
                assertEquals(0, rejected.acknowledgedCallerAudio)
                f.controller.onAppForegrounded()
                stale.onResult("stale tail")
                assertTrue(f.isFailed)
                f.controller.retry()
                f.scheduler.runDelay(50L)
                f.finishPending("recovered tail")
                advanceUntilIdle()
                assertTrue(sent.isEmpty())
                f.assertIdle("first recovered tail")
            }
        }

    /** Capture-side silence on the final chunk needs no retry, even before the provider was fully fed. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun silentFinalTailAfterSendDeliversOnFirstEmptyResult() =
        runTest {
            val sent = mutableListOf<String>()
            val f = sendFixture(this, draft = TextFieldValue(""), send = recordPayloads(sent, claimDispatch = true))
            f.startPending()
            if (f.platform.sessions.isEmpty()) f.scheduler.runDelay(500L)
            f.onResult("first")
            f.scheduler.runDelay(500L)
            f.controller.send()
            val tail = f.platform.session
            tail.callerAudioFinalChunk = true
            tail.callerAudioHasSpeech = false
            tail.callerAudioFeedComplete = false
            f.platform.pendingCallerAudio = false
            f.onError(ConversationDictationFailure.NoMatch)
            advanceUntilIdle()
            assertEquals(1, tail.acknowledgedCallerAudio)
            assertEquals(0, tail.retriedCallerAudioWithFollowingAudio)
            assertEquals(listOf("first"), sent)
            assertTrue(f.isIdle)
        }
}
