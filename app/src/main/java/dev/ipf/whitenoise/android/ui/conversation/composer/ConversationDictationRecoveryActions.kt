@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationCommandOwner
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.ConversationDictationFailure
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.finishFailedToDraft
import dev.ipf.whitenoise.android.audio.runShownCommand
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.icons.Icons
import dev.ipf.whitenoise.android.ui.icons.filled.Refresh
import dev.ipf.whitenoise.android.ui.icons.filled.Settings

/**
 * Chooses the settings page that can actually clear a failure, and retry for the rest. [owner] is the dictation the
 * controls were painted for, so that a Retry on an older frame cannot reach a failure that came to the slot since.
 */
@Composable
internal fun ConversationDictationFailureAction(
    state: ConversationDictationState.Failed,
    controller: ConversationDictationController,
    owner: ConversationDictationCommandOwner? = null,
) {
    val context = LocalContext.current
    val recovery = dictationFailureRecovery(state.cause ?: state.reason)
    val retrySend = state.reason == ConversationDictationFailure.SendBlocked
    val recoveredSendAvailable =
        controller.hasUnrecoveredTranscript(state) ||
            controller.canRetryRetainedAudio ||
            controller.canRetryRecoveredSend
    val retainedRetry = controller.canRetryRetainedAudio || !state.retainedTranscript.isNullOrBlank()
    val settingsRecoveryAvailable = state.recognitionIncomplete && recovery != ConversationDictationRecovery.Retry
    IconButton(
        enabled =
            !retrySend ||
                recoveredSendAvailable ||
                settingsRecoveryAvailable,
        onClick = dictationFailureAction(state, controller, recovery, context, owner),
        modifier =
            Modifier
                .size(48.dp)
                .explainOnLongPress(
                    composerExplanation(
                        dictationFailureActionLabel(retrySend, state.recognitionIncomplete, recovery),
                        dictationFailureActionExplanation(
                            retrySend,
                            state.recognitionIncomplete,
                            recovery,
                            retainedRetry,
                        ),
                    ),
                ),
    ) {
        Icon(
            imageVector =
                if (retrySend || recovery == ConversationDictationRecovery.Retry) {
                    Icons.Default.Refresh
                } else {
                    Icons.Default.Settings
                },
            contentDescription =
                stringResource(dictationFailureActionLabel(retrySend, state.recognitionIncomplete, recovery)),
        )
    }
}

/**
 * The recovery that the one failure button runs for [state]. Retry runs only while the controls still show [owner],
 * the dictation they were painted for, as Cancel, Paste and Send do. A null [owner] is not checked.
 */
internal fun dictationFailureAction(
    state: ConversationDictationState.Failed,
    controller: ConversationDictationController,
    recovery: ConversationDictationRecovery,
    context: Context,
    owner: ConversationDictationCommandOwner? = null,
): () -> Unit =
    when {
        state.reason == ConversationDictationFailure.SendBlocked && state.recognitionIncomplete ->
            ({ if (controller.state === state) controller.finishFailedToDraft(state.sessionId) })
        state.reason == ConversationDictationFailure.SendBlocked ->
            ({ controller.runShownCommand(owner, controller::retry) })
        recovery == ConversationDictationRecovery.AppSettings ->
            (
                {
                    if (controller.state === state && openDictationAppSettings(context) && controller.state === state) {
                        controller.resumeAfterMicrophoneSettings()
                    }
                }
            )
        recovery == ConversationDictationRecovery.SpeechProviderSetup ->
            ({ openSpeechProviderSetup(context, controller.speechProviderPackage) })
        else -> ({ controller.runShownCommand(owner, controller::retry) })
    }

private fun dictationFailureActionLabel(
    retrySend: Boolean,
    recognitionIncomplete: Boolean,
    recovery: ConversationDictationRecovery,
): Int =
    when {
        retrySend && recognitionIncomplete -> R.string.paste_dictation_transcript
        retrySend -> R.string.dictation_retry_send
        recovery == ConversationDictationRecovery.AppSettings -> R.string.open_app_settings
        recovery == ConversationDictationRecovery.SpeechProviderSetup -> R.string.dictation_open_speech_service
        else -> R.string.retry
    }

/** Describes what the one recovery button does right now, matching [dictationFailureActionLabel]. */
private fun dictationFailureActionExplanation(
    retrySend: Boolean,
    recognitionIncomplete: Boolean,
    recovery: ConversationDictationRecovery,
    retainedRetry: Boolean,
): Int =
    when {
        retrySend && recognitionIncomplete -> R.string.explanation_conversation_dictation_recovery_paste
        retrySend -> R.string.explanation_conversation_dictation_recovery_retry_send
        recovery == ConversationDictationRecovery.AppSettings ->
            R.string.explanation_conversation_dictation_recovery_app_settings
        recovery == ConversationDictationRecovery.SpeechProviderSetup ->
            R.string.explanation_conversation_dictation_recovery_speech
        retainedRetry -> R.string.explanation_conversation_dictation_recovery_retry_retained
        else -> R.string.explanation_conversation_dictation_recovery_retry
    }
