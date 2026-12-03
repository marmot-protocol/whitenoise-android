package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ConversationDictationPlaybackHandoffSourceCoverageTest {
    /** Verifies AppState wires paired capture hooks through the app and external-media handoff. */
    @Test
    fun appStateUsesPairedPauseAndResumeCallbacksForDictationCapture() {
        val appState = source("state/AppState.kt")
        val dictation = source("state/AppConversationDictation.kt")
        assertTrue(appState.contains("conversationDictation.interruptForAudioFocusLoss()"))
        assertTrue(
            dictation.contains(
                "writeConversationDictationDraftWhenUnlocked(" +
                    "host.appLockScreenVisible, host.appLockEvaluationPending)",
            ),
        )
        assertTrue(appState.contains("override val appLockScreenVisible: Boolean get() = appLock.screenVisible"))
        assertTrue(
            appState.contains("override val appLockEvaluationPending: Boolean get() = appLock.evaluationPending"),
        )
        assertTrue(appState.contains("get() = dictation.controller"))
        assertTrue(appState.contains("initializedConversationDictation()?.onAppForegrounded()"))
        assertTrue(
            !appState.contains(
                "createConversationDictationMediaHandoff(ttsController, appContext) { conversationDictation.cancel() }",
            ),
        )
        val handoff = "host.conversationDictationMediaHandoff"
        assertTrue(dictation.contains("onBeforeRecognition = $handoff::beforeRecognition"))
        assertTrue(dictation.contains("onAfterAudioCapture = $handoff::afterAudioCapture"))
        assertTrue(
            appState.contains("get() = this@WhiteNoiseAppState.conversationDictationMediaHandoff"),
        )

        val source = source("state/ConversationDictationPlaybackHandoff.kt")
        val capture =
            source.substring(
                source.indexOf("internal class ConversationDictationMediaHandoff"),
                source.indexOf("internal class ConversationDictationPlaybackHandoff"),
            )
        assertTrue(capture.indexOf("playback.pauseActivePlayback()") < capture.indexOf("externalFocus.acquire()"))
        assertTrue(capture.indexOf("externalFocus.release()") < capture.indexOf("playback.resumeInterruptedPlayback()"))
        assertTrue(capture.contains("target.pauseOtherAudio && !externalFocus.acquire()"))
        assertTrue(!capture.contains("stopSpeaking()"))
    }

    /** Verifies voice restoration validates both the retained player and interruption token. */
    @Test
    fun voiceResumeRequiresTheSamePausedClipAndRetainsItsPlayer() {
        val source = source("audio/VoicePlaybackController.kt")
        val resume =
            source.substring(
                source.indexOf("internal fun resumeInterrupted"),
                source.indexOf("fun seekTo", source.indexOf("internal fun resumeInterrupted")),
            )

        assertTrue(
            resume.contains("pausedState.key != interruption.key") &&
                resume.contains("currentKey != interruption.key") &&
                resume.contains("activePlayer !== interruption.playerToken") &&
                resume.contains("pausedState.isPlaying") &&
                resume.contains("startCurrentPlayer(activePlayer)"),
        )
        assertTrue(!resume.contains("prepare"))
    }

    /** Reads production source for structural integration assertions. */
    private fun source(relativePath: String): String =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/$relativePath"),
            File("app/src/main/java/dev/ipf/whitenoise/android/$relativePath"),
        ).firstOrNull { it.exists() }
            ?.readText()
            ?: error("Missing source file: $relativePath")
}
