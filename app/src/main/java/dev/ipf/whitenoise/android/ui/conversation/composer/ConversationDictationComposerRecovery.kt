@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationComposerAccess
import dev.ipf.whitenoise.android.audio.ConversationDictationComposerPhase
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.ConversationDictationFailure
import dev.ipf.whitenoise.android.audio.ConversationDictationKey
import dev.ipf.whitenoise.android.audio.ConversationDictationTranslation
import dev.ipf.whitenoise.android.audio.ConversationDictationTranslationBinding
import dev.ipf.whitenoise.android.audio.queueDictation
import dev.ipf.whitenoise.android.audio.requestFreshComposerStart
import dev.ipf.whitenoise.android.state.dictationFailureLabelResource

/**
 * Dictate starts a fresh attempt after safe local settlement, with no recovery decision pop-ups.
 *
 * A tap and a hold both come through here, and each is felt once this composer has a starting or open capture.
 * A disclosure, permission or speech-service prompt that takes over first stays quiet.
 */
@Composable
@Suppress("LongParameterList")
internal fun rememberComposerDictationAction(
    controller: ConversationDictationController,
    accountRef: String,
    groupIdHex: String,
    draft: () -> TextFieldValue,
    replyToMessageIdHex: String?,
    editingMessageId: String? = null,
    translation: () -> ConversationDictationTranslation? = { null },
): () -> Unit {
    val binding = remember(controller, accountRef, groupIdHex) { ConversationDictationPanelBinding() }
    val currentTranslation = rememberUpdatedState(translation)
    val haptics = rememberUpdatedState(LocalHapticFeedback.current)
    DisposableEffect(binding) { onDispose(binding::dispose) }
    // An edit is dictated as spoken, and opening one must not look like a changed choice to a dictation for the draft.
    val translates = editingMessageId == null
    DisposableEffect(binding, translates) {
        if (!translates) return@DisposableEffect onDispose {}
        val origin = ConversationDictationKey.from(accountRef, groupIdHex)
        val translationBinding = ConversationDictationTranslationBinding(origin) { currentTranslation.value() }
        controller.composerTranslationBinding = translationBinding
        onDispose {
            if (controller.composerTranslationBinding === translationBinding) {
                controller.composerTranslationBinding = null
            }
        }
    }
    return {
        val reply = replyToMessageIdHex.takeIf { translates }
        val choice = if (translates) currentTranslation.value()?.choice else null
        if (binding.active && controller.queuesFromComposer(accountRef, groupIdHex)) {
            // Another chat's dictation is still being transcribed; this recording waits its turn.
            controller.queueDictation(accountRef, groupIdHex, reply, choice, editingMessageId)
        } else if (binding.active) {
            controller.requestFreshComposerStart(
                accountRef,
                groupIdHex,
                draft(),
                reply,
                outgoingTranslation = choice,
                editingMessageId = editingMessageId,
            )
        }
        if (binding.active && controller.heldCaptureOpenFor(accountRef, groupIdHex)) {
            haptics.value.performHapticFeedback(HapticFeedbackType.LongPress)
        }
    }
}

/** This nonmodal status does not replace the text field, attachments, Send arrow, or IME Send. */
@Composable
internal fun ConversationDictationRecoveryStatus(access: ConversationDictationComposerAccess) {
    Text(
        text = recoveryPhaseLabel(access),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp).testTag("dictation-recovery-status"),
    )
}

/** Says in one line what the dictation of this chat is doing or waiting for. */
@Composable
private fun recoveryPhaseLabel(access: ConversationDictationComposerAccess): String =
    when (access.phase) {
        ConversationDictationComposerPhase.Ready -> stringResource(R.string.dictate_text)
        ConversationDictationComposerPhase.RemainingAudio -> stringResource(R.string.dictation_stopped_remaining)
        ConversationDictationComposerPhase.Transcribing -> stringResource(R.string.dictation_processing)
        ConversationDictationComposerPhase.ClosingMicrophone -> stringResource(R.string.dictation_finishing_microphone)
        ConversationDictationComposerPhase.AudioStateUnavailable ->
            stringResource(R.string.dictation_audio_state_unavailable)
        ConversationDictationComposerPhase.OtherConversation -> stringResource(R.string.dictation_original_conversation)
        ConversationDictationComposerPhase.TargetUnavailable -> stringResource(R.string.conversation_unavailable)
        ConversationDictationComposerPhase.Protected ->
            access.failure?.let { dictationFailureLabel(it) } ?: stringResource(R.string.dictation_preparing)
    }

/** Resolves the shared failure label using the current composition resources. */
@Composable
internal fun dictationFailureLabel(reason: ConversationDictationFailure): String {
    val context = LocalContext.current
    return stringResource(dictationFailureLabelResource(context, reason))
}
