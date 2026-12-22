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
import dev.ipf.whitenoise.android.state.PeerKeyNotice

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
    key(notice, npub) {
        var choice by remember { mutableStateOf<PeerKeyDecision?>(null) }
        SlotIconButton(
            onClick = { choice = PeerKeyDecision.CONFIRM },
            enabled = !warning.busy,
            modifier = Modifier.testTag("peer.key.header.warning").semantics { liveRegion = LiveRegionMode.Polite },
            contentColor = MaterialTheme.colorScheme.error,
        ) {
            Icon(painterResource(R.drawable.ic_warning), contentDescription = peerKeyTitle(true, warning.contactName))
        }
        choice?.let { selected ->
            key(selected) {
                PeerKeyHeaderDialog(warning, notice, npub, selected, setChoice = { choice = it })
            }
        }
    }
}

/** Keep verification and hiding as separate choices for the currently observed notice. */
@Composable
private fun PeerKeyHeaderDialog(
    warning: PeerKeyWarningState,
    notice: PeerKeyNotice,
    npub: String,
    selected: PeerKeyDecision,
    setChoice: (PeerKeyDecision?) -> Unit,
) {
    val canDecide = !warning.busy && npub.isNotEmpty()
    val onDismiss = { setChoice(null) }
    val onConfirm = { warning.decide(selected, onDismiss) }
    if (selected == PeerKeyDecision.DISMISS) {
        ConfirmDialog(
            title = stringResource(R.string.peer_key_hide_warning),
            message = stringResource(R.string.peer_key_hide, npub),
            confirmLabel = stringResource(R.string.peer_key_hide_warning),
            identity = { PeerKeyHeaderFeedback(warning, npub.isNotEmpty()) },
            onConfirm = onConfirm,
            onDismiss = onDismiss,
            confirmEnabled = canDecide && !notice.held,
            closeOnConfirm = false,
            protectInput = true,
            emojiLabels = false,
            scrollTitleWithBody = true,
        )
    } else {
        PeerKeyMissingReview(
            notice = notice,
            npub = npub,
            contactName = warning.contactName,
            onDismiss = onDismiss,
            onConfirm = onConfirm,
            confirmEnabled = canDecide,
            closeOnConfirm = false,
            feedback = { PeerKeyHeaderFeedback(warning, npub.isNotEmpty()) },
            hideAction = if (notice.held) null else ({ setChoice(PeerKeyDecision.DISMISS) }),
        )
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
