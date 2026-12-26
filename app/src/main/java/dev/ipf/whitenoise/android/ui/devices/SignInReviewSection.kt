@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.devices

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.ipf.marmotkit.CompromiseWarningItemFfi
import dev.ipf.marmotkit.CompromiseWarningReasonFfi
import dev.ipf.marmotkit.UnrecognizedSignInFfi
import dev.ipf.marmotkit.UnrecognizedSignInStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.SignInListState
import dev.ipf.whitenoise.android.ui.settings.SettingsCallout
import dev.ipf.whitenoise.android.ui.settings.SettingsExplainer
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsList
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import java.time.format.FormatStyle

internal const val SIGN_INS_REVIEW_ROW_TAG = "sign_ins.review_row"
internal const val SIGN_INS_PAGE_TAG = "sign_ins.page"
internal const val SIGN_INS_CHECK_TAG = "sign_ins.check"
internal const val SIGN_INS_CHECK_FAILED_TAG = "sign_ins.check_failed"
internal const val SIGN_INS_START_FRESH_TAG = "sign_ins.start_fresh"
internal const val SIGN_IN_REJECT_CONFIRM_TAG = "sign_in.reject.confirm"
internal const val SIGN_IN_REJECT_TAG = "sign_in.reject"
internal const val SIGN_IN_DISMISS_TAG = "sign_in.dismiss"
internal const val SIGN_IN_MINE_TAG = "sign_in.mine"
internal const val COMPROMISE_WARNING_TAG = "devices.compromise_warning"
internal const val COMPROMISE_WARNING_DISMISS_TAG = "devices.compromise_warning.dismiss"

/**
 * What the review section needs: the sign-ins, the open warning, whether this device started fresh, busyness, and
 * the sign-ins answered Yes on this device.
 */
internal data class SignInReviewState(
    val list: SignInListState = SignInListState(),
    val warning: List<CompromiseWarningItemFfi> = emptyList(),
    val startedFresh: Boolean = false,
    val busy: Boolean = false,
    val mine: Set<String> = emptySet(),
    val linkHere: Boolean = false,
)

/** What the review section can ask its owner to do. */
internal data class SignInReviewActions(
    val onCheck: () -> Unit = {},
    val onMine: (UnrecognizedSignInFfi) -> Unit = {},
    val onReject: (UnrecognizedSignInFfi) -> Unit = {},
    val onDismiss: (UnrecognizedSignInFfi) -> Unit = {},
    val onStartFresh: () -> Unit = {},
    val onDismissWarning: () -> Unit = {},
)

/** Pinned bindings enumerate each reason. A new reason must be mapped before upgrading. */
internal fun compromiseWarningText(reason: CompromiseWarningReasonFfi): Int =
    when (reason) {
        CompromiseWarningReasonFfi.REJECTED_SIGN_IN -> R.string.compromise_warning_rejected
        CompromiseWarningReasonFfi.FOREIGN_OWN_SLOT_KEY_PACKAGE -> R.string.compromise_warning_foreign_key
    }

/** Counts only sign-ins still awaiting a Yes/No answer on this device. */
internal fun pendingSignInCount(
    list: SignInListState,
    mine: Set<String> = emptySet(),
): Int = list.signIns.count { signInAnswerChoice(it, it.slotIdHex in mine) == SignInAnswerChoice.YesOrNo }

/**
 * Status line for the compact Sign-ins to review hub row. Never claims "None found" before the first read finishes
 * or after a failed check, and counts only rows still awaiting a Yes/No decision.
 */
@Composable
internal fun signInReviewStatusSummary(
    list: SignInListState,
    mine: Set<String> = emptySet(),
): String {
    val pending = pendingSignInCount(list, mine)
    return when {
        !list.loaded && !list.checkFailed -> stringResource(R.string.sign_ins_status_checking)
        list.checkFailed && pending > 0 ->
            pluralStringResource(R.plurals.sign_ins_status_count_refresh_failed, pending, pending)
        list.checkFailed -> stringResource(R.string.sign_ins_status_check_failed)
        pending > 0 -> pluralStringResource(R.plurals.sign_ins_status_count, pending, pending)
        else -> stringResource(R.string.sign_ins_status_none)
    }
}

/**
 * Pushed sub-page for checking and answering unrecognized sign-ins off the main hub, so confirming a rejection
 * opens its dialog over a full page rather than stacking a dialog over a sheet.
 */
@Composable
internal fun SignInReviewPage(
    state: SignInReviewState,
    actions: SignInReviewActions,
    onBack: () -> Unit,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(state.list.checkFailed, state.list.checking) {
        if (state.list.checkFailed && !state.list.checking) {
            listState.scrollToItem(0)
        }
    }
    BackHandler(onBack = onBack)
    SettingsScaffold(title = stringResource(R.string.sign_ins_section), onBack = onBack) {
        SettingsList(modifier = Modifier.testTag(SIGN_INS_PAGE_TAG), state = listState) {
            signInReview(state, actions)
        }
    }
}

