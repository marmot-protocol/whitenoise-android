package dev.ipf.whitenoise.android.audio

import android.app.Application
import android.content.Intent
import android.speech.SpeechRecognizer
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * A voice note's recognition deadline ends only the wait for an outcome, never the explanation of a known one.
 *
 * Every deadline runs on Robolectric's virtual main-thread clock.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AttachmentFailureDeadlineTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val providers = OfflineSpeechProviderFixture(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val terminal = CompletableDeferred<String>()
    private val answer = CountDownLatch(1)
    private var outcome: Result<String>? = null

    /** Lets a provider that is still being asked finish, and stops whatever a failed assertion left running. */
    @After
    fun finish() {
        answer.countDown()
        scope.cancel()
    }

    /** With no answer about its cause, a failure that arrived in time stands after the deadline has passed. */
    @Test
    fun aFailureJustBeforeTheDeadlineIsNotATimeout() {
        askProviderThatWaits("input_failed")
        recognizeUntilJustBeforeTheDeadline()
        terminal.completeExceptionally(rejected(SpeechRecognizer.ERROR_AUDIO, AttachmentSpeechFailure.AUDIO_REJECTED))

        advance(OFFLINE_SPEECH_FAILURE_TIMEOUT_MILLIS - 1)
        assertNull("the lookup keeps its own limit", outcome)
        assertTrue("the request is still open while it is explained", anotherRequestIsContested())
        advance(1)

        assertEquals(AttachmentSpeechFailure.AUDIO_REJECTED, failure())
        assertFalse("the request is closed", anotherRequestIsContested())
    }

    /** An answer that comes after the deadline, but within the lookup's own limit, still names the cause. */
    @Test
    fun anAnswerAfterTheDeadlineStillNamesTheCause() {
        askProviderThatWaits("no_model")
        recognizeUntilJustBeforeTheDeadline()
        val coarse = rejected(SpeechRecognizer.ERROR_SERVER, AttachmentSpeechFailure.RECOGNITION_FAILED)
        terminal.completeExceptionally(coarse)
        advance(OFFLINE_SPEECH_FAILURE_TIMEOUT_MILLIS / 2)
        assertNull(outcome)

        answer.countDown()
        awaitOutcome()

        assertEquals(AttachmentSpeechFailure.MODEL_NEEDED, failure())
    }

    /** An outcome from another thread that lands together with the deadline is still the outcome. */
    @Test
    fun anOutcomeThatArrivesWithTheDeadlineStands() {
        recognizeUntilJustBeforeTheDeadline()
        ShadowSystemClock.advanceBy(Duration.ofMillis(1))
        thread { terminal.complete("words") }.join()
        advance(0)

        assertEquals("words", outcome?.getOrNull())
    }

    /** A caller that gives up during the lookup is cancelled, and never told that its voice note failed. */
    @Test
    fun aCallerCancelledDuringTheLookupIsNotAFailure() {
        askProviderThatWaits("input_failed")
        recognizeUntilJustBeforeTheDeadline()
        terminal.completeExceptionally(rejected(SpeechRecognizer.ERROR_AUDIO, AttachmentSpeechFailure.AUDIO_REJECTED))
        advance(OFFLINE_SPEECH_FAILURE_TIMEOUT_MILLIS / 2)
        assertNull(outcome)

        scope.cancel()
        advance(OFFLINE_SPEECH_FAILURE_TIMEOUT_MILLIS)

        val end = outcome?.exceptionOrNull()
        assertTrue("ended with $end", end is CancellationException)
        assertFalse("the request is closed", anotherRequestIsContested())
    }

    /** A recognizer that never answers is a timeout, exactly at the deadline and without asking for a cause. */
    @Test
    fun aSilentRecognizerStillTimesOut() {
        val provider = askProviderThatWaits("no_model")
        recognizeUntilJustBeforeTheDeadline()
        assertNull(outcome)
        advance(1)

        assertEquals(AttachmentSpeechFailure.TIMEOUT, failure())
        assertTrue(provider.queries.isEmpty())
    }

    /** Installs the verified provider, whose answer about its latest failure waits for [answer]. */
    private fun askProviderThatWaits(reason: String): FakeSpeechFailureProvider {
        providers.installOffline()
        return FakeSpeechFailureProvider(reason) { answer.await(30, TimeUnit.SECONDS) }.also(providers::publishFailures)
    }

    /** Sends one request and stops one millisecond before its deadline. */
    private fun recognizeUntilJustBeforeTheDeadline() {
        scope.launch {
            outcome = runCatching { awaitAttachmentResult(context, LIMIT_MILLIS, terminal, { Intent() }) {} }
        }
        advance(LIMIT_MILLIS - 1)
    }

    /** Android's [code] as the recognition listener reports it, with the [failure] it means on its own. */
    private fun rejected(
        code: Int,
        failure: AttachmentSpeechFailure,
    ) = AttachmentSpeechException(failure, recognizerError = code)

    /** Whether the provider still has a request of ours open, which a new one would then share its record with. */
    private fun anotherRequestIsContested(): Boolean {
        val probe = OfflineSpeechRequests.process.begin()
        OfflineSpeechRequests.process.end(probe)
        return probe.contested
    }

    /** Why the recognition failed. */
    private fun failure() = (outcome?.exceptionOrNull() as? AttachmentSpeechException)?.failure

    /** Moves the main thread's virtual clock. */
    private fun advance(millis: Long) = shadowOf(context.mainLooper).idleFor(Duration.ofMillis(millis))

    /** Runs the main thread, without moving its clock, until the provider's own thread has answered. */
    private fun awaitOutcome() {
        val giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (outcome == null) {
            assertTrue("the provider's answer arrived", System.nanoTime() < giveUp)
            shadowOf(context.mainLooper).idle()
            Thread.yield()
        }
    }

    private companion object {
        /** Longer than the lookup's own limit, so the two cannot be confused. */
        const val LIMIT_MILLIS = 60_000L
    }
}
