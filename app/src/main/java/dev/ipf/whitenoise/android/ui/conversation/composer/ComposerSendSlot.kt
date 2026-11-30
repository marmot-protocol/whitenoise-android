package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.AccountActionColors

/**
 * Stop for the chat's working agent, offered in Send's place. While [stopping] the interrupt is pending, so the disc
 * stays disabled and announces the Stopping state, as the turn line's Stop does.
 */
@Immutable
internal data class ComposerStopAction(
    val agentName: String,
    val stopping: Boolean,
    val onStop: () -> Unit,
)

/**
 * Stop takes Send's place only while there is nothing to send: no text, no staged attachment, no message being edited,
 * and no voice take being recorded or reviewed.
 */
internal fun composerShowsStop(
    text: String,
    hasPendingAttachments: Boolean,
    editingMessageId: String?,
    voicePhase: VoiceComposerPhase,
): Boolean = text.isBlank() && !hasPendingAttachments && editingMessageId == null && voicePhase == VoiceComposerPhase.Idle

/**
 * Send's slot: Stop for a working agent when [stop] is offered, the translation wait while a translate-mode draft has
 * no translation yet, otherwise Send.
 */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun ComposerSendSlot(
    stop: ComposerStopAction?,
    translationHidden: Boolean,
    translationPending: Boolean,
    enabled: Boolean,
    width: Dp,
    actionColors: AccountActionColors,
    alpha: Float,
    onSend: () -> Unit,
) {
    when {
        stop != null -> {
            val stoppingWords = stringResource(R.string.agent_turn_stopping)
            ComposerActionDisc(
                onClick = stop.onStop,
                enabled = !stop.stopping,
                width = width,
                containerColor = actionColors.container,
                contentColor = actionColors.content,
                description = stringResource(R.string.agent_turn_stop_description, stop.agentName),
                icon = R.drawable.ic_stop,
                modifier =
                    Modifier.testTag(COMPOSER_STOP_TAG).semantics {
                        if (stop.stopping) stateDescription = stoppingWords
                    },
            )
        }
        translationHidden -> ComposerTranslationSendSlot(width = width, pending = translationPending)
        else ->
            ComposerActionDisc(
                onClick = onSend,
                enabled = enabled,
                width = width,
                containerColor = actionColors.container,
                contentColor = actionColors.content,
                description = stringResource(R.string.send),
                icon = R.drawable.ic_arrow_upward,
                modifier = Modifier.alpha(alpha = alpha),
            )
    }
}

internal const val COMPOSER_STOP_TAG = "composer.stop"
