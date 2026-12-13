package dev.ipf.whitenoise.android.ui.common

import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.LookalikeMatch
import dev.ipf.whitenoise.android.core.LookalikeReason
import dev.ipf.whitenoise.android.core.LookalikeSeverity
import dev.ipf.whitenoise.android.core.OfficialAccounts
import dev.ipf.whitenoise.android.state.ImpersonationDetectionInput
import dev.ipf.whitenoise.android.state.LookalikeMatchRequest
import dev.ipf.whitenoise.android.state.detectLookalikeImpersonation
import dev.ipf.whitenoise.android.state.lookalikeDismissalPreferences
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val LOOKALIKE_WARNING_BANNER_TAG = "lookalike-warning-banner"
internal const val LOOKALIKE_WARNING_DISMISS_TAG = "lookalike-warning-dismiss"

/**
 * Monochrome Material 3 callout warning that an unknown sender's name or NIP-05 mimics an existing
 * trusted contact while using a different public key. Caution-level warnings offer a local Dismiss action.
 */
@Suppress("FunctionNaming")
@Composable
internal fun LookalikeWarningBanner(
    match: LookalikeMatch,
    modifier: Modifier = Modifier,
    onDismiss: (() -> Unit)? = null,
) {
    val isHigh = match.severity == LookalikeSeverity.High
    val titleRes = if (isHigh) R.string.lookalike_warning_high_title else R.string.lookalike_warning_caution_title
    val bodyRes = lookalikeBodyStringRes(match.reason)
    val showDismiss = !isHigh && onDismiss != null
    WhiteNoiseCallout(
        modifier = modifier.testTag(LOOKALIKE_WARNING_BANNER_TAG),
        title = stringResource(titleRes),
        text = stringResource(bodyRes, match.matchedDisplayLabel),
        icon = R.drawable.ic_warning,
        isError = isHigh,
        content =
            if (showDismiss) {
                {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.align(Alignment.End).testTag(LOOKALIKE_WARNING_DISMISS_TAG),
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
                    ) {
                        Text(stringResource(R.string.dismiss))
                    }
                }
            } else {
                null
            },
    )
}

/**
 * Observes local trusted contacts and dismissals and computes a lookalike match off the main thread.
 * Waits while the active account's [LocalFollowedPeople] snapshot is still loading; non-active bound
 * accounts (such as notification-routed invites) fall back to an empty follow set so saved nicknames
 * and active DMs still evaluate.
 */
@Composable
internal fun rememberLookalikeMatch(
    request: LookalikeMatchRequest,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
): LookalikeMatch? {
    val accountRef = request.accountRef
    val activeAccountRef = request.appState.activeAccountRef
    val followedIds =
        when {
            accountRef == null -> null
            accountRef == activeAccountRef -> LocalFollowedPeople.current.idsForAccount(accountRef)
            else -> emptySet()
        }
    val dismissedSnapshot by request.appState.lookalikeDismissalPreferences.state
        .collectAsState()
    val profileRevision = request.appState.profileRevisionForCompose
    val controller = request.appState.chatsController?.takeIf { it.boundAccountRef == accountRef }
    val chatItemsSnapshot = controller?.let { it.items + it.archivedItems }
    val match by produceState<LookalikeMatch?>(
        initialValue = null,
        key1 = request,
        key2 = followedIds to dismissedSnapshot,
        key3 = Triple(profileRevision, chatItemsSnapshot, dispatcher),
    ) {
        value = null
        val ready = followedIds != null && accountRef != null && request.candidateHex != null
        if (ready) {
            value =
                withContext(dispatcher) {
                    request.appState.detectLookalikeImpersonation(
                        ImpersonationDetectionInput(
                            accountRef = accountRef,
                            candidateHex = request.candidateHex,
                            labels = request.candidateLabels,
                            nip05 = request.candidateNip05,
                            followedAccountIds = requireNotNull(followedIds),
                            dismissedSnapshot = dismissedSnapshot,
                            chatItemsSnapshot = chatItemsSnapshot,
                        ),
                    )
                }
        }
    }
    return match
}

/** True when [OfficialAccountTrustStatus] already covers this account as official or a brand impersonator. */
internal fun isOfficialOrBrandImpersonator(
    accountIdHex: String?,
    displayName: String?,
    nip05: String?,
): Boolean {
    if (accountIdHex == null) return false
    return OfficialAccounts.isOfficialAccount(accountIdHex) ||
        OfficialAccounts.isSuspectedBrandImpersonator(accountIdHex, displayName, nip05)
}

/** Maps each detection heuristic to the localized warning body string resource. */
private fun lookalikeBodyStringRes(reason: LookalikeReason): Int =
    when (reason) {
        LookalikeReason.Homoglyph -> R.string.lookalike_warning_homoglyph_body
        LookalikeReason.Nip05DomainLookalike -> R.string.lookalike_warning_nip05_body
        LookalikeReason.ExactSkeleton,
        LookalikeReason.NearMatch,
        -> R.string.lookalike_warning_name_body
    }
