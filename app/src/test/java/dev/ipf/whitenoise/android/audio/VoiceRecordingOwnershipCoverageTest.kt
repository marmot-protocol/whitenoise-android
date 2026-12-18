package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.kotlinBlockFrom
import dev.ipf.whitenoise.android.motionOwnerSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Protect every shipped path into foreground voice capture, not a parallel test-only owner. */
class VoiceRecordingOwnershipCoverageTest {
    /** Registers production capture and review-owned feedback rather than a detached snackbar. */
    @Test
    fun conversationInstallsForegroundLifecycleAndRecordingBudgetFeedback() {
        val screen = source("ui/conversation/ConversationScreen.kt")
        val conversation = source("ui/conversation/ConversationVoiceCapture.kt")
        assertTrue(screen.contains("rememberConversationVoiceCapture(appState, controller, mediaSender"))
        val lifecycle = source("ui/conversation/composer/VoiceRecordingLifecycle.kt")
        assertTrue(conversation.contains("VoiceRecordingLifecycleEffect(voiceRecordingController)"))
        assertTrue(lifecycle.contains("Lifecycle.Event.ON_PAUSE) controller.interrupt()"))
        assertTrue(lifecycle.contains("if (recording) view.keepScreenOn = true"))
        assertTrue(lifecycle.contains("onDispose { if (recording) view.keepScreenOn = previous }"))
        assertTrue(conversation.contains("rememberVoiceRecordingStopNotice("))
        assertTrue(conversation.contains("voiceRecordingStopNotice(reason, completedClip)"))
        assertTrue(lifecycle.contains("R.string.voice_recording_limit_reached"))
        assertTrue(lifecycle.contains("R.string.voice_recording_interrupted"))
        assertTrue(lifecycle.contains("appState.presentConversationTransient("))
        assertTrue(lifecycle.contains("appState::clearTransientNotice"))
        // An automatic stop is recorded in the chat's draft and explained by that chat, never as a global snackbar.
        val owner = source("audio/VoiceNoteSessionOwner.kt")
        val automaticStop =
            owner.kotlinBlockFrom(
                openDelimiter = owner.indexOf("onAutomaticStop = {") + "onAutomaticStop = ".length,
                description = "onAutomaticStop",
            )
        assertTrue(automaticStop.contains("withStopReason("))
        assertFalse(automaticStop.contains("present"))
    }

    /**
     * The conversation presents the process-level owner's recorder and draft and never ends them: closing the chat
     * unbinds, so a locked take keeps recording and a finished take waits in review.
     */
    @Test
    fun closingTheChatUnbindsAndNeverEndsTheTake() {
        val conversation = source("ui/conversation/ConversationVoiceCapture.kt")
        val capture = conversation.functionBody("rememberConversationVoiceCapture")
        assertTrue(capture.contains("rememberVoiceRecorderBinding(owner, key)"))
        val binding = conversation.functionBody("rememberVoiceRecorderBinding")
        assertTrue(binding.contains("remember(key, owner, owner.bindingVersion(key))"))
        assertTrue(binding.contains("owner.bind(key)"))
        assertTrue(binding.contains("onDispose { owner.unbind(key, recorder) }"))
        assertTrue(conversation.contains("onDispose { voiceReview.detach() }"))
        assertFalse(conversation.contains("voiceRecordingController.release()"))
        assertFalse(conversation.contains("voiceRecordingController.cancel()"))
        assertFalse(conversation.contains("voiceReview.release()"))
        assertFalse("no screen-owned recorder", conversation.contains("VoiceRecordingController("))
        val store = source("audio/VoiceDraftStore.kt")
        assertTrue(store.contains("File(accountDirectory(key.accountRef), chatName(key))"))
        assertTrue(store.contains("File(root, voiceReviewRecoveryOwner(accountRef,"))
        assertTrue(store.contains("voiceReviewRecoveryOwner(key.accountRef, key.groupIdHex)"))
        val helpers = source("state/AppStateCaptureOwners.kt")
        val account = helpers.functionBody("stopCaptureOwners")
        assertTrue(account.contains("conversationDictation.onAccountUnavailable("))
        assertTrue(account.contains("voiceNotes.stopAccountCapture("))
        val target = helpers.functionBody("retireCaptureTarget")
        assertTrue(target.contains("conversationDictation.onTargetRemoved(") && target.contains("voiceNotes."))
    }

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

