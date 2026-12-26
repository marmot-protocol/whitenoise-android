package dev.ipf.whitenoise.android.audio

/**
 * App Lock covers the app. A dictation that still runs ends as an answered call ends it: nothing is sent, its recording
 * waits for Retry and its recognized words reach the draft after the unlock. A Paste or Send chosen before the lock is
 * still transcribed, but no draft can change behind the lock, so its words wait there too and only a Send that already
 * took its draft leaves. A failed dictation keeps its recording and its words, and only a question asked before
 * recording goes away.
 */
internal fun ConversationDictationController.onAppLocked() {
    if (inActiveRecognitionState) {
        interruptDictation("app_locked")
    } else if (state is ConversationDictationState.Failed) {
        sealFollowUp()
        // The microphone must not start by itself once the app is unlocked.
        clearMicrophoneRecovery()
    } else {
        cancelSession()
    }
}
