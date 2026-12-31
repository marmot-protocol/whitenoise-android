package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.dictatedSendHoldsComposer
import dev.ipf.whitenoise.android.ui.common.AccountActionColors
import kotlinx.coroutines.delay

/**
 * Rechecks dictation ownership and pending completion before ordinary Send. A dictated message of this chat that goes
 * on beside the session slot, or that was handed over there without a confirmation, holds Send as well.
 */
internal fun ConversationDictationController?.requiresComposerCompletion(
    accountRef: String?,
    groupIdHex: String?,
): Boolean =
    if (accountRef == null || groupIdHex == null || this == null) {
        false
    } else {
        (isOwnedBy(accountRef, groupIdHex) && completionControlsRequired) ||
            dictatedSendHoldsComposer(accountRef, groupIdHex)
    }

/** Offers the action while dictation permits it and checks the same condition again on tap. */
internal fun (() -> Unit).unlessDictationOwnsDraft(completionRequired: () -> Boolean): (() -> Unit)? =
    if (completionRequired()) {
        null
    } else {
        { if (!completionRequired()) this() }
    }

/**
 * Send's slot: the translation wait while a translate-mode draft has no translation yet ([translationPending] is then
 * set), progress while a tapped Send is [waiting], otherwise Send. A working agent never changes it.
 */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun ComposerSendSlot(
    translationPending: Boolean?,
    waiting: Boolean,
    enabled: Boolean,
    width: Dp,
    actionColors: AccountActionColors,
    alpha: Float,
    onSend: () -> Unit,
) {
    when {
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

/** The primary action row's width: none while [hidden], two slots for locked recording. */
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
