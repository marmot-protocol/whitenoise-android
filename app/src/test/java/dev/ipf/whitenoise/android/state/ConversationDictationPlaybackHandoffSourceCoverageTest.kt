package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ConversationDictationPlaybackHandoffSourceCoverageTest {
    /**
     * Verifies AppState wires the paired capture hooks, the app-lock draft gate and foreground resume into dictation.
     * The handoff's own pause, focus and resume order is owned by ConversationDictationPlaybackHandoffTest, and the
     * voice resume guard by VoicePlaybackDictationResumeTest.
     */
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
        val handoff = "host.conversationDictationMediaHandoff"
        assertTrue(dictation.contains("onBeforeRecognition = $handoff::beforeRecognition"))
        assertTrue(dictation.contains("onAfterAudioCapture = $handoff::afterAudioCapture"))
        assertTrue(
            appState.contains("get() = this@WhiteNoiseAppState.conversationDictationMediaHandoff"),
        )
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
