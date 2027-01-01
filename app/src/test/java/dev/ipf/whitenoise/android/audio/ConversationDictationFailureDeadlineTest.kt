package dev.ipf.whitenoise.android.audio

import android.app.Application
import android.os.Bundle
import android.speech.SpeechRecognizer
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSpeechRecognizer
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A failure the provider reported in time is never replaced by a dictation deadline that passes while its cause is
 * looked up.
 *
 * The real controller and platform session run on Robolectric's virtual main-thread clock.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationFailureDeadlineTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val providers = OfflineSpeechProviderFixture(context).apply { installOffline() }
    private val answers = mutableListOf<CountDownLatch>()

    /** Lets providers that are still being asked finish. */
    @After
    fun finish() = answers.forEach(CountDownLatch::countDown)

    /** With no answer about its cause, the reported failure stands once the lookup's own limit has passed. */
    @Test
    fun aKnownFailureOutlivesEveryDeadline() {
        val reported =
            Deadline.entries.associateWith { deadline ->
                askProviderThatWaits()
                val controller = dictateUntilJustBefore(deadline)
                reportServerError()
                advance(OFFLINE_SPEECH_FAILURE_TIMEOUT_MILLIS)
                controller.failure()
            }

        assertEquals(Deadline.entries.associateWith { ConversationDictationFailure.ProviderUnavailable }, reported)
    }

    /** An answer that comes after the deadline, but within the lookup's own limit, still names the cause. */
    @Test
    fun anAnswerAfterTheDeadlineStillNamesTheCause() {
        val reported =
            Deadline.entries.associateWith { deadline ->
                val answer = askProviderThatWaits()
                val controller = dictateUntilJustBefore(deadline)
                reportServerError()
                advance(OFFLINE_SPEECH_FAILURE_TIMEOUT_MILLIS / 2)
                answer.countDown()
                awaitFailure(controller)
                controller.failure()
            }

        assertEquals(Deadline.entries.associateWith { ConversationDictationFailure.SpeechModelNeeded }, reported)
    }

    /** Cancelling while the cause is looked up ends the dictation quietly, and no failure follows. */
    @Test
    fun cancellingDuringTheLookupReportsNoFailure() {
        for (deadline in Deadline.entries) {
            askProviderThatWaits()
            val controller = dictateUntilJustBefore(deadline)
            reportServerError()
            advance(OFFLINE_SPEECH_FAILURE_TIMEOUT_MILLIS / 2)

            controller.cancel()
            advance(OFFLINE_SPEECH_FAILURE_TIMEOUT_MILLIS)

            assertEquals("$deadline", ConversationDictationState.Idle, controller.state)
        }
    }

    /** A provider that reports nothing still times out, exactly at each deadline. */
    @Test
    fun aSilentProviderStillTimesOut() {
        for (deadline in Deadline.entries) {
            val controller = dictateUntilJustBefore(deadline)
            assertFalse("$deadline", controller.state is ConversationDictationState.Failed)
            advance(1)

            assertEquals("$deadline", ConversationDictationFailure.TimedOut, controller.failure())
        }
    }

    /** The three timers that can end a dictation while the provider owns the request. */
    private enum class Deadline(
        val millis: Long,
    ) {
        Start(ConversationDictationController.STARTING_TIMEOUT_MILLIS),
        Processing(ConversationDictationController.PROCESSING_TIMEOUT_MILLIS),
        Drain(ConversationDictationController.CALLER_AUDIO_DRAIN_TIMEOUT_MILLIS),
    }

    /** Starts a dictation, brings it to the phase [deadline] bounds and stops one millisecond before it passes. */
    private fun dictateUntilJustBefore(deadline: Deadline): ConversationDictationController {
        ShadowSpeechRecognizer.reset()
        val controller = controller(recordingWaits = deadline == Deadline.Drain)
        controller.requestStart("account", "group", TextFieldValue(""))
        advance(0)
        if (deadline != Deadline.Start) {
            recognizer().triggerOnReadyForSpeech(Bundle())
            advance(0)
            controller.paste()
        }
        advance(deadline.millis - 1)
        return controller
    }

    /** A controller over real platform sessions. [recordingWaits] keeps sealed audio pending, which arms the drain. */
    private fun controller(recordingWaits: Boolean) =
        ConversationDictationController(
            platform = SessionPlatform(context, recordingWaits),
            readDraft = { _, _ -> ConversationDictationDraftSnapshot(TextFieldValue(""), 0L) },
            writeDraft = { _, _, revision, _ -> revision + 1 },
            providerDisclosureAccepted = { true },
        )

    /** Publishes a missing model as the provider's latest failure, and returns what lets it answer. */
    private fun askProviderThatWaits(): CountDownLatch {
        val answer = CountDownLatch(1).also(answers::add)
        providers.publishFailures(FakeSpeechFailureProvider("no_model") { answer.await(30, TimeUnit.SECONDS) })
        return answer
    }

    /** Ends the provider's request with the coarse error that needs explaining. */
    private fun reportServerError() {
        recognizer().triggerOnError(SpeechRecognizer.ERROR_SERVER)
        advance(0)
    }

    /** The recognizer of the current request. */
    private fun recognizer() = shadowOf(checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer()))

    /** Why the dictation failed. */
    private fun ConversationDictationController.failure() = (state as? ConversationDictationState.Failed)?.reason

    /** Moves the main thread's virtual clock. */
    private fun advance(millis: Long) = shadowOf(context.mainLooper).idleFor(Duration.ofMillis(millis))

    /** Runs the main thread, without moving its clock, until the provider's own thread has answered. */
    private fun awaitFailure(controller: ConversationDictationController) {
        val giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (controller.state !is ConversationDictationState.Failed) {
            assertTrue("the provider's answer arrived", System.nanoTime() < giveUp)
            advance(0)
            Thread.yield()
        }
    }

    /** Opens the production session for the verified provider, which records for itself. */
    private class SessionPlatform(
        private val context: Application,
        private val recordingWaits: Boolean,
    ) : ConversationDictationPlatform {
        /** Dictation may record. */
        override fun hasRecordAudioPermission(): Boolean = true

        /** The verified provider is installed. */
        override fun recognitionAvailable(): Boolean = true

        /** Reports sealed audio that no request has claimed. */
        override fun callerAudioHasPending(): Boolean = recordingWaits

        /** The recorder behind the sealed audio has already closed. */
        override fun finishCallerAudioCapture(onClosed: () -> Unit): Boolean {
            if (recordingWaits) onClosed()
            return recordingWaits
        }

        /** Creates the real session, alone with the provider. */
        @Suppress("ktlint:standard:function-signature") // One line would pass 120 columns.
        override fun createSession(
            listener: ConversationDictationRecognitionListener,
        ): ConversationDictationRecognitionSession =
            AndroidConversationDictationPlatformSession(
                recognizer = SpeechRecognizer.createSpeechRecognizer(context, offlineSpeechRecognitionService),
                callerAudio = null,
                listener = listener,
                offline = OfflineSpeechSession(context, { arrayListOf() }, OfflineSpeechRequests()),
                providerIsCurrent = { true },
            )
    }
}
