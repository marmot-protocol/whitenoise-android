package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Immutable

/**
 * Stop for the chat's working agent, offered in Send's place. While [stopping] the interrupt is pending, so the disc
 * stays disabled and announces the Stopping state, as the turn line's Stop does.
 */
@Immutable
internal data class ComposerStopAction(
    val agentName: String,
    val stopping: Boolean,
    val noResponse: Boolean = false,
    val onStop: () -> Unit,
)

/**
 * Stop takes Send's place only while there is nothing to send: no text, no staged attachment, no message being edited,
 * and no voice take being recorded or reviewed.
 */
internal fun composerShowsStop(
    draftBlank: Boolean,
    hasPendingAttachments: Boolean,
    editingMessageId: String?,
    voicePhase: VoiceComposerPhase,
): Boolean =
    draftBlank &&
        !hasPendingAttachments &&
        editingMessageId == null &&
        voicePhase == VoiceComposerPhase.Idle
