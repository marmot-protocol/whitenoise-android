package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainSource
import dev.ipf.whitenoise.android.propertyInitializerCall
import org.junit.Assert.assertTrue
import org.junit.Test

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
        val dictationHost = appState.propertyInitializerCall("dictation")
        assertTrue(dictationHost.contains("override val dictationAppLock: AppLockController get() = appLock"))
        assertTrue(dictation.contains("val appLockScreenVisible: Boolean get() = dictationAppLock.screenVisible"))
        assertTrue(
            dictation.contains("val appLockEvaluationPending: Boolean get() = dictationAppLock.evaluationPending"),
        )
        assertTrue(appState.contains("get() = dictation.controller"))
        val lock = appState.propertyInitializerCall("appLock")
        assertTrue("resumeForegroundWork = { resumeForegroundWorkAfterAppLock() }" in lock)
        val resume = source("state/AppStateForegroundMaintenance.kt").functionBody("resumeForegroundWorkAfterAppLock")
        assertTrue("if (!appInForeground) return" in resume)
        assertTrue("initializedConversationDictation()?.onAppForegrounded()" in resume)
        val handoff = "host.conversationDictationMediaHandoff"
        assertTrue(dictation.contains("onBeforeRecognition = $handoff::beforeRecognition"))
        assertTrue(dictation.contains("onAfterAudioCapture = $handoff::afterAudioCapture"))
        assertTrue(appState.contains("get() = this@WhiteNoiseAppState.conversationDictationMediaHandoff"))
    }

    /** Reads production source for structural integration assertions. */
    private fun source(relativePath: String): String = mainSource(relativePath)
}
