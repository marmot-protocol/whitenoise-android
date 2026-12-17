package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.core.graphemeBoundaryAtOrBefore
import dev.ipf.whitenoise.android.state.PeerKeyDecision
import dev.ipf.whitenoise.android.state.PeerKeyNotice
import dev.ipf.whitenoise.android.state.PeerKeyOwner
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.peerKeyNotice
import dev.ipf.whitenoise.android.state.peerKeyOwner
import dev.ipf.whitenoise.android.state.resolvePeerKey
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.launch

/** Destroy the dialog and its pending callbacks when the route or signing account changes. */
@Suppress("FunctionNaming")
@Composable
internal fun PeerKeyWarning(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    group: String? = null,
    peer: String? = null,
) {
    val owner = appState.peerKeyOwner(accountRef) ?: return
    key(appState, owner, group, peer) {
        PeerKeyObserver(appState, owner, group, peer)
    }
}

/** Only a successful read clears an existing warning. A failed mutation never grants trust locally. */
@Suppress("FunctionNaming")
@Composable
private fun PeerKeyObserver(
    appState: WhiteNoiseAppState,
    owner: PeerKeyOwner,
    group: String?,
    peer: String?,
) {
    val revision by appState.peerKeyChanges.changes.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var presentation by remember { mutableStateOf<Pair<PeerKeyNotice, String>?>(null) }
    var readFailed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(revision) {
        // A restored route can draw before native startup. Publication invalidates this read.
        if (appState.marmotOrNull() == null) return@LaunchedEffect
        runCatchingCancellable {
            appState.peerKeyNotice(owner, group, peer)
        }.onSuccess {
            readFailed = false
            presentation = it
        }.onFailure { readFailed = true }
    }
    val current = presentation
    if (current == null) {
        if (readFailed) {
            TextButton(onClick = appState.peerKeyChanges::invalidate) {
                Text(stringResource(R.string.peer_key_retry))
            }
        }
        return
    }
    key(current) {
        var decisionFailed by remember { mutableStateOf(false) }
        val peerId = current.first.alert.accountIdHex
        LaunchedEffect(peerId) { appState.profiles.ensureProfileMaterialized(peerId) }
        val name = appState.contactDisplayNameCachedOrNull(owner.label, peerId)
        PeerKeyCard(current.first, current.second, busy, readFailed || decisionFailed, name) { decision ->
            if (!busy && current == presentation) {
                busy = true
                scope.launch {
                    try {
                        val result = runCatchingCancellable { appState.resolvePeerKey(owner, current.first, decision) }
                        if (presentation == current) decisionFailed = result.getOrNull() != true
                        appState.peerKeyChanges.invalidate()
                    } finally {
                        busy = false
                    }
                }
            }
        }
    }
}

private const val WARNING_NAME_LIMIT = 24

/** Treat a local nickname or cached profile as a display hint only. Isolate its direction from the warning. */
@Composable
private fun peerKeyTitle(
    missing: Boolean,
    contactName: String?,
): String {
    val generic = stringResource(if (missing) R.string.peer_key_missing else R.string.peer_key_changed)
    val name = ProfileSanitizer.displayName(contactName)?.warningName() ?: return generic
    val format = if (missing) R.string.peer_key_missing_named else R.string.peer_key_changed_named
    val message = stringResource(format, "\u2068$name\u2069")
    return "\u2068$message\u2069"
}

/** Bound the fixed header without cutting a grapheme or showing a lone ellipsis. */
private fun String.warningName(): String? {
    if (length <= WARNING_NAME_LIMIT) return this
    val end = graphemeBoundaryAtOrBefore(WARNING_NAME_LIMIT)
    return if (end == 0) null else take(end) + "…"
}

/** Keep hiding a notice separate from accepting a changed or absent proof. */
@Suppress("FunctionNaming")
@Composable
internal fun PeerKeyCard(
    notice: PeerKeyNotice,
    npub: String,
    busy: Boolean,
    failed: Boolean,
    contactName: String? = null,
    decide: (PeerKeyDecision) -> Unit,
) {
    var choice by remember(notice) { mutableStateOf<PeerKeyDecision?>(null) }
    val missing = notice.alert.observedPqKeyHashHex == null
    val title = peerKeyTitle(missing, contactName)
    WhiteNoiseCallout(
        modifier = Modifier.padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin).testTag("peer.key.warning"),
        title = title,
        text = if (failed || npub.isEmpty()) stringResource(R.string.peer_key_failed) else null,
        icon = R.drawable.ic_warning,
        isError = true,
    ) {
        FlowRow {
            TextButton(enabled = !busy && npub.isNotEmpty(), onClick = { choice = PeerKeyDecision.CONFIRM }) {
                Text(stringResource(R.string.peer_key_review))
            }
            if (!notice.held) {
                TextButton(enabled = !busy && npub.isNotEmpty(), onClick = { choice = PeerKeyDecision.DISMISS }) {
                    Text(stringResource(R.string.dismiss))
                }
            }
        }
    }
    choice?.let { selected ->
        PeerKeyDialog(notice, npub, selected, onDismiss = { choice = null }) {
            choice = null
            decide(selected)
        }
    }
}

/** Present the exact observed fingerprint. A missing proof explicitly asks to proceed without it. */
@Suppress("FunctionNaming")
@Composable
private fun PeerKeyDialog(
    notice: PeerKeyNotice,
    npub: String,
    selected: PeerKeyDecision,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val hash = notice.alert.observedPqKeyHashHex
    val dismiss = selected == PeerKeyDecision.DISMISS
    val message =
        when {
            dismiss -> stringResource(R.string.peer_key_hide, npub)
            hash == null -> stringResource(R.string.peer_key_verify_missing, npub)
            else -> stringResource(R.string.peer_key_verify, npub, hash)
        }
    // The dialog title does not scroll. Keep the exact identity and fingerprint in the scrollable body.
    ConfirmDialog(
        title = stringResource(if (hash == null) R.string.peer_key_missing else R.string.peer_key_changed),
        message = message,
        confirmLabel = stringResource(if (dismiss) R.string.dismiss else R.string.peer_key_confirm),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        destructive = !dismiss,
        protectInput = true,
        emojiLabels = false,
    )
}
