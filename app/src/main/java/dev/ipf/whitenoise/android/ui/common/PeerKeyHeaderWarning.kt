package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.PeerKeyDecision
import dev.ipf.whitenoise.android.ui.theme.statusColors

/** Reserve the first action slot for a warning, leaving the other shortcuts their existing capacity. */
@Composable
internal fun RowScope.PeerKeyHeaderActions(
    warning: PeerKeyWarningState?,
    capacity: Int,
    actions: @Composable RowScope.(Int) -> Unit,
) {
    if (warning != null) PeerKeyHeaderWarning(warning)
    val available = if (warning == null) capacity else (capacity - 1).coerceAtLeast(0)
    actions(available)
}

/** The header gives a missing-key warning its own accessible action without taking a transcript row. */
@Composable
private fun PeerKeyHeaderWarning(warning: PeerKeyWarningState) {
    val (notice, npub) = warning.presentation ?: return
    val pinned = notice.alert.pinnedPqKeyHashHex != null
    key(notice, npub) {
        var open by remember { mutableStateOf(false) }
        SlotIconButton(
            onClick = { open = true },
            enabled = !warning.busy,
            modifier = Modifier.testTag("peer.key.header.warning").semantics { liveRegion = LiveRegionMode.Polite },
            contentColor = if (pinned) MaterialTheme.colorScheme.error else MaterialTheme.statusColors.warning,
        ) {
            Icon(
                painterResource(R.drawable.ic_warning),
                contentDescription = peerKeyTitle(missing = true, contactName = warning.contactName, pinned = pinned),
            )
        }
        if (open) {
            val onDismiss = { open = false }
            PeerKeyMissingReview(
                notice = notice,
                npub = npub,
                contactName = warning.contactName,
                onDismiss = onDismiss,
                onContinue = { warning.decide(PeerKeyDecision.CONFIRM, onDismiss) },
                onHide = { warning.decide(PeerKeyDecision.DISMISS, onDismiss) },
                confirmEnabled = !warning.busy && npub.isNotEmpty(),
                closeOnConfirm = false,
                feedback = { PeerKeyHeaderFeedback(warning, npub.isNotEmpty()) },
            )
        }
    }
}

/** Bring a failed check into view and offer Retry only when another read can address it. */
@Composable
private fun PeerKeyHeaderFeedback(
    warning: PeerKeyWarningState,
    hasIdentity: Boolean,
) {
    val needsRead = warning.readFailed || !hasIdentity
    if (!needsRead && !warning.decisionFailed) return
    val feedback = remember { BringIntoViewRequester() }
    LaunchedEffect(feedback) { feedback.bringIntoView() }
    Column(Modifier.bringIntoViewRequester(feedback)) {
        Text(
            stringResource(R.string.peer_key_failed),
            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            color = MaterialTheme.colorScheme.error,
        )
        if (needsRead) {
            TextButton(onClick = warning.retry, enabled = !warning.busy) {
                Text(stringResource(R.string.peer_key_retry))
            }
        }
    }
}
