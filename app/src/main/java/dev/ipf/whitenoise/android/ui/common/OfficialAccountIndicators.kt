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
private val OfficialBadgeCompactSize = 16.dp

/**
 * Monochrome Material 3 verified badge for hardcoded official White Noise / Marmot accounts.
 *
 * The full pill (`compact = false`) uses the high-contrast `primary`/`onPrimary` capsule so it stays clearly
 * distinct from the muted `onSurfaceVariant` NIP-05 checkmark. The `compact = true` variant renders an inline
 * `primary`-tinted seal beside row and header titles.
 */
@Suppress("FunctionNaming")
@Composable
fun OfficialVerifiedBadge(
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val accessibleDescription = stringResource(R.string.official_account_badge_content_description)
    if (compact) {
        Icon(
            painter = painterResource(R.drawable.ic_verified_filled),
            contentDescription = accessibleDescription,
            modifier = modifier.size(OfficialBadgeCompactSize).testTag(OFFICIAL_VERIFIED_BADGE_COMPACT_TAG),
            tint = MaterialTheme.colorScheme.primary,
        )
        return
    }
    Surface(
        modifier =
            modifier
                .semantics(mergeDescendants = true) { contentDescription = accessibleDescription }
                .testTag(OFFICIAL_VERIFIED_BADGE_TAG),
        shape = CircleShape,
        color = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary,
    ) {
        Row(
            modifier =
                Modifier.padding(
                    horizontal = OfficialBadgeHorizontalPadding,
                    vertical = OfficialBadgeVerticalPadding,
                ),
            horizontalArrangement = Arrangement.spacedBy(OfficialBadgeIconGap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_verified_filled),
                contentDescription = null,
                modifier = Modifier.size(OfficialBadgeIconSize),
            )
            Text(
                text = stringResource(R.string.official_account_badge_label),
                style = MaterialTheme.typography.labelMedium,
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
