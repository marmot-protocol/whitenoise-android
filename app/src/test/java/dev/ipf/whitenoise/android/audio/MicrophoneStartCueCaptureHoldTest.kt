package dev.ipf.whitenoise.android.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** A recorder that is already capturing writes nothing while the cue sounds, and loses nothing when it does not. */
class MicrophoneStartCueCaptureHoldTest {
    /** The encoder is held before the sound starts and released only when the sound is over, however long it took. */
    @Test
    fun audibleCueSoundsBetweenPauseAndResume() {
        val steps = mutableListOf<String>()
        var now = 0L
        val cue = RecordingCue(steps) { now += 430_000_000L }

        val heldNanos = cue.soundWithCaptureHeld({ steps += "pause" }, { steps += "resume" }, nanoTime = { now })

        assertEquals(listOf("pause", "sound", "resume"), steps)
        assertEquals(430_000_000L, heldNanos)
    }

    /** A cue nobody would hear, as in silent mode, never touches the recorder, so the take loses nothing. */
    @Test
    fun inaudibleCueDoesNotHoldTheRecorder() {
        val steps = mutableListOf<String>()
        val cue = RecordingCue(steps, audible = false)

        val heldNanos = cue.soundWithCaptureHeld({ steps += "pause" }, { steps += "resume" })

        assertEquals(emptyList<String>(), steps)
        assertEquals(0L, heldNanos)
    }

    /** A recorder that cannot be held gets no cue, because the sound would be in the take. */
    @Test
    fun recorderThatCannotBeHeldGetsNoCue() {
        val steps = mutableListOf<String>()
        val cue = RecordingCue(steps)

        val heldNanos = cue.soundWithCaptureHeld({ error("pause is not possible now") }, { steps += "resume" })

        assertEquals(emptyList<String>(), steps)
        assertEquals(0L, heldNanos)
    }

    /** The recorder is released even when the cue fails while it sounds. */
    @Test
    fun failingCueStillReleasesTheRecorder() {
        val steps = mutableListOf<String>()
        val cue = RecordingCue(steps) { throw InterruptedException() }

        assertThrows(InterruptedException::class.java) {
            cue.soundWithCaptureHeld({ steps += "pause" }, { steps += "resume" })
        }

        assertEquals(listOf("pause", "sound", "resume"), steps)
    }

    /** A cue that notes when it sounds, takes as long as [whileSounding] says and answers as configured. */
    private class RecordingCue(
        private val steps: MutableList<String>,
        private val audible: Boolean = true,
        private val whileSounding: () -> Unit = {},
    ) : MicrophoneStartCue {
        override fun audibleNow(): Boolean = audible

        /** Notes the call, then lets the test's clock or failure run before it returns. */
        override fun sound(): Boolean {
            steps += "sound"
            whileSounding()
            return true
        }
    }
}
