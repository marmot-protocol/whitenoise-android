package dev.ipf.whitenoise.android.ui.conversation.composer

import dev.ipf.whitenoise.android.audio.ConversationDictationComposerPhase
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.canQueueDictation
import dev.ipf.whitenoise.android.audio.followUpRecordingFor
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