    /**
     * Recording focus is marked held only after the arbiter grants it, so a denied request can never arm the
     * focus-loss interrupt. The arbiter drops a denied request's callbacks, so no behaviour test can see the flag.
     */
    @Test
    fun recordingFocusIsMarkedHeldOnlyAfterTheArbiterGrantsIt() {
        val body = source("audio/VoiceRecordingController.kt").functionBody("requestRecordingFocus")
        val acquire = body.indexOf("AudioFocusOwner.acquireWithFocusChanges(")
        val markHeld = body.indexOf("if (granted) recordingFocusHeld = true")

        assertTrue("focus is acquired through the shared arbiter", acquire >= 0)
        assertTrue("focus is marked held only after a grant", markHeld > acquire)
        assertFalse(
            "focus is never marked held unconditionally",
            Regex("""(?m)^\s*recordingFocusHeld = true""").containsMatchIn(body),
        )
    }

    /** App Lock and Recents dismissal close active voice capture, and ACTION_DISCARD requires unlock (#5130). */
    @Test
    fun appLockAndTaskRemovalInterruptActiveVoiceCaptureAndGuardDiscardAction() {
        val appLock = source("state/AppLockController.kt")
        assertTrue(
            "AppLockController.stopPrivateAudio must interrupt active voice capture",
            "stopVoiceRecording()" in appLock.functionBody("stopPrivateAudio"),
        )
        val appState = source("state/AppState.kt")
        assertTrue(
            "AppState must wire AppLockController.stopVoiceRecording",
            "stopVoiceRecording = ::interruptPrivateVoiceCapture" in appState,
        )
        assertTrue(
            "AppState.onTaskRemoved must delegate to voiceNotes.onTaskRemoved()",
            "voiceNotes.onTaskRemoved()" in appState.functionBody("onTaskRemoved"),
        )
        val owner = source("audio/VoiceNoteSessionOwner.kt")
        val interruptBody = owner.functionBody("interruptActiveCapture")
        assertTrue(
            "interruptActiveCapture must interrupt active and tail-finalizing controllers",
            "recorder.isRecording || recorder.isFinalizing" in interruptBody &&
                "recorder.interrupt()" in interruptBody,
        )
        assertTrue(
            "VoiceRecordingController.interrupt must cut any pending post-Stop capture tail",
            "tailCut?.complete(Unit)" in source("audio/VoiceRecordingController.kt").functionBody("interrupt"),
        )
        assertFalse(
            "interruptActiveCapture must not exempt foreground-protected takes",
            "foregroundRequest" in interruptBody,
        )
        assertTrue(
            "onTaskRemoved must delegate to interruptActiveCapture",
            "interruptActiveCapture()" in owner.functionBody("onTaskRemoved"),
        )

        val fgs = source("audio/VoiceNoteForegroundService.kt")
        assertTrue("ACTION_DISCARD must require authentication on API 31+", "setAuthenticationRequired(true)" in fgs)
        val discardGuard =
            fgs.substringAfter("private fun isDiscardBlockedByLock").substringBefore("private fun action")
        assertTrue(
            "ACTION_DISCARD must check device keyguard lock",
            "isNotificationDeviceLocked(service)" in discardGuard,
        )
        assertTrue(
            "ACTION_DISCARD must check App Lock admission",
            "appLockAllowsActionsResolver(service)" in discardGuard,
        )
    }

    /** Reads production source from either the module or repository test working directory. */
    private fun source(path: String): String =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/$path"),
            File("app/src/main/java/dev/ipf/whitenoise/android/$path"),
        ).first { it.isFile }.motionOwnerSource()
}
