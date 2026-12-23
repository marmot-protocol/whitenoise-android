package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.core.graphemeBoundaryAtOrBefore
import dev.ipf.whitenoise.android.state.PeerKeyDecision
import dev.ipf.whitenoise.android.state.PeerKeyNotice
import dev.ipf.whitenoise.android.state.PeerKeyOwner
import dev.ipf.whitenoise.android.state.PeerKeyReadResult
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.peerKeyNoticeFromAlerts
import dev.ipf.whitenoise.android.state.peerKeyOwner
import dev.ipf.whitenoise.android.state.peerKeyRuntimeReady
import dev.ipf.whitenoise.android.state.readPeerKeyAlerts
import dev.ipf.whitenoise.android.state.readPeerKeysWithRetry
import dev.ipf.whitenoise.android.state.resolvePeerKey
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.launch

/** Read state shown only after bounded retries exhaust or while an explicit manual retry runs. */
private enum class PeerKeyReadState { IDLE, RETRYING, FAILED }

/** Destroy the dialog and its pending callbacks when the route or signing account changes. */
@Composable
internal fun PeerKeyWarning(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    group: String? = null,
    peer: String? = null,
) {
    PeerKeyWarningCard(rememberPeerKeyWarning(appState, accountRef, group, peer))
}

/**
 * Route-owned peer-key notice shared by the header and the inline card. [readFailed] means bounded retries
 * exhausted, and [readChecking] means a manual retry of that failed read is running.
 */
internal class PeerKeyWarningState(
    val presentation: Pair<PeerKeyNotice, String>?,
    val contactName: String?,
    val busy: Boolean,
    val readFailed: Boolean,
    val readChecking: Boolean,
    val decisionFailed: Boolean,
    val retry: () -> Unit,
    val decide: (PeerKeyDecision, () -> Unit) -> Unit,
) {
    val missing: Boolean get() = presentation?.first?.let { it.alert.observedPqKeyHashHex == null } == true
}

/** Read once per route, even when search or selection temporarily replaces the normal header. */
@Composable
internal fun rememberPeerKeyWarning(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    group: String? = null,
    peer: String? = null,
): PeerKeyWarningState? {
    val owner = appState.peerKeyOwner(accountRef) ?: return null
    return key(appState, owner, group, peer) {
        PeerKeyObserver(appState, owner, group, peer)
    }
}