/**
 * The sign-ins this device does not recognize, each asking its question in place, with the check that looks for more. A
 * check that reached no relay says so above whatever was listed before; it never empties the list. A device with
 * sign-ins from before it and nothing answered is also offered a start without linking, and one that took it is told
 * what that means.
 */
internal fun LazyListScope.signInReview(
    state: SignInReviewState,
    actions: SignInReviewActions,
) {
    if (state.list.checkFailed) {
        item(key = "sign-ins.check-failed") {
            SettingsCallout(
                text = stringResource(R.string.sign_ins_check_failed),
                isError = true,
                modifier = Modifier.testTag(SIGN_INS_CHECK_FAILED_TAG).semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
    if (state.startedFresh) {
        item(key = "sign-ins.started-fresh") { SettingsExplainer(stringResource(R.string.started_fresh_note)) }
    }
    val checking = (!state.list.loaded && !state.list.checkFailed) || state.list.checking
    item(key = "sign-ins.rows") {
        SettingsGroup {
            actionRow(
                "check_sign_ins",
                R.string.sign_ins_check,
                actions.onCheck,
                iconRes = R.drawable.ic_refresh,
                explanationRes = R.string.sign_ins_check_detail,
                subtitleRes = R.string.sign_ins_status_checking.takeIf { checking },
                modifier = Modifier.testTag(SIGN_INS_CHECK_TAG),
                enabled = (state.list.loaded || state.list.checkFailed) && !state.busy && !state.list.checking,
            )
            state.list.signIns.forEach { signIn ->
                row(signIn.slotIdHex) { context -> SignInRow(context, signIn, state, actions) }
            }
            if (offersStartFresh(state)) {
                actionRow(
                    "start_fresh",
                    R.string.start_fresh_title,
                    actions.onStartFresh,
                    iconRes = R.drawable.ic_device,
                    explanationRes = R.string.start_fresh_detail,
                    subtitleRes = R.string.start_fresh_detail,
                    modifier = Modifier.testTag(SIGN_INS_START_FRESH_TAG),
                    enabled = !state.busy,
                )
            }
        }
    }
}

/**
 * Whether a fresh start is offered: this device found sign-ins from before it that still wait for an answer, and
 * it has not already started fresh. MDK decides whether the call is allowed; this only avoids offering it when
 * there is nothing it would apply to.
 */
internal fun offersStartFresh(state: SignInReviewState): Boolean =
    !state.startedFresh &&
        state.list.signIns.any { it.beforeThisDevice && it.state == UnrecognizedSignInStateFfi.PROMPT }

/** When a sign-in appeared, or was last seen for one from before this device; null when MDK gave no usable stamp. */
@Composable
internal fun signInWhen(signIn: UnrecognizedSignInFfi): String? =
    if (signIn.beforeThisDevice) {
        signInDate(signIn.lastSeenAt)?.let { stringResource(R.string.sign_in_last_seen, it) }
    } else {
        signInDate(signIn.appearedAt)?.let { stringResource(R.string.sign_in_appeared, it) }
    }

/**
 * What MDK knows about a sign-in, one fact per line. The app name is written by whoever published the sign-in, so it
 * is never shown as a fact or a title.
 */
@Composable
internal fun signInSummary(signIn: UnrecognizedSignInFfi): List<String> =
    buildList {
        signInWhen(signIn)?.let(::add)
        val claim = signInClientClaim(signIn.client)?.let { stringResource(R.string.sign_in_claim, it) }
        add(claim ?: stringResource(R.string.sign_in_unknown_client))
        if (!signIn.signedIn) add(stringResource(R.string.sign_in_signed_out))
        if (signIn.previouslyLinkedHere) add(stringResource(R.string.sign_in_previously_linked))
    }

/** Which answers a sign-in's row offers, decided by MDK's state and what the user already said on this device. */
internal enum class SignInAnswerChoice {
    /** Another device answered: only clearing the row is offered. */
    DismissOnly,

    /** The user said it is theirs: the row says how to link it. */
    Mine,

    /** It still waits for the user's yes or no. */
    YesOrNo,
}

/** The answers offered for [signIn]; [mine] marks one the user already called theirs. */
internal fun signInAnswerChoice(
    signIn: UnrecognizedSignInFfi,
    mine: Boolean = false,
): SignInAnswerChoice =
    when (signIn.state) {
        UnrecognizedSignInStateFfi.LINKED_ELSEWHERE,
        UnrecognizedSignInStateFfi.REJECTED_ELSEWHERE,
        -> SignInAnswerChoice.DismissOnly
        UnrecognizedSignInStateFfi.PROMPT,
        UnrecognizedSignInStateFfi.NOT_NOW,
        -> if (mine) SignInAnswerChoice.Mine else SignInAnswerChoice.YesOrNo
    }

/** [epochSeconds] as a local medium date and short time; null when MDK gave no usable stamp. */
private fun signInDate(epochSeconds: ULong): String? =
    IdentityFormatter
        .dateTime(epochSeconds, dateStyle = FormatStyle.MEDIUM, timeStyle = FormatStyle.SHORT)
        .takeIf(String::isNotEmpty)
