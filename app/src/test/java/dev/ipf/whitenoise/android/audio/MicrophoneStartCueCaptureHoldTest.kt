package dev.ipf.whitenoise.android.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** A recorder that is already capturing writes nothing while the cue sounds, and loses nothing when it does not. */
class MicrophoneStartCueCaptureHoldTest {
    /** The encoder is held before the sound is asked for and released only after the whole gate. */
    @Test
    fun audibleCueSoundsBetweenPauseAndResume() {
        val steps = mutableListOf<String>()
        var now = 0L
        val cue = RecordingCue(steps)

        val heldNanos =
            cue.playWithCaptureHeld(
                pause = { steps += "pause" },
                resume = { steps += "resume" },
                hold = { millis ->
                    steps += "hold $millis"
                    now += millis * 1_000_000L
                },
                nanoTime = { now },
            )

        assertEquals(listOf("pause", "play", "hold 250", "resume"), steps)
        assertEquals(250_000_000L, heldNanos)
    }

    /** A cue nobody would hear, as in silent mode, never touches the recorder, so the take loses nothing. */
    @Test
    fun inaudibleCueDoesNotHoldTheRecorder() {
        val steps = mutableListOf<String>()
        val cue = RecordingCue(steps, audible = false)

        val heldNanos = cue.playWithCaptureHeld({ steps += "pause" }, { steps += "resume" }, { steps += "hold" })

        assertEquals(emptyList<String>(), steps)
        assertEquals(0L, heldNanos)
    }

    /** A recorder that cannot be held gets no cue, because the sound would be in the take. */
    @Test
    fun recorderThatCannotBeHeldGetsNoCue() {
        val steps = mutableListOf<String>()
        val cue = RecordingCue(steps)

        val heldNanos =
            cue.playWithCaptureHeld({ error("pause is not possible now") }, { steps += "resume" }, { steps += "hold" })

        assertEquals(emptyList<String>(), steps)
        assertEquals(0L, heldNanos)
    }

    /** A cue that stays silent after all releases the recorder at once, without waiting out the gate. */
    @Test
    fun cueThatStaysSilentReleasesTheRecorderAtOnce() {
        val steps = mutableListOf<String>()
        val cue = RecordingCue(steps, plays = false)

        cue.playWithCaptureHeld({ steps += "pause" }, { steps += "resume" }, { steps += "hold" })

        assertEquals(listOf("pause", "play", "resume"), steps)
    }

    /** The recorder is released even when waiting out the gate is interrupted. */
    @Test
    fun interruptedHoldStillReleasesTheRecorder() {
        val steps = mutableListOf<String>()
        val cue = RecordingCue(steps)

        assertThrows(InterruptedException::class.java) {
            cue.playWithCaptureHeld({ steps += "pause" }, { steps += "resume" }, { throw InterruptedException() })
        }

        assertEquals(listOf("pause", "play", "resume"), steps)
    }

    /** A cue that notes when it is played and answers as configured. */
    private class RecordingCue(
        private val steps: MutableList<String>,
        private val audible: Boolean = true,
        private val plays: Boolean = true,
    ) : MicrophoneStartCue {
        override fun audibleNow(): Boolean = audible

        override fun play(afterProvider: Boolean): Boolean {
            steps += "play"
            return plays
        }
    }
}