/** Only a successful read clears an existing warning. A failed mutation never grants trust locally. */
@Composable
private fun PeerKeyObserver(
    appState: WhiteNoiseAppState,
    owner: PeerKeyOwner,
    group: String?,
    peer: String?,
): PeerKeyWarningState {
    val revision by appState.peerKeyChanges.changes.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var presentation by remember { mutableStateOf<Pair<PeerKeyNotice, String>?>(null) }
    var readState by remember { mutableStateOf(PeerKeyReadState.IDLE) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(revision) {
        if (readState == PeerKeyReadState.FAILED) readState = PeerKeyReadState.RETRYING
        when (val result = loadPeerKeyPresentation(appState, owner, revision, group, peer)) {
            PeerKeyReadResult.Unavailable -> readState = PeerKeyReadState.IDLE
            is PeerKeyReadResult.Success -> {
                readState = PeerKeyReadState.IDLE
                presentation = result.value
            }
            PeerKeyReadResult.Failed -> readState = PeerKeyReadState.FAILED
        }
    }
    val current = presentation
    val decisionTarget = current?.takeIf { it.second.isNotEmpty() }
    var decisionFailed by remember(current) { mutableStateOf(false) }
    val peerId = current?.first?.alert?.accountIdHex
    if (peerId != null) {
        LaunchedEffect(peerId) { appState.profiles.ensureProfileMaterialized(peerId) }
    }
    return PeerKeyWarningState(
        current,
        peerId?.let { appState.contactDisplayNameCachedOrNull(owner.label, it) },
        busy,
        readState == PeerKeyReadState.FAILED,
        readState == PeerKeyReadState.RETRYING,
        decisionFailed,
        appState.peerKeyChanges::invalidate,
    ) { decision, onSuccess ->
        if (decisionTarget != null && !busy && decisionTarget == presentation) {
            busy = true
            scope.launch {
                try {
                    val result =
                        runCatchingCancellable { appState.resolvePeerKey(owner, decisionTarget.first, decision) }
                    if (presentation == decisionTarget) {
                        decisionFailed = result.getOrNull() != true
                        if (!decisionFailed) onSuccess()
                    }
                    appState.peerKeyChanges.invalidate()
                } finally {
                    busy = false
                }
            }
        }
    }
}

/** Keep an inline review on routes that cannot use the header, and offer Retry after a failed initial read. */
@Composable
internal fun PeerKeyWarningCard(warning: PeerKeyWarningState?) {
    if (warning == null) return
    val current = warning.presentation
    if (current == null) {
        if (warning.readFailed || warning.readChecking) {
            PeerKeyReadFailureCallout(checking = warning.readChecking, onRetry = warning.retry)
        }
        return
    }
    key(current) {
        PeerKeyCard(
            current.first,
            current.second,
            warning.busy,
            warning.readFailed || warning.decisionFailed,
            warning.contactName,
        ) {
            warning.decide(it) {}
        }
    }
}

/** Reads shared alerts first, then resolves notice details only when a matching alert exists. */
private suspend fun loadPeerKeyPresentation(
    appState: WhiteNoiseAppState,
    owner: PeerKeyOwner,
    revision: Long,
    group: String?,
    peer: String?,
): PeerKeyReadResult<Pair<PeerKeyNotice, String>?> {
    val alerts = appState.readPeerKeyAlerts(owner, revision)
    return when (alerts) {
        PeerKeyReadResult.Unavailable -> PeerKeyReadResult.Unavailable
        PeerKeyReadResult.Failed -> PeerKeyReadResult.Failed
        is PeerKeyReadResult.Success ->
            if (alerts.value.isEmpty()) {
                PeerKeyReadResult.Success(null)
            } else {
                readPeerKeysWithRetry({ appState.peerKeyRuntimeReady(owner) }) {
                    appState.peerKeyNoticeFromAlerts(owner, alerts.value, group, peer)
                }
            }
    }
}

/** Explains an exhausted key-check failure and provides recovery without alarming like a key change. */
@Composable
internal fun PeerKeyReadFailureCallout(
    checking: Boolean,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    WhiteNoiseCallout(
        modifier =
            modifier
                .padding(
                    horizontal = WhiteNoiseSpacing.CompactScreenMargin,
                    vertical = WhiteNoiseSpacing.NoticeVerticalInset,
                ).semantics { liveRegion = LiveRegionMode.Polite }
                .testTag("peer.key.read.failed"),
        title = stringResource(if (checking) R.string.peer_key_checking else R.string.peer_key_check_failed),
        icon = R.drawable.ic_warning,
        isError = false,
        leading =
            if (checking) {
                {
                    CircularProgressIndicator(
                        modifier = Modifier.size(WhiteNoiseSizes.ProgressRowLeading).clearAndSetSemantics {},
                        strokeWidth = WhiteNoiseSizes.ProgressRowLeadingStroke,
                    )
                }
            } else {
                null
            },
        content =
            if (checking) {
                null
            } else {
                {
                    FlowRow {
                        TextButton(onClick = onRetry) { Text(stringResource(R.string.peer_key_retry)) }
                    }
                }
            },
    )
}

private const val WARNING_NAME_LIMIT = 24

/** Treat a local nickname or cached profile as a display hint only. Isolate its direction from the warning. */
@Composable
internal fun peerKeyTitle(
    missing: Boolean,
    contactName: String?,
): String {
    val generic = stringResource(if (missing) R.string.peer_key_missing else R.string.peer_key_changed)
    val name = warningDisplayName(contactName) ?: return generic
    val format = if (missing) R.string.peer_key_missing_named else R.string.peer_key_changed_named
    val message = stringResource(format, name)
    return "\u2068$message\u2069"
}

/** Sanitize and isolate the display hint before inserting it in localized warning copy. */
internal fun warningDisplayName(contactName: String?): String? {
    val name = ProfileSanitizer.displayName(contactName)?.warningName() ?: return null
    return "\u2068$name\u2069"
}

/** Bound the fixed header without cutting a grapheme or showing a lone ellipsis. */
private fun String.warningName(): String? {
    if (length <= WARNING_NAME_LIMIT) return this
    val end = graphemeBoundaryAtOrBefore(WARNING_NAME_LIMIT)
    return if (end == 0) null else take(end) + "…"
}

/**
 * The notice in place, on a contact's profile and on a pending invite. A device that has not upgraded reads as a next
 * step; a changed key stays an alert, and asks before it is hidden. Hiding accepts nothing. Above an invite in a short
 * window the notice keeps only the title and the action that explains it.
 */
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
    val enabled = !busy && npub.isNotEmpty()
    val name = warningDisplayName(contactName)
    WhiteNoiseCallout(
        modifier = Modifier.padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin).testTag("peer.key.warning"),
        title = peerKeyTitle(missing, contactName),
        text =
            if (failed || npub.isEmpty()) {
                stringResource(R.string.peer_key_failed)
            } else {
                peerKeyNoticeDetail(notice, name)
            },
        icon = if (missing) R.drawable.ic_info else R.drawable.ic_warning,
        isError = !missing,
    ) {
        FlowRow {
            TextButton(enabled = enabled, onClick = { choice = PeerKeyDecision.CONFIRM }) {
                Text(stringResource(if (missing) R.string.peer_key_details else R.string.peer_key_compare))
            }
            if (!notice.held) {
                val onHide = {
                    // Only a changed key asks first: hiding that alert must not read as accepting the new key.
                    if (missing) decide(PeerKeyDecision.DISMISS) else choice = PeerKeyDecision.DISMISS
                }
                TextButton(enabled = enabled, onClick = onHide) {
                    Text(stringResource(R.string.peer_key_hide_notice))
                }
            }
        }
    }
    choice?.let { chosen ->
        val onDismiss = { choice = null }
        val answer = { decision: PeerKeyDecision ->
            choice = null
            decide(decision)
        }
        if (missing) {
            PeerKeyMissingReview(
                notice = notice,
                npub = npub,
                contactName = contactName,
                onDismiss = onDismiss,
                onContinue = { answer(PeerKeyDecision.CONFIRM) },
                onHide = { answer(PeerKeyDecision.DISMISS) },
                confirmEnabled = enabled,
            )
        } else {
            PeerKeyChangedDialog(notice, npub, contactName, chosen, onDismiss) { answer(chosen) }
        }
    }
}

/** Shows the new key to compare with the one the contact reads out, or asks before the alert is hidden. */
@Composable
private fun PeerKeyChangedDialog(
    notice: PeerKeyNotice,
    npub: String,
    contactName: String?,
    decision: PeerKeyDecision,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val hide = decision == PeerKeyDecision.DISMISS
    val contact = warningDisplayName(contactName) ?: IdentityFormatter.short(npub)
    // The dialog title does not scroll. Keep the exact fingerprint in the scrollable body.
    ConfirmDialog(
        title = if (hide) peerKeyTitle(missing = false, contactName) else stringResource(R.string.peer_key_compare),
        message =
            if (hide) {
                stringResource(R.string.peer_key_hide, contact)
            } else {
                stringResource(R.string.peer_key_verify, contact, requireNotNull(notice.alert.observedPqKeyHashHex))
            },
        identity = { PeerKeyIdentity(IdentityFormatter.short(npub)) },
        confirmLabel = stringResource(if (hide) R.string.peer_key_hide_notice else R.string.peer_key_confirm),
        dismissLabel = stringResource(R.string.link_request_not_now),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        destructive = false,
        protectInput = true,
        emojiLabels = false,
    )
}
