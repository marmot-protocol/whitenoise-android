package dev.ipf.whitenoise.android.audio

import android.content.Context
import android.os.Bundle
import android.speech.SpeechRecognizer
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSpeechRecognizer
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * The speech service reports an error at the moment its time runs out, while it still has not read all the audio of a
 * running recording. Uses the real recognizer session, recorder owner, buffer and stream.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationStalledPipeErrorTest {
    private val takes = mutableListOf<Take>()

    /** Ends the threads of the recorders and the streams. */
    @After
    fun tearDown() = takes.forEach { it.end() }

    /** "No match" for audio that was never read proves nothing, so the service gets the two requests of a timeout. */
    @Test
    fun noMatchBesideAStalledPipeCountsAsATimeout() {
        for (errorFirst in listOf(true, false)) {
            val take = Take()
            take.assertGivesUp(AFTER_TIMEOUT, ConversationDictationFailure.TimedOut) {
                take.stall(SpeechRecognizer.ERROR_NO_MATCH, errorFirst)
            }
        }
    }

    /** A service that names its own fault keeps the seven requests of that fault. */
    @Test
    fun aLostConnectionBesideAStalledPipeKeepsItsSevenRequests() {
        for (errorFirst in listOf(true, false)) {
            val take = Take()
            take.assertGivesUp(AFTER_DISCONNECT, ConversationDictationFailure.ProviderDisconnected) {
                take.stall(SpeechRecognizer.ERROR_SERVER_DISCONNECTED, errorFirst)
            }
        }
    }

    /** The time limit for an answer can pass before the pipe counts as stalled. */
    @Test
    fun noMatchBeforeTheAnswerLimitCountsAsATimeout() {
        val take = Take()
        take.assertGivesUp(AFTER_TIMEOUT, ConversationDictationFailure.TimedOut) {
            take.reportError(SpeechRecognizer.ERROR_NO_MATCH)
            take.scheduler.advanceBy(ANSWER_LIMIT_MILLIS)
            take.goOn.release()
        }
    }

    /** One running recording with one phrase, which no request can read. */
    private inner class Take {
        val scheduler = ConversationDictationControllerHarness.FakeTimeoutScheduler()

        /** Lets the write go on that the service keeps waiting. */
        val goOn = Semaphore(0)
        private val context = ApplicationProvider.getApplicationContext<Context>()
        private val clock = AtomicLong(0L)
        private val waiting = Semaphore(0)
        private val stalls = AtomicInteger(0)
        private val writes = AtomicInteger(0)
        private val recorder = DictationPhraseRecorder()
        private val phrase = DictationPhraseRecorder.PHRASE.size
        private val buffer = ConversationDictationAudioChunkBuffer(2L, phrase, maxBufferedBytes = phrase * 8)
        private val capture =
            ConversationDictationCallerAudio(
                device = recorder,
                buffer = buffer,
                pipeWriter = { _, _, _, _ -> refuse() },
                elapsedRealtime = clock::get,
            )
        private val owner = ConversationDictationCaptureOwner { capture }
        private val controller =
            ConversationDictationController(
                platform = RecognizerPlatform(DictationRecorderPlatform(owner) {}),
                readDraft = { _, _ -> ConversationDictationDraftSnapshot(TextFieldValue(), 0L) },
                writeDraft = { _, _, _, _ -> 0L },
                providerDisclosureAccepted = { true },
                markProviderDisclosureAccepted = {},
                elapsedRealtime = scheduler::now,
                scheduleTimeout = scheduler::schedule,
            )

        init {
            takes += this
            controller.requestStart("a", "chat", TextFieldValue(""))
            recorder.say()
        }

        /** Takes no audio. The second write of each request waits, and then the time of the pipe is up. */
        private fun refuse(): Int {
            if (writes.incrementAndGet() % 2 == 0) {
                waiting.release()
                goOn.acquire()
                clock.addAndGet(CALLER_AUDIO_START_TIMEOUT_MILLIS)
            }
            return 0
        }

        /** The service reports [code] just before or just after its pipe counts as stalled. */
        fun stall(
            code: Int,
            errorFirst: Boolean,
        ) {
            if (errorFirst) reportError(code)
            val before = stalls.get()
            goOn.release()
            if (!errorFirst) {
                awaitCondition { stalls.get() > before }
                reportError(code)
            }
        }

        /** The speech service of the current request reports [code]. */
        fun reportError(code: Int) = recognizer().triggerOnError(code)

        /** Every request ends by [end], one more follows each of [waits], and then the recording ends as [reason]. */
        fun assertGivesUp(
            waits: List<Long>,
            reason: ConversationDictationFailure,
            end: () -> Unit,
        ) {
            for (wait in waits + null) {
                awaitOnMain { waiting.tryAcquire() }
                recognizer().triggerOnReadyForSpeech(Bundle())
                end()
                awaitOnMain { controller.generation.activeId == null }
                if (wait != null) {
                    assertTrue("${controller.state}", controller.state is ConversationDictationState.Listening)
                    scheduler.advanceBy(wait)
                }
            }
            assertEquals(reason, (controller.state as? ConversationDictationState.Failed)?.reason)
            assertEquals(phrase, buffer.bufferedBytes)
        }

        /** Ends the threads. */
        fun end() {
            goOn.release(writes.get())
            recorder.say()
            capture.discard {}
        }

        private fun recognizer() = shadowOf(checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer()))

        /** Runs the main thread until [condition] holds. */
        private fun awaitOnMain(condition: () -> Boolean) =
            awaitCondition("${controller.state}") {
                shadowOf(context.mainLooper).idle()
                condition()
            }

        /** Attaches a request of the real recognizer class as the app does, and notes when its pipe stalled. */
        private fun ask(listener: ConversationDictationRecognitionListener): ConversationDictationRecognitionSession {
            val acquired = checkNotNull(owner.acquire())
            val report = mainThreadDictationCallerAudioFailure(listener, acquired::acknowledgeFailure)
            val stream =
                acquired.openProviderStream(
                    onFailure = {
                        report(it)
                        if (it == ConversationDictationCallerAudioFailure.PipeStalled) stalls.incrementAndGet()
                    },
                    contextEdges = null,
                )
            return AndroidConversationDictationPlatformSession(
                recognizer = SpeechRecognizer.createSpeechRecognizer(context, offlineSpeechRecognitionService),
                callerAudio = checkNotNull(stream),
                listener = listener,
                offline = null,
                providerIsCurrent = { true },
            )
        }

        /** The real recorder behind real requests. */
        private inner class RecognizerPlatform(
            recorder: DictationRecorderPlatform,
        ) : ConversationDictationPlatform by recorder {
            override fun createSession(listener: ConversationDictationRecognitionListener) = ask(listener)

            override fun createSession(
                target: ConversationDictationTarget,
                listener: ConversationDictationRecognitionListener,
            ) = ask(listener)
        }
    }

    private companion object {
        val AFTER_TIMEOUT = listOf(500L, 1_000L)
        val AFTER_DISCONNECT = listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L, 15_000L, 30_000L)

        /** How long a ready service may take to answer while the recording goes on. */
        const val ANSWER_LIMIT_MILLIS = 390_000L
    }
}
