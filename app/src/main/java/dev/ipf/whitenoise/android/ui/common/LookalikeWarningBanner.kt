package dev.ipf.whitenoise.android.ui.common

import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.LookalikeMatch
import dev.ipf.whitenoise.android.core.LookalikeReason
import dev.ipf.whitenoise.android.core.LookalikeSeverity
import dev.ipf.whitenoise.android.core.OfficialAccounts

internal const val LOOKALIKE_WARNING_BANNER_TAG = "lookalike-warning-banner"
internal const val LOOKALIKE_WARNING_DISMISS_TAG = "lookalike-warning-dismiss"

/**
 * Monochrome Material 3 callout warning that an unknown sender's profile resembles an existing
 * trusted contact while using a different public key. Caution-level warnings offer a local Dismiss action.
 */
@Suppress("FunctionNaming")
@Composable
internal fun LookalikeWarningBanner(
    match: LookalikeMatch,
    modifier: Modifier = Modifier,
    dismissEnabled: Boolean = true,
    onDismiss: (() -> Unit)? = null,
) {
    val isHigh = match.severity == LookalikeSeverity.High
    val titleRes = match.lookalikeTitle()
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
                        enabled = dismissEnabled,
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

/** Shared short label in a person row and on the corresponding full banner. */
internal fun LookalikeMatch.lookalikeTitle(): Int =
    when {
        severity == LookalikeSeverity.High -> R.string.lookalike_warning_high_title
        reason == LookalikeReason.Nip05DomainLookalike -> R.string.lookalike_warning_address_title
        reason == LookalikeReason.ProfilePictureLookalike -> R.string.lookalike_warning_picture_title
        else -> R.string.lookalike_warning_caution_title
    }

/** Maps each detection heuristic to the localized warning body string resource. */
private fun lookalikeBodyStringRes(reason: LookalikeReason): Int =
    when (reason) {
        LookalikeReason.Homoglyph -> R.string.lookalike_warning_homoglyph_body
        LookalikeReason.Nip05DomainLookalike -> R.string.lookalike_warning_nip05_body
        LookalikeReason.ProfilePictureLookalike -> R.string.lookalike_warning_picture_body
        LookalikeReason.ExactSkeleton,
        LookalikeReason.NearMatch,
        -> R.string.lookalike_warning_name_body
    }
