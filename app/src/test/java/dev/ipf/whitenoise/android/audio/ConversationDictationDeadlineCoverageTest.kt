package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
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
import java.io.File

/** Keeps every generation timer behind the same drain-aware production policy. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationDeadlineCoverageTest : ConversationDictationControllerHarness() {
    /** Slow queued audio keeps the accepted Send across navigation and provider generations. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun slowCallerAudioSendSurvivesProcessingAndBackgrounding() =
        runTest {
            listOf(false, true).forEach { alreadyProcessing ->
                val sent = mutableListOf<Triple<String, String, String>>()
                val platform = FakePlatform().apply { pendingCallerAudio = true }
                val f =
                    fixture(
                        draft = TextFieldValue(""),
                        platform = platform,
                        targetValidationScope = this,
                        sendTranscriptIfOriginUnchanged = {
                            it.beginDispatch().also { accepted ->
                                if (accepted) {
                                    sent += Triple(it.accountRef, it.groupIdHex, it.payload)
                                    it.onPendingShown()
                                }
                            }
                        },
                    )
                val other = ACCOUNT to "other-chat"
                f.drafts[other] = TextFieldValue("untouched")
                f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
                platform.listener.onReady()
                if (alreadyProcessing) platform.listener.onEndOfSpeech()
                val processingSchedules = if (alreadyProcessing) 1 else 0
                assertEquals(processingSchedules, f.scheduler.scheduledTaskCount(20_000L))
                f.controller.send()
                assertEquals(1, f.scheduler.scheduledTaskCount(90_000L))
                assertEquals(processingSchedules, f.scheduler.scheduledTaskCount(20_000L))
                assertEquals(0, f.scheduler.liveTaskCount(20_000L))
                f.controller.onAppBackgrounded()
                f.edit(other, TextFieldValue("edited in another chat"))
                // Simulate a slow 30-second caller-audio chunk after the accepted Send.
                f.scheduler.advanceBy(30_000L)
                assertEquals(ConversationDictationDeliveryMode.SendOnFinish, f.controller.processingDeliveryMode)
                assertTrue(sent.isEmpty())
                assertEquals("", f.drafts.getValue(key()).text)
                platform.listener.onResult("first")
                f.scheduler.runDelay(50L)
                platform.listener.onReady()
                platform.listener.onEndOfSpeech()
                assertEquals(1, f.scheduler.scheduledTaskCount(90_000L))
                assertEquals(processingSchedules, f.scheduler.scheduledTaskCount(20_000L))
                assertEquals(0, f.scheduler.liveTaskCount(20_000L))
                f.scheduler.advanceBy(30_000L)
                assertTrue(sent.isEmpty())
                platform.pendingCallerAudio = false
                platform.listener.onResult("tail")
                advanceUntilIdle()
                assertEquals(listOf(Triple(ACCOUNT, GROUP, "first tail")), sent)
                assertEquals("edited in another chat", f.drafts.getValue(other).text)
                assertTrue(f.controller.state is ConversationDictationState.Idle)
            }
        }

    /** A provider-owned recording still has its ordinary bounded final-result wait. */
    @Test
    fun providerOwnedSendStillTimesOutAfterTwentySeconds() {
        val f = fixture(draft = TextFieldValue(""))
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        f.platform.listener.onReady()
        f.controller.send()
        assertEquals(1, f.scheduler.scheduledTaskCount(20_000L))
        assertEquals(1, f.scheduler.liveTaskCount(20_000L))
        assertEquals(0, f.scheduler.scheduledTaskCount(90_000L))
        f.scheduler.advanceBy(19_999L)
        assertTrue(f.controller.state is ConversationDictationState.Processing)
        f.scheduler.advanceBy(1L)
        val failed = f.controller.state as ConversationDictationState.Failed
        assertEquals(ConversationDictationFailure.TimedOut, failed.reason)
    }

    /** Keeps controller and generation timer routing behind the shared deadline policy. */
    @Test
    fun controllerRoutesGenerationAndDrainTimersThroughTheirSharedOwner() {
        val controller = conversationDictationControllerSource()
        val generation = source("ConversationDictationGenerationOwner.kt")
        assertTrue(controller.contains("recognitionDeadlines.armGeneration(sessionId, phase)"))
        assertTrue(controller.contains("recognitionDeadlines.beginCallerAudioDrain(sessionId)"))
        assertTrue(controller.contains("recognitionDeadlines.finishCallerAudioDrain(sessionId)"))
        assertTrue(controller.contains("ConversationDictationGenerationOwner(recognitionDeadlines::cancelGeneration)"))
        assertFalse(controller.contains("sessionTimeoutHandle"))
        assertFalse(generation.contains("ConversationDictationTimeoutHandle"))
    }

    /** Loads the production audio source from either supported test working directory. */
    private fun source(name: String): String =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/audio/$name"),
            File("app/src/main/java/dev/ipf/whitenoise/android/audio/$name"),
        ).firstOrNull { it.exists() }
            ?.readText()
            ?: error("Missing source file: $name")
}
