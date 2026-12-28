@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.devices

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.UnrecognizedSignInFfi
import dev.ipf.marmotkit.UnrecognizedSignInStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import dev.ipf.whitenoise.android.ui.settings.SettingsAction
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupPanel
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsRowContext
import dev.ipf.whitenoise.android.ui.settings.SettingsRowDefaults
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * One sign-in, answered in place. An open one asks a yes or no question. One the user called theirs says how to link
 * it, and a tap asks the question again in case they were wrong. One settled on another device can only be cleared.
 */
@Composable
internal fun SignInRow(
    context: SettingsRowContext,
    signIn: UnrecognizedSignInFfi,
    state: SignInReviewState,
    actions: SignInReviewActions,
) {
    val mine = signIn.slotIdHex in state.mine
    var askAgain by remember(signIn, mine) { mutableStateOf(false) }
    val rowModifier = Modifier.testTag("sign_ins.row.${signIn.slotIdHex}")
    when (signInAnswerChoice(signIn, mine && !askAgain)) {
        SignInAnswerChoice.Mine ->
            SettingsAction(
                context = context,
                title = stringResource(R.string.sign_in_mine_state),
                onClick = { askAgain = true },
                modifier = rowModifier,
                subtitle = signInMineDetail(signIn, state.linkHere),
                enabled = !state.busy,
                leading = { SettingsLeadingIcon(R.drawable.ic_device) },
            )
        SignInAnswerChoice.YesOrNo ->
            SignInQuestion(
                context = context,
                title =
                    if (signIn.beforeThisDevice) {
                        R.string.sign_in_question_before
                    } else {
                        R.string.sign_in_question_new
                    },
                signIn = signIn,
                modifier = rowModifier,
            ) {
                SignInAnswer(R.string.no, SIGN_IN_REJECT_TAG, !state.busy) { actions.onReject(signIn) }
                SignInAnswer(R.string.yes, SIGN_IN_MINE_TAG, !state.busy) {
                    if (mine) askAgain = false else actions.onMine(signIn)
                }
            }
        SignInAnswerChoice.DismissOnly ->
            SignInQuestion(
                context = context,
                title =
                    if (signIn.state == UnrecognizedSignInStateFfi.LINKED_ELSEWHERE) {
                        R.string.sign_in_linked_elsewhere
                    } else {
                        R.string.sign_in_rejected_elsewhere
                    },
                signIn = signIn,
                modifier = rowModifier,
            ) {
                SignInAnswer(R.string.ok, SIGN_IN_DISMISS_TAG, !state.busy) { actions.onDismiss(signIn) }
            }
    }
}

/** When it signed in, what stays wrong until it is linked, and where to link it from. A signed-out one can't link. */
@Composable
private fun signInMineDetail(
    signIn: UnrecognizedSignInFfi,
    linkHere: Boolean,
): String =
    listOfNotNull(
        signInWhen(signIn),
        if (signIn.signedIn && signIn.otherPqKey) stringResource(R.string.sign_in_other_key) else null,
        stringResource(
            when {
                !signIn.signedIn -> R.string.sign_in_signed_out
                signIn.beforeThisDevice && linkHere -> R.string.sign_in_link_here
                else -> R.string.sign_in_link_there
            },
        ),
    ).joinToString("\n")

/** The question or outcome, the facts that help answer it, and its [answers] underneath, on one text column. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SignInQuestion(
    context: SettingsRowContext,
    title: Int,
    signIn: UnrecognizedSignInFfi,
    modifier: Modifier,
    answers: @Composable () -> Unit,
) {
    SettingsGroupPanel(context) {
        Row(
            modifier =
                modifier
                    .fillMaxWidth()
                    .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
                    .padding(top = Dimens.spaceMd, bottom = Dimens.spaceXs),
            horizontalArrangement = Arrangement.spacedBy(SettingsRowDefaults.LeadingContentGap),
        ) {
            SettingsLeadingIcon(R.drawable.ic_device)
            Column(Modifier.weight(1f)) {
                Text(stringResource(title), style = MaterialTheme.typography.bodyLarge)
                Text(
                    signInSummary(signIn).joinToString("\n"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
                FlowRow(
                    modifier = Modifier.align(Alignment.End),
                    horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs, Alignment.End),
                ) { answers() }
            }
        }
    }
}

/** One answer under a sign-in. */
@Composable
private fun SignInAnswer(
    label: Int,
    tag: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.testTag(tag)) { Text(stringResource(label)) }
}

/** Confirms a No, since every device then refuses to link the sign-in and undoing that is hard. */
@Composable
internal fun RejectSignInDialog(
    onReject: () -> Unit,
    onDismiss: () -> Unit,
) {
    ConfirmDialog(
        title = stringResource(R.string.sign_in_reject_title),
        message = stringResource(R.string.sign_in_reject_warning),
        confirmLabel = stringResource(R.string.sign_in_reject),
        destructive = true,
        onConfirm = onReject,
        onDismiss = onDismiss,
        confirmTag = SIGN_IN_REJECT_CONFIRM_TAG,
        protectInput = true,
    )
}

/** Whether the sign-in in [slotIdHex] still waits for a yes or no. */
internal fun DeviceManagement.awaitsAnswer(slotIdHex: String): Boolean =
    signIns.list.signIns.any {
        it.slotIdHex == slotIdHex && signInAnswerChoice(it) == SignInAnswerChoice.YesOrNo
    }
