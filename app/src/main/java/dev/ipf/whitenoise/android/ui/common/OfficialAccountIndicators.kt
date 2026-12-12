package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.OfficialAccounts

internal const val OFFICIAL_VERIFIED_BADGE_TAG = "official_account.verified_badge"
internal const val OFFICIAL_VERIFIED_BADGE_COMPACT_TAG = "official_account.verified_badge_compact"
internal const val BRAND_IMPERSONATION_BANNER_TAG = "official_account.impersonation_banner"

private val OfficialBadgeHorizontalPadding = 10.dp
private val OfficialBadgeVerticalPadding = 4.dp
private val OfficialBadgeIconGap = 4.dp
private val OfficialBadgeIconSize = 16.dp
private val OfficialBadgeCompactHorizontalPadding = 6.dp
private val OfficialBadgeCompactVerticalPadding = 2.dp
private val OfficialBadgeCompactIconGap = 3.dp
private val OfficialBadgeCompactIconSize = 12.dp

/**
 * Monochrome Material 3 verified capsule badge for hardcoded official White Noise / Marmot accounts.
 *
 * Both the full pill (`compact = false`) and the compact inline chip (`compact = true`) use a high-contrast
 * `primary`/`onPrimary` capsule with the localized "Official" label so neither a display-name emoji nor the
 * muted `onSurfaceVariant` NIP-05 checkmark can be mistaken for an official account marker.
 */
@Suppress("FunctionNaming")
@Composable
fun OfficialVerifiedBadge(
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val accessibleDescription = stringResource(R.string.official_account_badge_content_description)
    val horizontalPadding = if (compact) OfficialBadgeCompactHorizontalPadding else OfficialBadgeHorizontalPadding
    val verticalPadding = if (compact) OfficialBadgeCompactVerticalPadding else OfficialBadgeVerticalPadding
    val iconGap = if (compact) OfficialBadgeCompactIconGap else OfficialBadgeIconGap
    val iconSize = if (compact) OfficialBadgeCompactIconSize else OfficialBadgeIconSize
    val labelStyle = if (compact) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium
    val tag = if (compact) OFFICIAL_VERIFIED_BADGE_COMPACT_TAG else OFFICIAL_VERIFIED_BADGE_TAG
    Surface(
        modifier =
            modifier
                .semantics(mergeDescendants = true) { contentDescription = accessibleDescription }
                .testTag(tag),
        shape = CircleShape,
        color = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = horizontalPadding, vertical = verticalPadding),
            horizontalArrangement = Arrangement.spacedBy(iconGap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_verified_filled),
                contentDescription = null,
                modifier = Modifier.size(iconSize),
            )
            Text(
                text = stringResource(R.string.official_account_badge_label),
                style = labelStyle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** High-contrast caution callout shown when an unverified account mimics White Noise, Marmot, or support. */
@Suppress("FunctionNaming")
@Composable
fun BrandImpersonationBanner(modifier: Modifier = Modifier) {
    WhiteNoiseCallout(
        modifier = modifier.testTag(BRAND_IMPERSONATION_BANNER_TAG),
        title = stringResource(R.string.brand_impersonation_warning_title),
        text = stringResource(R.string.brand_impersonation_warning_body),
        icon = R.drawable.ic_warning,
        isError = true,
    )
}

/** Renders either [OfficialVerifiedBadge] or [BrandImpersonationBanner] for a resolved account identity. */
@Suppress("FunctionNaming")
@Composable
fun OfficialAccountTrustStatus(
    accountIdHexOrNpub: String?,
    displayName: String?,
    nip05: String? = null,
    modifier: Modifier = Modifier,
    allowImpersonationWarning: Boolean = true,
) {
    when {
        OfficialAccounts.isOfficialAccount(accountIdHexOrNpub) -> OfficialVerifiedBadge(modifier = modifier)
        allowImpersonationWarning &&
            OfficialAccounts.isSuspectedBrandImpersonator(accountIdHexOrNpub, displayName, nip05) ->
            BrandImpersonationBanner(modifier = modifier)
    }
}
