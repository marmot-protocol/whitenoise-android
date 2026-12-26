@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.devices

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButtonDefaults
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCallout
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseScaffold
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTopBar
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTopBarNavigation
import dev.ipf.whitenoise.android.ui.common.whiteNoiseVerticalScroll
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme
import dev.ipf.whitenoise.android.ui.theme.statusColors

private val ConsentButtonBorderWidth = 1.5.dp
private const val CONSENT_DISABLED_OUTLINE_ALPHA = 0.38f

/** Full-screen consent step shown before emoji comparison: profile card, access summary, scam callout, and actions. */
@Suppress("LongParameterList")
@Composable
internal fun DeviceLinkConsentPage(
    profile: DeviceLinkConsentProfile,
    time: String,
    onCall: Boolean,
    canContinue: Boolean,
    error: Int?,
    onContinue: () -> Unit,
    onClose: () -> Unit,
    onReport: () -> Unit,
    countdownSeconds: Int = 0,
) {
    WhiteNoiseScaffold(
        topBar = {
            WhiteNoiseTopBar(
                title = stringResource(R.string.link_consent_title),
                onBack = onClose,
                navigation = WhiteNoiseTopBarNavigation.Close,
            )
        },
    ) { padding ->
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .whiteNoiseVerticalScroll()
                    .padding(WhiteNoiseSpacing.CompactScreenMargin),
            verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.FormField),
        ) {
            DeviceLinkConsentProfileCard(profile = profile, time = time)
            Text(
                text = stringResource(R.string.link_consent_access),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            DeviceLinkScamCallout(text = stringResource(R.string.link_consent_scam))
            if (onCall) {
                WhiteNoiseCallout(
                    text = stringResource(R.string.link_consent_on_call),
                    icon = R.drawable.ic_warning,
                    isError = true,
                )
            }
            error?.let {
                WhiteNoiseCallout(
                    modifier =
                        Modifier
                            .testTag(DEVICE_LINK_CONSENT_FAILED_TAG)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    text = stringResource(it),
                    icon = R.drawable.ic_error,
                    isError = true,
                )
            }
            DeviceLinkConsentActions(
                canContinue = canContinue,
                countdownSeconds = if (onCall && !canContinue) countdownSeconds else 0,
                onContinue = onContinue,
                onReport = onReport,
            )
        }
    }
}

/** Scam warning box with an amber outline on pure-black AMOLED surfaces. */
@Composable
private fun DeviceLinkScamCallout(text: String) {
    val amoled = isAmoledSurfaceTheme()
    val warning = MaterialTheme.statusColors.warning
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = if (amoled) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.surfaceContainer,
        contentColor = if (amoled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
        border = if (amoled) BorderStroke(1.dp, warning) else BorderStroke(1.dp, warning.copy(alpha = 0.45f)),
        shape = MaterialTheme.shapes.large,
    ) {
        Row(
            modifier = Modifier.padding(WhiteNoiseSpacing.CompactScreenMargin),
            horizontalArrangement = Arrangement.spacedBy(Dimens.spaceMd),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                painterResource(R.drawable.ic_warning),
                contentDescription = null,
                tint = warning,
                modifier = Modifier.size(24.dp),
            )
            Text(text, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/** Summarizes the profile and request timestamp on a quiet card at the top of consent. */
@Composable
private fun DeviceLinkConsentProfileCard(
    profile: DeviceLinkConsentProfile,
    time: String,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color =
            if (isAmoledSurfaceTheme()) {
                MaterialTheme.colorScheme.surface
            } else {
                MaterialTheme.colorScheme.surfaceContainerLow
            },
        border = amoledOutlineBorder(),
        shape = MaterialTheme.shapes.large,
    ) {
        Row(
            modifier = Modifier.padding(WhiteNoiseSpacing.CompactScreenMargin),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimens.spaceMd),
        ) {
            Avatar(
                title = profile.name,
                seed = profile.seed,
                size = 44.dp,
                pictureUrl = profile.avatarUrl,
                pictureDomain = AvatarImageLoader.publicProfiles(),
            )
            Column(verticalArrangement = Arrangement.spacedBy(Dimens.spaceXxs)) {
                Text(profile.name, style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(R.string.link_consent_requested_at, time),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** Equal-weight semantic M3 outlined buttons across Light, Dark, and AMOLED. */
@Composable
private fun DeviceLinkConsentActions(
    canContinue: Boolean,
    countdownSeconds: Int,
    onContinue: () -> Unit,
    onReport: () -> Unit,
) {
    val container = if (isAmoledSurfaceTheme()) MaterialTheme.colorScheme.surface else Color.Transparent
    val errorColor = MaterialTheme.colorScheme.error
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(Dimens.spaceMd),
    ) {
        ConsentProceedButton(
            containerColor = container,
            enabled = canContinue,
            countdownSeconds = countdownSeconds,
            onClick = onContinue,
        )
        OutlinedButton(
            onClick = onReport,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = WhiteNoiseButtonDefaults.TaskHeight)
                    .testTag(DEVICE_LINK_DECLINE_TAG),
            colors =
                ButtonDefaults.outlinedButtonColors(
                    containerColor = container,
                    contentColor = errorColor,
                ),
            border = BorderStroke(ConsentButtonBorderWidth, errorColor),
            contentPadding = WhiteNoiseButtonDefaults.TaskContentPadding,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_block),
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            Text(stringResource(R.string.link_consent_decline), textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun ConsentProceedButton(
    containerColor: Color,
    enabled: Boolean,
    countdownSeconds: Int,
    onClick: () -> Unit,
) {
    val contentColor = MaterialTheme.colorScheme.onSurface
    val alpha = if (enabled) 1f else CONSENT_DISABLED_OUTLINE_ALPHA
    val label =
        if (!enabled && countdownSeconds > 0) {
            stringResource(R.string.link_consent_wait_seconds, countdownSeconds)
        } else {
            stringResource(R.string.link_consent_with_me)
        }
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = WhiteNoiseButtonDefaults.TaskHeight)
                .testTag(DEVICE_LINK_WITH_ME_TAG),
        colors =
            ButtonDefaults.outlinedButtonColors(
                containerColor = containerColor,
                contentColor = contentColor,
                disabledContainerColor = containerColor,
                disabledContentColor = contentColor.copy(alpha = CONSENT_DISABLED_OUTLINE_ALPHA),
            ),
        border = BorderStroke(ConsentButtonBorderWidth, contentColor.copy(alpha = alpha)),
        contentPadding = WhiteNoiseButtonDefaults.TaskContentPadding,
    ) { Text(label, textAlign = TextAlign.Center) }
}
