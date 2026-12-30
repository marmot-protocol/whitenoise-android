package dev.ipf.whitenoise.android.audio

import android.os.Looper
import android.system.ErrnoException
import android.system.OsConstants
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicLong

/**
 * A speech service can be ready and then never read its audio. That is no answer, so a running recording asks it as
 * often as after a timeout. Uses the real recorder owner, buffer and stream.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationStalledPipeTest {
    private val takes = mutableListOf<Take>()

    /** Ends the threads of the recorders and the streams. */
    @After
    fun tearDown() = takes.forEach { it.end() }

    /** Two more requests follow. Then the recording ends visibly, and Retry recognizes all of it. */
    @Test
    fun aServiceThatStopsReadingGetsTwoMoreRequests() {
        val take = Take()
        take.write = { _ ->
            take.clock.addAndGet(PIPE_WAIT_STEP_MILLIS)
            0
        }
        take.start()

        take.assertGivesUp(listOf(500L, 1_000L), ConversationDictationFailure.TimedOut)
        take.assertRetryRecognizesEverything()
    }

    /** A pipe that really broke means that the service went away, which keeps all seven waits. */
    @Test
    fun aServiceThatWentAwayGetsSevenMoreRequests() {
        val take = Take()
        take.write = { _ -> throw ErrnoException("write", OsConstants.EPIPE) }
        take.start()

        take.assertGivesUp(
            listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L, 15_000L, 30_000L),
            ConversationDictationFailure.ProviderDisconnected,
        )
        take.assertRetryRecognizesEverything()
    }

    /** One running recording whose audio goes through [write]. */
    private inner class Take {
        val clock = AtomicLong(0L)

        /** Takes that many bytes from the pipe, or fails as Android does. */
        @Volatile
        var write: (Int) -> Int = { it }
        private val recorder = DictationPhraseRecorder()
        private val scheduler = ConversationDictationControllerHarness.FakeTimeoutScheduler()
        private val phrase = DictationPhraseRecorder.PHRASE.size
        private val buffer = ConversationDictationAudioChunkBuffer(2L, phrase, maxBufferedBytes = phrase * 8)
        private val capture =
            ConversationDictationCallerAudio(
                device = recorder,
                buffer = buffer,
                pipeWriter = { _, _, _, length -> write(length) },
                elapsedRealtime = clock::get,
            )
        private val owner = ConversationDictationCaptureOwner { capture }
        private var requests = 0
        private var draft = TextFieldValue()
        private var session: DictationStreamSession? = null
        private val controller =
            ConversationDictationController(
                platform =
                    DictationRecorderPlatform(owner) {
                        session = it
                        requests += 1
                    },
                readDraft = { _, _ -> ConversationDictationDraftSnapshot(draft, 0L) },
                writeDraft = { _, _, _, value ->
                    draft = value
                    0L
                },
                providerDisclosureAccepted = { true },
                markProviderDisclosureAccepted = {},
                elapsedRealtime = scheduler::now,
                scheduleTimeout = scheduler::schedule,
            )

        init {
            takes += this
        }

        /** Starts the recording and says one phrase. */
        fun start() {
            controller.requestStart("a", "chat", TextFieldValue(""))
            recorder.say()
            recorder.awaitHeard()
        }

        /** Every request fails, one more follows each of [waits], and after the last the recording ends as [reason]. */
        fun assertGivesUp(
            waits: List<Long>,
            reason: ConversationDictationFailure,
        ) {
            for ((failed, wait) in waits.withIndex()) {
                awaitOnMain { requests > failed && controller.generation.activeId == null }
                assertEquals(failed + 1, requests)
                assertTrue("${controller.state}", controller.state is ConversationDictationState.Listening)
                scheduler.advanceBy(wait)
            }
            awaitOnMain { controller.state is ConversationDictationState.Failed }
            assertEquals(waits.size + 1, requests)
            assertEquals(reason, (controller.state as ConversationDictationState.Failed).reason)
        }

        /** The service reads again: Retry gives it both phrases, the one said after the end of the requests too. */
        fun assertRetryRecognizesEverything() {
            recorder.say()
            awaitCondition { capture.closed }
            assertEquals(phrase * 2, buffer.bufferedBytes)
            write = { it }

            controller.retry()
            for (text in listOf("one", "two")) {
                scheduler.advanceBy(RESTART_MILLIS)
                awaitOnMain { session?.stream?.fullyFed() == true }
                checkNotNull(session).also { session = null }.listener.onResult(text)
            }

            assertEquals("one two", draft.text)
            assertEquals(0, buffer.bufferedBytes)
        }

        /** Ends the threads. */
        fun end() {
            recorder.say()
            capture.discard {}
        }

        /** Runs the main thread until [condition] holds. */
        private fun awaitOnMain(condition: () -> Boolean) =
            awaitCondition("${controller.state} after $requests requests") {
                shadowOf(Looper.getMainLooper()).idle()
                condition()
            }
    }

    private companion object {
        /** What one refused write adds to the clock. The stream waits 30 s for a service that does not read. */
        const val PIPE_WAIT_STEP_MILLIS = 10_000L

        /** The longest wait before a request that follows Retry or an answer. */
        const val RESTART_MILLIS = 1_000L
    }
}
