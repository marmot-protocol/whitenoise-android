package dev.ipf.whitenoise.android.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** How long a started start cue is waited for, on outputs that are slow in one way or another. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MicrophoneStartCueWaitTest {
    /**
     * A mixer that takes the last frame late leaves the route its whole latency: the wait runs past the mixer's own
     * limit and ends only when the route has had its time.
     */
    @Test
    fun slowMixerDoesNotShortenTheRoutesLatency() {
        val wait = wait(latencyMillis = 300L)

        assertFalse(wait.over(nowMillis = PLAYING_AT + 449L, framesTaken = TONE_FRAMES - 1, output = ::noTimestamp))
        assertFalse(wait.over(nowMillis = PLAYING_AT + 450L, framesTaken = TONE_FRAMES, output = ::noTimestamp))
        assertFalse(wait.over(nowMillis = PLAYING_AT + 500L, framesTaken = TONE_FRAMES, output = ::noTimestamp))
        assertFalse(wait.over(nowMillis = PLAYING_AT + 749L, framesTaken = TONE_FRAMES, output = ::noTimestamp))
        assertTrue(wait.over(nowMillis = PLAYING_AT + 750L, framesTaken = TONE_FRAMES, output = ::noTimestamp))
        assertFalse("the whole tone was played", wait.cutOff)
    }

    /**
     * A stopped tone is paused at once, but what the mixer already took still plays for the route's latency, so the
     * capture stays silenced for that and the room's tail before the next capture may hear it.
     */
    @Test
    fun stoppedToneStaysSilencedWhileWhatTheMixerTookStillPlays() {
        val wait = wait(latencyMillis = 300L)

        val tail = AndroidMicrophoneStartCue.OUTPUT_TAIL_MILLIS
        assertEquals(300L + tail, wait.tailMillis(stopped = true, nowMillis = PLAYING_AT))
        assertEquals(tail, wait.tailMillis(stopped = false, nowMillis = PLAYING_AT))
    }

    /**
     * A tone the mixer has not taken when its limit ends is cut off, and the part it did take is still given the
     * route's latency before the wait ends.
     */
    @Test
    fun toneTheMixerDoesNotTakeInTimeIsCutOffAndItsPlayedPartWaitedFor() {
        val wait = wait(latencyMillis = 300L)

        assertFalse(wait.over(nowMillis = PLAYING_AT + 499L, framesTaken = 1_000, output = ::noTimestamp))
        assertFalse(wait.cutOff)
        assertFalse(wait.over(nowMillis = PLAYING_AT + 500L, framesTaken = 1_000, output = ::noTimestamp))
        assertTrue(wait.cutOff)
        // Frames the paused track reports later change nothing: the tone stays cut off.
        assertFalse(wait.over(nowMillis = PLAYING_AT + 799L, framesTaken = TONE_FRAMES, output = ::noTimestamp))
        assertTrue(wait.over(nowMillis = PLAYING_AT + 800L, framesTaken = TONE_FRAMES, output = ::noTimestamp))
        assertTrue(wait.cutOff)
    }

    /** A second recording keeps speech immediately after the original output deadline and the input allowance. */
    @Test
    fun stoppingDuringPresentationDoesNotMaskTheNextRecording() {
        val wait = wait(latencyMillis = 300L)
        val window = MicrophoneStartCueWindow()
        window.open(PLAYING_AT)
        val mixedAt = PLAYING_AT + 80L
        val stoppedAt = mixedAt + 250L
        assertFalse(wait.over(mixedAt, TONE_FRAMES, ::noTimestamp))
        assertFalse(wait.over(stoppedAt, TONE_FRAMES, ::noTimestamp))
        window.close(stoppedAt + wait.tailMillis(stopped = true, nowMillis = stoppedAt))

        val speechAt =
            mixedAt + 300L + AndroidMicrophoneStartCue.OUTPUT_TAIL_MILLIS +
                MicrophoneStartCueWindow.INPUT_DELAY_ALLOWANCE_MILLIS
        val samples = ShortArray(32) { 42 }
        assertEquals(16, window.silence(samples, samples.size, speechAt + 1L, 16_000))
        assertEquals(0, samples[15].toInt())
        assertEquals(42, samples[16].toInt())
    }

    /** An output whose timestamps never reach the tone's end is waited for up to the presentation limit only. */
    @Test
    fun outputThatNeverReportsTheEndIsGivenUpAtThePresentationLimit() {
        val wait = wait(latencyMillis = 60L)
        val limit = AndroidMicrophoneStartCue.PRESENTATION_LIMIT_MILLIS

        assertFalse(wait.over(nowMillis = PLAYING_AT + 100L, framesTaken = TONE_FRAMES, output = ::stuckTimestamp))
        assertFalse(wait.over(PLAYING_AT + 100L + limit - 1L, framesTaken = TONE_FRAMES, output = ::stuckTimestamp))
        assertTrue(wait.over(PLAYING_AT + 100L + limit, framesTaken = TONE_FRAMES, output = ::stuckTimestamp))
        assertFalse(wait.cutOff)
    }

    /** An output that reports the tone's last frame as presented ends the wait at once. */
    @Test
    fun outputThatReportsTheEndEndsTheWait() {
        val wait = wait(latencyMillis = 300L)

        val reportsTheEnd = { since: Long ->
            MicrophoneStartCueOutput(since, stampFrame = TONE_FRAMES.toLong(), stampNanos = STAMP, nowNanos = STAMP)
        }

        assertTrue(wait.over(nowMillis = PLAYING_AT + 90L, framesTaken = TONE_FRAMES, output = reportsTheEnd))
    }

    /** A wait for the whole tone on a route with a latency of [latencyMillis], started at [PLAYING_AT]. */
    private fun wait(latencyMillis: Long) = MicrophoneStartCueWait(PLAYING_AT, TONE_FRAMES, RATE_HZ, latencyMillis)

    /** What an output that gives no timestamp reports. */
    private fun noTimestamp(sinceMixerTookAllMillis: Long) =
        MicrophoneStartCueOutput(sinceMixerTookAllMillis, stampFrame = null, stampNanos = 0L, nowNanos = 0L)

    /** What an output reports whose timestamp stays on the tone's first frame and never moves on. */
    private fun stuckTimestamp(sinceMixerTookAllMillis: Long) =
        MicrophoneStartCueOutput(sinceMixerTookAllMillis, stampFrame = 0L, stampNanos = STAMP, nowNanos = STAMP)

    private companion object {
        /** The tone's length in frames: 80 ms at 48 kHz. */
        const val TONE_FRAMES = 3_840
        const val RATE_HZ = MicrophoneStartCueTone.SAMPLE_RATE_HZ
        const val PLAYING_AT = 10_000L
        const val STAMP = 5_000_000_000L
    }
}
