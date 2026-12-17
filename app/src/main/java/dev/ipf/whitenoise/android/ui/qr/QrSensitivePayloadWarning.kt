@file:Suppress("FunctionNaming") // Composable functions use framework naming.

package dev.ipf.whitenoise.android.ui.qr

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.SensitiveQrKind
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseOutlinedButton
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder

internal const val QR_SENSITIVE_WARNING_TAG = "qr_scanner.sensitive_warning"
internal const val QR_SENSITIVE_SCAN_AGAIN_TAG = "qr_scanner.sensitive_scan_again"
internal const val QR_SENSITIVE_CLOSE_TAG = "qr_scanner.sensitive_close"

private val WarningCardMaxWidth = 520.dp
private val WarningBadgeSize = 48.dp
private val WarningIconSize = 24.dp

/** Maps a blocked [SensitiveQrKind] to its fallback toast notice when resolved outside the scanner card. */
@StringRes
internal fun SensitiveQrKind.warningToastRes(): Int =
    when (this) {
        SensitiveQrKind.PrivateKey -> R.string.toast_blocked_private_key_qr
        SensitiveQrKind.RemoteSignerGrant,
        SensitiveQrKind.PrivilegedAccountAction,
        -> R.string.toast_blocked_account_access_qr
    }

/** Maps a blocked [SensitiveQrKind] to the anti-phishing card title. */
@StringRes
internal fun SensitiveQrKind.warningTitleRes(): Int =
    when (this) {
        SensitiveQrKind.PrivateKey -> R.string.qr_blocked_private_key_title
        SensitiveQrKind.RemoteSignerGrant,
        SensitiveQrKind.PrivilegedAccountAction,
        -> R.string.qr_blocked_account_access_title
    }

/** Maps a blocked [SensitiveQrKind] to the anti-phishing explanation shown in the scanner. */
@StringRes
internal fun SensitiveQrKind.warningBodyRes(): Int =
    when (this) {
        SensitiveQrKind.PrivateKey -> R.string.qr_blocked_private_key_body
        SensitiveQrKind.RemoteSignerGrant -> R.string.qr_blocked_remote_signer_body
        SensitiveQrKind.PrivilegedAccountAction -> R.string.qr_blocked_privileged_uri_body
    }

/**
 * High-contrast Monochrome Material 3 anti-phishing card shown inside the QR scanner when a contact/profile scan reads
 * a private key, remote-signer grant, or reserved privileged account-action URI. Keeps both safe recovery actions
 * reachable at large font scales and in short landscape windows.
 */
@Composable
internal fun QrSensitivePayloadWarningCard(
    kind: SensitiveQrKind,
    onScanAgain: () -> Unit,
    onDismiss: () -> Unit,
    verticalMargin: Dp,
) {
    Box(Modifier.padding(horizontal = WhiteNoiseSpacing.Section, vertical = verticalMargin)) {
        Surface(
            modifier =
                Modifier
                    .widthIn(max = WarningCardMaxWidth)
                    .fillMaxWidth()
                    .testTag(QR_SENSITIVE_WARNING_TAG)
                    .semantics { liveRegion = LiveRegionMode.Assertive },
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
            border = amoledOutlineBorder(),
        ) {
            Column(
                modifier =
                    Modifier
                        .fadingVerticalScroll(rememberScrollState(), backdrop = null)
                        .padding(WhiteNoiseSpacing.Section),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.FormField),
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.size(WarningBadgeSize),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(painterResource(R.drawable.ic_warning), null, Modifier.size(WarningIconSize))
                    }
                }
                Text(
                    text = stringResource(kind.warningTitleRes()),
                    style = MaterialTheme.typography.titleLarge,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = stringResource(kind.warningBodyRes()),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
                    WhiteNoiseButton(onScanAgain, Modifier.fillMaxWidth().testTag(QR_SENSITIVE_SCAN_AGAIN_TAG)) {
                        Text(stringResource(R.string.qr_scan_again))
                    }
                    WhiteNoiseOutlinedButton(onDismiss, Modifier.fillMaxWidth().testTag(QR_SENSITIVE_CLOSE_TAG)) {
                        Text(stringResource(R.string.close))
                    }
                }
            }
        }
    }
}
