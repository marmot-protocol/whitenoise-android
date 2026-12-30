package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.dictatedSendHoldsComposer
import dev.ipf.whitenoise.android.ui.common.AccountActionColors
import kotlinx.coroutines.delay

/** Keep the retry explanation above the visible Stop disc without shrinking its touch target. */
@Composable
@Suppress("FunctionNaming")
internal fun ComposerStopRetryNote() {
    Text(
        text = stringResource(R.string.agent_request_unanswered),
        modifier = Modifier.fillMaxWidth(),
        textAlign = TextAlign.End,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/**
 * The ways dictation holds one chat's composer, read each time an action runs so that a tap sees the current state.
 */
internal class ComposerDictationHold(
    private val controller: ConversationDictationController?,
    private val accountRef: String?,
    private val groupIdHex: String?,
) {
    /**
     * Whether dictation owns this chat's composer with controls that are still needed. A dictated message on its way
     * beside the slot does not count: actions that send nothing, such as the emoji picker's, stay available then.
     */
    fun owned(): Boolean =
        controller != null &&
            accountRef != null &&
            groupIdHex != null &&
            controller.isOwnedBy(accountRef, groupIdHex) &&
            controller.completionControlsRequired

    /**
     * Rechecks dictation ownership and pending completion before ordinary Send. A dictated message of this chat that
     * goes on beside the session slot, or that was handed over there without a confirmation, holds Send as well,
     * because sending the draft then could deliver those words twice.
     */
    fun send(): Boolean =
        owned() ||
            (
                controller != null &&
                    accountRef != null &&
                    groupIdHex != null &&
                    controller.dictatedSendHoldsComposer(accountRef, groupIdHex)
            )
}

/** Offers the action while dictation permits it and checks the same condition again on tap. */
internal fun (() -> Unit).unlessDictationOwnsDraft(completionRequired: () -> Boolean): (() -> Unit)? =
    if (completionRequired()) {
        null
    } else {
        { if (!completionRequired()) this() }
    }

/**
 * Send's slot: Stop for a working agent when [stop] is offered, the translation wait while a translate-mode draft has
 * no translation yet ([translationPending] is then set), progress while a tapped Send is [waiting], otherwise Send.
 */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun ComposerSendSlot(
    stop: ComposerStopAction?,
    translationPending: Boolean?,
    waiting: Boolean,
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
        translationPending != null -> ComposerSendProgressSlot(width = width, pending = translationPending)
        waiting -> ComposerSendProgressSlot(width = width, pending = true, description = R.string.sending)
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

/** How long a tapped Send may work before its slot shows progress, so a quick send does not flicker. */
internal const val COMPOSER_SEND_PROGRESS_DELAY_MS = 400L

/** Whether a tapped Send that is still [working] has taken long enough to show its progress. */
@Composable
internal fun rememberSendWaiting(working: Boolean): Boolean {
    val slow by
        produceState(initialValue = false, working) {
            value = false
            if (working) {
                delay(COMPOSER_SEND_PROGRESS_DELAY_MS)
                value = true
            }
        }
    return working && slow
}

/**
 * Stop joins the voice launcher in the primary action row when that launcher shares Send's spot. A launcher pinned
 * to a toolbar slot leaves Send's spot to Stop alone.
 */
internal fun composerStopBesideVoice(
    stopShown: Boolean,
    voiceShown: Boolean,
    voicePinnedToToolbar: Boolean,
): Boolean = stopShown && voiceShown && !voicePinnedToToolbar

/** The primary action row's width: none while [hidden], two slots for locked recording or Stop beside voice. */
internal fun composerPrimaryActionWidth(
    slot: Dp,
    hidden: Boolean,
    twoSlots: Boolean,
): Dp =
    when {
        hidden -> 0.dp
        twoSlots -> slot * 2
        else -> slot
    }

internal const val COMPOSER_STOP_TAG = "composer.stop"
