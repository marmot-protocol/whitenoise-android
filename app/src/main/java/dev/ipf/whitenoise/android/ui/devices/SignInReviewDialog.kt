@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.devices

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.SignInResponseFfi
import dev.ipf.marmotkit.UnrecognizedSignInFfi
import dev.ipf.marmotkit.UnrecognizedSignInStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * Reviews one sign-in. Not now, Mine, don't link, This wasn't me (I don't recognize this for one from before this
 * device) and Dismiss are separate buttons that send separate answers, and closing the dialog with Back or a tap
 * outside sends none. Not now is offered only while the sign-in still waits, since MDK takes it once; Mine, don't
 * link only until it is given. All local review answers remain available when [canLink] is false (external signers),
 * while the body copy omits linking instructions. A missing or different key adds a separate rejection decision.
 * Re-reading an already answered sign-in abandons any decision still on screen.
 */
@Suppress("LongParameterList")
@Composable
internal fun SignInReviewDialog(
    signIn: UnrecognizedSignInFfi,
    onAnswer: (SignInResponseFfi) -> Unit,
    onClose: () -> Unit,
    mine: Boolean = false,
    onMine: () -> Unit = {},
    canLink: Boolean = true,
) {
    val choice = signInAnswerChoice(signIn)
    val rejectLabel = if (signIn.beforeThisDevice) R.string.sign_in_dont_recognize else R.string.sign_in_reject
    val link = canLink && signIn.otherPqKey && choice != SignInAnswerChoice.DismissOnly
    val review = signIn to canLink
    var step by remember(review) { mutableStateOf(SignInStep.Review) }
    val back = { step = SignInStep.Review }
    val reject = {
        if (signIn.otherPqKey) step = SignInStep.ConfirmRejection else onAnswer(SignInResponseFfi.REJECT)
    }
    val canDefer = signIn.state == UnrecognizedSignInStateFfi.PROMPT
    WhiteNoiseAlertDialog(
        onDismissRequest = onClose,
        closeKey = review,
        onDismissStep = if (step == SignInStep.Review) null else back,
        title = { Text(stringResource(step.title(signIn.beforeThisDevice, rejectLabel))) },
        text = {
            val message = step.message
            if (message == null) {
                SignInReviewText(signIn, choice, mine, canLink)
            } else {
                Text(stringResource(message), Modifier.fadingVerticalScroll())
            }
        },
        confirmButton = {
            when {
                step != SignInStep.Review ->
                    SignInKeyDecision(step, rejectLabel, onClose) { close { onAnswer(SignInResponseFfi.REJECT) } }
                choice == SignInAnswerChoice.DismissOnly ->
                    TextButton(
                        onClick = { onAnswer(SignInResponseFfi.DISMISS) },
                        modifier = Modifier.testTag(SIGN_IN_DISMISS_TAG),
                    ) { Text(stringResource(R.string.sign_in_dismiss)) }
                link ->
                    TextButton(
                        onClick = { step = SignInStep.LinkInstructions },
                        modifier = Modifier.testTag(SIGN_IN_LINK_TAG),
                    ) { Text(stringResource(R.string.link_request_link)) }
                else -> RejectButton(rejectLabel, reject)
            }
        },
        dismissButton = {
            SignInStepDismissals(step, back) {
                if (link) RejectButton(rejectLabel, reject)
                SignInReviewDismissals(choice, canDefer, onAnswer, onClose, if (mine) null else onMine)
            }
        },
    )
}

/** Keep local recognition, deferral, and closing independent from the link and reject decisions. */
@Composable
private fun SignInReviewDismissals(
    choice: SignInAnswerChoice,
    canDefer: Boolean,
    onAnswer: (SignInResponseFfi) -> Unit,
    onClose: () -> Unit,
    onMine: (() -> Unit)?,
) {
    if (canDefer && choice == SignInAnswerChoice.NotNowOrReject) {
        NotNowButton { onAnswer(SignInResponseFfi.NOT_NOW) }
    } else {
        TextButton(onClick = onClose, modifier = Modifier.testTag(SIGN_IN_CLOSE_TAG)) {
            Text(stringResource(R.string.close))
        }
    }
    if (canDefer && choice == SignInAnswerChoice.NotNowOrDontRecognize) {
        NotNowButton { onAnswer(SignInResponseFfi.NOT_NOW) }
    }
    if (choice == SignInAnswerChoice.NotNowOrReject && onMine != null) {
        TextButton(onClick = onMine, modifier = Modifier.testTag(SIGN_IN_MINE_TAG)) {
            Text(stringResource(R.string.sign_in_mine))
        }
    }
}

