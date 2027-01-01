package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import dev.ipf.whitenoise.android.audio.ConversationDictationComposerPhase
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.canQueueDictation
import dev.ipf.whitenoise.android.audio.followUpRecordingFor
import dev.ipf.whitenoise.android.audio.gestureSessionId
import dev.ipf.whitenoise.android.state.ComposerShortcut

/**
 * Whether this chat's composer may queue a recording behind dictations still being transcribed.
 *
 * This includes the chat whose dictation is being transcribed, so Dictate stays available there as well as Continue.
 */
internal fun ConversationDictationController.queuesFromComposer(
    accountRef: String?,
    groupIdHex: String?,
): Boolean = accountRef != null && groupIdHex != null && canQueueDictation(accountRef, groupIdHex)

/** Whether the Plus menu offers anything during a transaction: a dictation-safe action or queueable Dictate. */
internal fun ConversationDictationController?.plusMenu(
    hidden: Collection<ComposerShortcut>,
    accountRef: String?,
    groupIdHex: String?,
): Boolean {
    val queuesDictation =
        ComposerShortcut.Dictation in hidden && this?.queuesFromComposer(accountRef, groupIdHex) == true
    return hidden.any { it in composerDictationUsableShortcuts } || queuesDictation
}

/** Dictate starts when no dictation is in progress, or queues behind the dictations still being transcribed. */
internal fun ConversationDictationController?.composerDictationOpen(
    accountRef: String?,
    groupIdHex: String?,
): Boolean =
    this == null ||
        (!completionControlsRequired && !blocksNewRequest) ||
        queuesFromComposer(accountRef, groupIdHex)

/** A recording that waits for Retry or Discard has released the microphone, so it never blocks a voice note. */
internal fun ConversationDictationController?.voiceNoteOpen(
    accountRef: String?,
    groupIdHex: String?,
): Boolean {
    if (this == null) return true
    val microphoneFree = !completionControlsRequired && !ownsMicrophone
    if (!microphoneFree || accountRef == null || groupIdHex == null) return false
    val keptWithoutMicrophone = state is ConversationDictationState.Failed && !foregroundMicrophoneRequired
    return keptWithoutMicrophone ||
        captureAccess(accountRef, groupIdHex).phase == ConversationDictationComposerPhase.Ready
}

/** Toolbar commands wait for a pending dictation unless this chat can queue its own recording behind it. */
internal fun ConversationDictationController?.composerToolbarOpen(
    accountRef: String?,
    groupIdHex: String?,
): Boolean = this == null || !blocksNewRequest || queuesFromComposer(accountRef, groupIdHex)

/**
 * The session whose microphone listens for this chat, live or waiting its turn, or null.
 *
 * A session shows here once its speech service reported ready, or once its waiting recording started. A start
 * that a provider check, a disclosure, a permission prompt or the speech service itself stops never does.
 */
internal fun ConversationDictationController.openedCaptureSessionFor(
    accountRef: String,
    groupIdHex: String,
): Long? {
    val session = gestureSessionId ?: return null
    val here = followUpRecordingFor(accountRef, groupIdHex) || isOwnedBy(accountRef, groupIdHex)
    return session.takeIf { here && microphone.listeningSessionId == it }
}

/**
 * The session a press created, given the newest session id that existed before it, or null.
 *
 * Session ids only grow. A press that was refused created none, and one whose waiting recording was dropped at once
 * has none left, so the session in front is then an older one that the press did not start.
 */
internal fun ConversationDictationController.sessionCreatedSince(newestSessionBefore: Long): Long? {
    val inFront = gestureSessionId ?: return null
    return inFront.takeIf { it > newestSessionBefore }
}

/** Claims the one start vibration of [sessionId], false for no session or one that was already felt. */
internal fun ConversationDictationController.claimStartHaptic(sessionId: Long?): Boolean {
    val session = sessionId ?: return false
    return microphone.claimStartHaptic(session)
}

/**
 * Vibrates for a recognized hold, and marks its session felt so the start action adds no second vibration.
 *
 * The session is also marked as a hold's, so it plays no start sound when it listens: the vibration already said
 * the press took, and someone who speaks on it must not lose words to the sound's mute stretch.
 */
internal fun ConversationDictationController.holdFelt(
    sessionId: Long?,
    haptics: HapticFeedback,
) {
    sessionId?.let(microphone::held)
    claimStartHaptic(sessionId)
    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
}

/** A held Dictate gesture keeps the recording it opened in this chat, live or still waiting its turn. */
internal fun ConversationDictationController.heldCaptureOpenFor(
    accountRef: String?,
    groupIdHex: String?,
): Boolean {
    if (accountRef == null || groupIdHex == null) return false
    val activeHere =
        isOwnedBy(accountRef, groupIdHex) &&
            (captureInProgress || state is ConversationDictationState.CheckingProvider)
    return followUpRecordingFor(accountRef, groupIdHex) || activeHere
}

/**
 * Runs [start] for a recognized hold on Dictate, with the sessions it makes known as a hold's while it runs.
 *
 * A recording that waited for no one opens its microphone inside [start], before the hold can mark its session
 * with [holdFelt], and it must play no start sound either.
 */
internal fun ConversationDictationController?.startHeld(start: () -> Unit) {
    val controller = this ?: return start()
    controller.microphone.holdStartsAfter = controller.nextSessionId
    try {
        start()
    } finally {
        controller.microphone.holdStartsAfter = null
    }
}
