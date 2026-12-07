package dev.ipf.whitenoise.android.audio

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class VoiceRecordingControllerTest {
    @Test
    fun recordingFocusIsMarkedHeldOnlyAfterTheArbiterGrantsIt() {
        val body = voiceRecordingControllerSource().kotlinFunctionBody("requestRecordingFocus")

        assertTrue(
            "requestRecordingFocus should acquire through AudioFocusOwner and mark focus held only after a grant",
            "AudioFocusOwner.acquireWithFocusChanges(" in body &&
                "if (granted) recordingFocusHeld = true" in body &&
                body.indexOf("AudioFocusOwner.acquireWithFocusChanges(") <
                body.indexOf("if (granted) recordingFocusHeld = true"),
        )
    }

    @Test
    fun abortedRestartClearsStateAndReleasesAnIdleMicrophoneLease() {
        val source = voiceRecordingControllerSource()
        val start = source.kotlinFunctionBody("start")
        val cleanup = source.kotlinFunctionBody("completeRestart")

        assertTrue(
            "the restart cleanup must release its lease when no recorder took ownership",
            "finally" in start &&
                "completeRestart()" in start &&
                "restarting = false" in cleanup &&
                "if (!isRecording && recorder == null) releaseMicrophoneLease()" in cleanup,
        )
    }

    private fun voiceRecordingControllerSource(): String =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/audio/VoiceRecordingController.kt"),
            File("app/src/main/java/dev/ipf/whitenoise/android/audio/VoiceRecordingController.kt"),
        ).firstOrNull { it.exists() }?.readText()
            ?: error("Missing VoiceRecordingController.kt source file")
}