/** A changed key must never turn recognition into approval without comparing both devices. */
private enum class SignInStep(
    val message: Int?,
) {
    Review(null),
    LinkInstructions(R.string.sign_in_link_instructions),
    ConfirmRejection(R.string.sign_in_reject_warning),
    ;

    /** Keep the original warning specific to the device and the pending decision. */
    fun title(
        beforeThisDevice: Boolean,
        rejectLabel: Int,
    ): Int =
        when (this) {
            Review -> if (beforeThisDevice) R.string.sign_in_question_before else R.string.sign_in_question_new
            LinkInstructions -> R.string.link_request_link
            ConfirmRejection -> rejectLabel
        }
}

/** Cancel returns to the review without answering the sign-in. */
@Composable
private fun SignInStepDismissals(
    step: SignInStep,
    back: () -> Unit,
    review: @Composable () -> Unit,
) {
    when (step) {
        SignInStep.Review -> review()
        SignInStep.ConfirmRejection ->
            TextButton(onClick = back, modifier = Modifier.testTag("confirmation.cancel")) {
                Text(stringResource(R.string.cancel))
            }
        SignInStep.LinkInstructions -> Unit
    }
}

/** Pairing starts on the other device. This one must keep its key and approve the incoming comparison. */
@Composable
private fun SignInKeyDecision(
    step: SignInStep,
    rejectLabel: Int,
    onClose: () -> Unit,
    onReject: () -> Unit,
) {
    when (step) {
        SignInStep.LinkInstructions -> TextButton(onClick = onClose) { Text(stringResource(R.string.close)) }
        SignInStep.ConfirmRejection ->
            TextButton(
                onClick = onReject,
                modifier = Modifier.testTag(SIGN_IN_REJECT_CONFIRM_TAG),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text(stringResource(rejectLabel)) }
        SignInStep.Review -> Unit
    }
}

/** The Not now answer. */
@Composable
private fun NotNowButton(onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = Modifier.testTag(SIGN_IN_NOT_NOW_TAG)) {
        Text(stringResource(R.string.link_request_not_now))
    }
}

/** The answer that records the sign-in as not the user's, in the error colour. */
@Composable
private fun RejectButton(
    label: Int,
    onClick: () -> Unit,
) {
    TextButton(onClick = onClick, modifier = Modifier.testTag(SIGN_IN_REJECT_TAG)) {
        Text(stringResource(label), color = MaterialTheme.colorScheme.error)
    }
}

/**
 * The dialog's body: when the sign-in appeared, what it says it is, what the question means and what rejecting
 * does.
 */
@Composable
private fun SignInReviewText(
    signIn: UnrecognizedSignInFfi,
    choice: SignInAnswerChoice,
    mine: Boolean,
    canLink: Boolean,
) {
    val explain = choice != SignInAnswerChoice.DismissOnly && !signIn.otherPqKey
    Column(Modifier.fadingVerticalScroll(), verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
        signInWhen(signIn)?.let { Text(it) }
        signInSummary(signIn, mine).forEach { Text(it) }
        if (explain) {
            val detail =
                when {
                    signIn.beforeThisDevice && canLink -> R.string.sign_in_detail_before
                    signIn.beforeThisDevice -> R.string.sign_in_detail_before_external_signer
                    canLink -> R.string.sign_in_detail_new
                    else -> R.string.sign_in_detail_new_external_signer
                }
            Text(stringResource(detail))
        }
        if (signIn.previouslyLinkedHere) Text(stringResource(R.string.sign_in_previously_linked))
        if (explain) Text(stringResource(R.string.sign_in_reject_confirm))
    }
}
