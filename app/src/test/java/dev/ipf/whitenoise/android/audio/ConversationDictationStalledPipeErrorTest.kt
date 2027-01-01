package dev.ipf.whitenoise.android.audio

import android.content.Context
import android.os.Bundle
import android.speech.SpeechRecognizer
import android.system.ErrnoException
import android.system.OsConstants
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
import java.util.concurrent.atomic.AtomicReference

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

    /** The error can also come while the app waits to try the write again, with or without any audio taken before. */
    @Test
    fun anErrorBetweenTwoWritesToAStalledPipeKeepsItsRequests() {
        val timeout = AFTER_TIMEOUT to ConversationDictationFailure.TimedOut
        val disconnect = AFTER_DISCONNECT to ConversationDictationFailure.ProviderDisconnected
        val errors =
            mapOf(
                SpeechRecognizer.ERROR_NO_MATCH to timeout,
                SpeechRecognizer.ERROR_SERVER_DISCONNECTED to disconnect,
            )
        for ((code, expected) in errors) {
            for (taken in listOf(0, 2)) {
                val take = Take(betweenWrites = true, taken = taken)
                take.assertGivesUp(expected.first, expected.second) {
                    take.reportError(code)
                    take.passStallLimit()
                    take.goOn.release()
                }
            }
        }
    }

    /** A service that gives up on audio it never read also closes the pipe. That adds no requests. */
    @Test
    fun noMatchCountsAsATimeoutWhenTheServiceClosesTheStalledPipe() {
        for (errorFirst in listOf(true, false)) {
            val take = Take(hangsUp = true)
            take.assertGivesUp(AFTER_TIMEOUT, ConversationDictationFailure.TimedOut) {
                take.stall(SpeechRecognizer.ERROR_NO_MATCH, errorFirst)
            }
        }
    }

    /** The close does not take requests away from a service that names its own fault either. */
    @Test
    fun aLostConnectionKeepsItsSevenRequestsWhenTheServiceClosesTheStalledPipe() {
        val take = Take(hangsUp = true)
        take.assertGivesUp(AFTER_DISCONNECT, ConversationDictationFailure.ProviderDisconnected) {
            take.stall(SpeechRecognizer.ERROR_SERVER_DISCONNECTED, errorFirst = true)
        }
    }

    /** Only the first terminal counts. An error after the result neither stops the recording nor adds requests. */
    @Test
    fun anErrorAfterTheResultOfAHalfReadRequestChangesNothing() {
        for (late in listOf(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE, SpeechRecognizer.ERROR_SERVER_DISCONNECTED)) {
            val take = Take(taken = 2)
            take.assertGivesUp(AFTER_TIMEOUT, ConversationDictationFailure.TimedOut) {
                take.reportResult("half")
                take.reportError(late)
                take.goOn.release()
            }
        }
    }

    /** A second error does not replace the first one either. */
    @Test
    fun aSecondErrorDoesNotReplaceTheFirst() {
        val take = Take()
        take.assertGivesUp(AFTER_DISCONNECT, ConversationDictationFailure.ProviderDisconnected) {
            take.reportError(SpeechRecognizer.ERROR_SERVER_DISCONNECTED)
            take.stall(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE, errorFirst = true)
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

    /**
     * One running recording with one phrase, which no request can read. Each request takes the first [taken] bytes. Its
     * second refused write waits for the test, or with [betweenWrites] the pause after that write. With [hangsUp] the
     * service has closed its end by then.
     */
    private inner class Take(
        private val betweenWrites: Boolean = false,
        private val taken: Int = 0,
        private val hangsUp: Boolean = false,
    ) {
        val scheduler = ConversationDictationControllerHarness.FakeTimeoutScheduler()

        /** Lets the write go on that the service keeps waiting. */
        val goOn = Semaphore(0)
        private val context = ApplicationProvider.getApplicationContext<Context>()
        private val clock = AtomicLong(0L)
        private val waiting = Semaphore(0)
        private val stalls = AtomicInteger(0)
        private val writes = AtomicInteger(0)

        /** The thread that made the refused write whose time is read next. */
        private val pausing = AtomicReference<Thread?>()
        private val recorder = DictationPhraseRecorder()
        private val phrase = DictationPhraseRecorder.PHRASE.size
        private val buffer = ConversationDictationAudioChunkBuffer(2L, phrase, maxBufferedBytes = phrase * 8)
        private val capture =
            ConversationDictationCallerAudio(
                device = recorder,
                buffer = buffer,
                pipeWriter = { _, _, _, _ -> refuse() },
                elapsedRealtime = ::now,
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

        /** Takes the first bytes and refuses the rest. The second refusal of each request waits. */
        private fun refuse(): Int {
            val write = writes.incrementAndGet() % (if (taken > 0) 3 else 2)
            when {
                write == 1 && taken > 0 -> return taken
                write != 0 -> Unit
                betweenWrites -> pausing.set(Thread.currentThread())
                else -> {
                    waiting.release()
                    goOn.acquire()
                    passStallLimit()
                    if (hangsUp) throw ErrnoException("write", OsConstants.EPIPE)
                }
            }
            return 0
        }

        /** The time, which the pause after a refused write reads before the limit passes. */
        private fun now(): Long {
            val time = clock.get()
            if (pausing.compareAndSet(Thread.currentThread(), null)) {
                waiting.release()
                goOn.acquire()
            }
            return time
        }

        /** The time of the pipe is up. */
        fun passStallLimit() = clock.addAndGet(CALLER_AUDIO_START_TIMEOUT_MILLIS)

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

        /** The speech service of the current request answers with [text]. */
        fun reportResult(text: String) =
            recognizer().triggerOnResults(
                Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(text)) },
            )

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
