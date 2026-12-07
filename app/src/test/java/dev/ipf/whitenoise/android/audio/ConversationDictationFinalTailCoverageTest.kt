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
            val f =
                fixture(
                    draft = TextFieldValue("Draft", TextRange(5)),
                    targetValidationScope = this,
                    targetValidator = { _, _ -> validation.await() },
                    sendTranscriptIfOriginUnchanged = {
                        sends++
                        true
                    },
                )
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            runCurrent()
            f.controller.send()
            f.platform.listener.onResult("tail")
            runCurrent()
            f.controller.interruptForAudioFocusLoss()
            assertEquals("Draft", f.drafts.getValue(key()).text)
            validation.complete(ConversationDictationTargetValidation.Available)
            advanceUntilIdle()
            assertEquals(1, sends)
            assertEquals("", f.drafts.getValue(key()).text)
        }

    /** Automatic silence completion is no user choice, so focus loss still keeps the draft unsent. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun focusInterruptionDuringAutomaticSendNeverSends() =
        runTest {
            val sent = mutableListOf<String>()
            val platform =
                FakePlatform().apply {
                    pendingCallerAudio = true
                    capturedSilenceMillis = 0L
                }
            val f =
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
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            platform.capturedSilenceMillis = 3_000L
            f.scheduler.advanceBy(3_000L)
            // Automatic completion must already be finishing, or this would only cover the before-finish path.
            assertTrue(f.controller.state is ConversationDictationState.Processing)
            f.controller.interruptForAudioFocusLoss()
            platform.pendingCallerAudio = false
            platform.listener.onResult("late tail")
            advanceUntilIdle()
            assertEquals(emptyList<String>(), sent)
            assertEquals("Draft", f.drafts.getValue(key()).text)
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
                        draft = TextFieldValue(""),
                        finishAfterSilenceMillis = { if (mode == "automatic") 3_000L else null },
                        silenceDeliveryMode = { ConversationDictationDeliveryMode.SendOnFinish },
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
                val failed = f.controller.state as ConversationDictationState.Failed
                assertEquals("first", failed.retainedTranscript)
                assertTrue(failed.recognitionIncomplete)
                assertTrue(f.controller.canRetryRetainedAudio)
                assertTrue(f.platform.pendingCallerAudio)
                assertTrue(sent.isEmpty())
                assertEquals("first", f.drafts.getValue(key()).text)
                assertEquals(0, rejected.acknowledgedCallerAudio)
                f.controller.onAppForegrounded()
                stale.onResult("stale tail")
                assertTrue(f.controller.state is ConversationDictationState.Failed)
                f.controller.retry()
                f.scheduler.runDelay(50L)
                f.platform.pendingCallerAudio = false
                f.platform.listener.onResult("recovered tail")
                advanceUntilIdle()
                assertTrue(sent.isEmpty())
                assertEquals(
                    "first recovered tail",
                    f.drafts.getValue(key()).text,
                )
                assertTrue(f.controller.state is ConversationDictationState.Idle)
            }
        }

    /** Capture-side silence on the final chunk needs no retry, even before the provider was fully fed. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun silentFinalTailAfterSendDeliversOnFirstEmptyResult() =
        runTest {
            val sent = mutableListOf<String>()
            val f =
                fixture(
                    draft = TextFieldValue(""),
                    targetValidationScope = this,
                    sendTranscriptIfOriginUnchanged = {
                        it.beginDispatch().also { accepted -> if (accepted) sent += it.payload }
                    },
                )
            f.platform.pendingCallerAudio = true
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            if (f.platform.sessions.isEmpty()) f.scheduler.runDelay(500L)
            f.platform.listener.onResult("first")
            f.scheduler.runDelay(500L)
            f.controller.send()
            val tail = f.platform.session
            tail.callerAudioFinalChunk = true
            tail.callerAudioHasSpeech = false
            tail.callerAudioFeedComplete = false
            f.platform.pendingCallerAudio = false
            f.platform.listener.onError(ConversationDictationFailure.NoMatch)
            advanceUntilIdle()
            assertEquals(1, tail.acknowledgedCallerAudio)
            assertEquals(0, tail.retriedCallerAudioWithFollowingAudio)
            assertEquals(listOf("first"), sent)
            assertTrue(f.controller.state is ConversationDictationState.Idle)
        }
}
