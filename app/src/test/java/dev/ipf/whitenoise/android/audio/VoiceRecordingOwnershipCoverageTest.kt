package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.motionOwnerSource
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Protect every shipped path into foreground voice capture, not a parallel test-only owner. */
class VoiceRecordingOwnershipCoverageTest {
    /** Checks that silencing and the time cap share finalization and recorder callback cleanup. */
    @Test
    fun platformSilencingAndCapUseTheSameReviewOnlyFinalizer() {
        val controller = source("audio/VoiceRecordingController.kt")
        val recorder = source("audio/VoiceRecorder.kt")
        assertTrue(controller.contains("r.captureInterrupted -> finish(VoiceRecordingStopReason.Interrupted)"))
        assertTrue(controller.contains("elapsed >= MAX_RECORDING_MS -> finish(VoiceRecordingStopReason.LimitReached)"))
        assertTrue(controller.contains("if (reason == null) withTimeoutOrNull(RECORDING_TAIL_MS)"))
        assertTrue(recorder.contains("configs.any { it.isClientSilenced }"))
        assertTrue(recorder.contains("unregisterAudioRecordingCallback(callback)"))
    }

    /**
     * A discarded take's native close is tracked, a new take waits for it before opening a recorder, and
     * its cleanup releases the shared lease only when no newer take holds it (#3707).
     */
    @Test
    fun discardedTakeCloseIsSerializedBeforeAReplacementTake() {
        val controller = source("audio/VoiceRecordingController.kt")
        val trackedDiscard = "discardJob =\n                recorderScope.launch {"
        assertTrue("the discard close is tracked", controller.contains(trackedDiscard))
        val join = controller.indexOf("discarding?.join()")
        assertTrue(
            "a new take waits for the discard before opening a recorder",
            join >= 0 && join < controller.indexOf("beginRecording(generation)\n            }"),
        )
        assertTrue(
            "the discard releases only an unclaimed lease",
            controller.contains(
                "if (recorder == null && startJob?.isActive != true && restartJob?.isActive != true) {",
            ),
        )
    }

    /** Reads production source from either the module or repository test working directory. */
    private fun source(path: String): String =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/$path"),
            File("app/src/main/java/dev/ipf/whitenoise/android/$path"),
        ).first { it.isFile }.motionOwnerSource()
}
