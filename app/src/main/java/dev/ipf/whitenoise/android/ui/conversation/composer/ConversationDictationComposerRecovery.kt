@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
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
import dev.ipf.whitenoise.android.audio.composerTranslationBinding
import dev.ipf.whitenoise.android.audio.queueDictation
import dev.ipf.whitenoise.android.audio.requestFreshComposerStart
import dev.ipf.whitenoise.android.state.dictationFailureLabelResource
import kotlinx.coroutines.flow.filterNotNull

/**
 * Dictate starts a fresh attempt after safe local settlement, with no recovery decision pop-ups.
 *
 * A tap is felt as one vibration when the dictation it asked for starts to listen. The speech service is checked
 * first and answers later, and it can still refuse after that, so a start that ends at a disclosure, a permission
 * prompt or a refusal is never felt. A hold comes through here too, and was already felt when it was recognized.
 *
 * Only a session the press itself created is waited for. A press that is refused, or whose waiting recording is
 * dropped at once, leaves an older session in front, one that Continue or a notification may have started and
 * whose start nobody has felt. That start is not this press's, so the press changes nothing about the wait.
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
    DisposableEffect(binding) { onDispose(binding::dispose) }
    val awaited = rememberStartHapticFor(controller, accountRef, groupIdHex)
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
        val newestSessionBefore = controller.nextSessionId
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
        if (binding.active) controller.sessionCreatedSince(newestSessionBefore)?.let { awaited.value = it }
    }
}

/**
 * Holds the session the last press in this composer created, and vibrates once when it starts to listen.
 *
 * A session a hold already made felt, and one that never comes to listen, give no vibration. A session that was
 * dropped never comes to listen, and its id is never given to another, so nothing else can be felt in its place.
 * When Microphone access comes back and a recovery resumes the press's request in a new session, the wait follows
 * the request there.
 */
@Composable
private fun rememberStartHapticFor(
    controller: ConversationDictationController,
    accountRef: String,
    groupIdHex: String,
): MutableState<Long?> {
    val haptics = rememberUpdatedState(LocalHapticFeedback.current)
    val awaited = remember(controller, accountRef, groupIdHex) { mutableStateOf<Long?>(null) }
    LaunchedEffect(awaited) {
        snapshotFlow {
            val awaitedSession = controller.microphone.carrying(awaited.value)
            controller.openedCaptureSessionFor(accountRef, groupIdHex).takeIf { it == awaitedSession }
        }.filterNotNull()
            .collect { session ->
                awaited.value = null
                if (controller.claimStartHaptic(session)) {
                    haptics.value.performHapticFeedback(HapticFeedbackType.LongPress)
                }
            }
    }
    return awaited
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
