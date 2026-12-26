@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.PeerKeyDecision
import dev.ipf.whitenoise.android.state.PeerKeyNotice
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme

/** Quiet inline row for a non-blocking changed key; tapping explains what happened and lets the user hide it. */
@Suppress("LongParameterList")
@Composable
internal fun PeerKeyChangedInlineNotice(
    notice: PeerKeyNotice,
    npub: String,
    contactName: String?,
    name: String?,
    busy: Boolean,
    failed: Boolean,
    onRetry: (() -> Unit)?,
    decide: (PeerKeyDecision) -> Unit,
) {
    var showDetails by remember(notice) { mutableStateOf(false) }
    val enabled = !busy && npub.isNotEmpty()
    val hasError = failed || npub.isEmpty()
    val scheme = MaterialTheme.colorScheme
    Surface(
        onClick = { showDetails = true },
        enabled = enabled,
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = WhiteNoiseSpacing.CompactScreenMargin,
                    vertical = WhiteNoiseSpacing.NoticeVerticalInset,
                ).testTag("peer.key.warning"),
        color = if (isAmoledSurfaceTheme()) scheme.surface else scheme.surfaceContainer,
        contentColor = scheme.onSurfaceVariant,
        border = amoledOutlineBorder(),
        shape = MaterialTheme.shapes.large,
    ) {
        PeerKeyChangedInlineRowBody(contactName, name, hasError, busy, onRetry)
    }
    if (showDetails) {
        PeerKeyChangedInfoDialog(
            npub = npub,
            name = name,
            onDismiss = { showDetails = false },
            onHide = {
                showDetails = false
                decide(PeerKeyDecision.DISMISS)
            },
        )
    }
}

/** Keeps the changed-key warning visible on failure and surfaces retry cleanly alongside it. */
@Composable
private fun PeerKeyChangedInlineRowBody(
    contactName: String?,
    name: String?,
    hasError: Boolean,
    busy: Boolean,
    onRetry: (() -> Unit)?,
) {
    val headline =
        when {
            hasError -> peerKeyTitle(missing = false, contactName = contactName)
            name != null -> "\u2068${stringResource(R.string.peer_key_changed_inline_named, name)}\u2069"
            else -> stringResource(R.string.peer_key_changed_inline)
        }
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 48.dp)
                .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin, vertical = Dimens.spaceMd),
        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceMd),
        verticalAlignment = if (hasError) Alignment.Top else Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(if (hasError) R.drawable.ic_warning else R.drawable.ic_info),
            contentDescription = null,
            tint = if (hasError) MaterialTheme.colorScheme.error else LocalContentColor.current,
            modifier = Modifier.size(20.dp),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
            Text(headline, style = MaterialTheme.typography.bodyMedium)
            if (hasError) {
                Text(
                    stringResource(R.string.peer_key_notice_update_failed),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                if (onRetry != null) {
                    TextButton(onClick = onRetry, enabled = !busy) {
                        Text(stringResource(R.string.peer_key_try_again))
                    }
                }
            }
        }
    }
}

/** Concise explanation for a non-blocking changed key; hiding never accepts a new key. */
@Composable
private fun PeerKeyChangedInfoDialog(
    npub: String,
    name: String?,
    onDismiss: () -> Unit,
    onHide: () -> Unit,
) {
    ConfirmDialog(
        title = stringResource(R.string.peer_key_changed_dialog_title),
        message =
            name?.let { stringResource(R.string.peer_key_changed_info_named, it) }
                ?: stringResource(R.string.peer_key_changed_info_unnamed),
        identity = { PeerKeyIdentity(IdentityFormatter.short(npub)) },
        confirmLabel = stringResource(R.string.peer_key_hide_notice),
        dismissLabel = stringResource(R.string.close),
        onConfirm = onHide,
        onDismiss = onDismiss,
        destructive = false,
        protectInput = true,
        emojiLabels = false,
        scrollTitleWithBody = true,
    )
}

/** Direct confirmation for a held changed-key alert across invites, profiles, and held chats. */
@Composable
internal fun PeerKeyChangedConfirmDialog(
    npub: String,
    contactName: String?,
    name: String?,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    ConfirmDialog(
        title = peerKeyTitle(missing = false, contactName = contactName),
        message =
            name?.let { stringResource(R.string.peer_key_changed_confirm_named, it) }
                ?: stringResource(R.string.peer_key_changed_confirm_unnamed),
        identity = { PeerKeyIdentity(IdentityFormatter.short(npub)) },
        confirmLabel = stringResource(R.string.peer_key_confirm),
        dismissLabel = stringResource(R.string.cancel),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        destructive = false,
        protectInput = true,
        emojiLabels = false,
        scrollTitleWithBody = true,
    )
}

/** Dispatches to the missing-key or held-changed-key review dialog for [notice]. */
@Composable
internal fun PeerKeyCardReview(
    notice: PeerKeyNotice,
    npub: String,
    contactName: String?,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onDecision: (PeerKeyDecision) -> Unit,
) {
    if (notice.alert.observedPqKeyHashHex == null) {
        PeerKeyMissingReview(
            notice = notice,
            npub = npub,
            contactName = contactName,
            onDismiss = onDismiss,
            onContinue = { onDecision(PeerKeyDecision.CONFIRM) },
            onHide = { onDecision(PeerKeyDecision.DISMISS) },
            confirmEnabled = enabled,
        )
    } else {
        PeerKeyChangedConfirmDialog(npub, contactName, warningDisplayName(contactName), onDismiss = onDismiss) {
            onDecision(PeerKeyDecision.CONFIRM)
        }
    }
}
