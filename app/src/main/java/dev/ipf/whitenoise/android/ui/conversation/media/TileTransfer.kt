@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.PolicyBlockReasonFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AttachmentCancellationState
import dev.ipf.whitenoise.android.state.AttachmentTransferState
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.NativeAttachmentProgress
import dev.ipf.whitenoise.android.state.NativeTransferOutcome
import dev.ipf.whitenoise.android.state.attachmentCancellationState
import dev.ipf.whitenoise.android.state.attachmentFilePresentationState
import dev.ipf.whitenoise.android.state.attachmentNativeOutcome
import dev.ipf.whitenoise.android.state.attachmentNativeProgress
import dev.ipf.whitenoise.android.state.attachmentRetryPending
import dev.ipf.whitenoise.android.state.cancelAttachmentTransfer
import dev.ipf.whitenoise.android.state.isSenderUntrustedForAutoDownload
import dev.ipf.whitenoise.android.state.timelineMessageSender
import dev.ipf.whitenoise.android.ui.icons.Icons
import dev.ipf.whitenoise.android.ui.icons.filled.ArrowDownward
import dev.ipf.whitenoise.android.ui.icons.filled.Close
import dev.ipf.whitenoise.android.ui.icons.filled.Refresh
import dev.ipf.whitenoise.android.ui.theme.ScrimAlpha
import kotlinx.coroutines.flow.emptyFlow

/** A tile's transfer control stays at least this large so Cancel and Retry are reachable by touch and TalkBack. */
internal val TILE_TRANSFER_CONTROL_SIZE: Dp = 52.dp

private val TileTransferRingStroke = 2.5.dp

/** The ring sits inside its slot so a round clip never trims the stroke. */
private val TileTransferRingInset = 8.dp
private val TileTransferGlyphSize = 22.dp
private val TileTransferCaptionCorner = 10.dp
private val TileTransferCaptionPadding = 6.dp
private val TileTransferCaptionOuterPadding = 8.dp
private val TileTransferCaptionGap = 6.dp

/**
 * What one visual-media tile knows about its native transfer: the state the file card would show, the real body
 * progress, whether the reader's Cancel is still pending acknowledgement, whether an earlier Cancel suppresses the
 * automatic path, and whether the tile's own materialization already failed ([failedLocally]), for lack of free space
 * ([storageBlockedLocally]). [onCancel] revokes platform delivery at once and publishes Cancelled only after native
 * acknowledgement.
 */
@Immutable
internal class TileTransfer(
    val state: AttachmentTransferState,
    val progress: NativeAttachmentProgress?,
    val cancellation: AttachmentCancellationState,
    val suppressed: Boolean,
    val failedLocally: Boolean = false,
    val storageBlockedLocally: Boolean = false,
    val untrustedSenderBlocked: Boolean = false,
    val idleRemoteReady: Boolean = false,
    val localPolicyBlockReason: PolicyBlockReasonFfi? = null,
    val onCancel: () -> Unit,
) {
    /** The reader's Cancel was sent and the engine has not yet acknowledged it. */
    val cancelling: Boolean get() = cancellation == AttachmentCancellationState.Pending

    /** No Cancel is pending or unconfirmed, so the host and native state describe the transfer as it is. */
    private val unobstructed: Boolean get() = cancellation == AttachmentCancellationState.None

    /**
     * A transfer is queued, receiving, verifying or waiting to retry, and can still be cancelled. An unresolved host
     * state is not a transfer: until the engine or the host says otherwise the tile keeps its own idle presentation.
     */
    val active: Boolean get() = unobstructed && state == AttachmentTransferState.Downloading

    /** The reader cancelled and the engine confirmed it, so the tile offers Download again. */
    val cancelled: Boolean get() = unobstructed && state == AttachmentTransferState.Cancelled

    /** The engine parked the body for lack of free space; it resumes on its own once space frees, or on Retry. */
    val storageBlocked: Boolean
        get() = storageBlockedLocally || (unobstructed && state == AttachmentTransferState.StorageBlocked)

    /**
     * The transfer failed or is parked for storage, the tile's own materialization failed, or the engine did not
     * confirm a Cancel: Retry.
     */
    val failed: Boolean
        get() =
            failedLocally ||
                cancellation == AttachmentCancellationState.Unconfirmed ||
                storageBlocked ||
                (unobstructed && state == AttachmentTransferState.Failed)

    /**
     * This device removed the body itself, from Manage storage or the Keep media window, so the tile offers Download
     * again, which a deliberate retry performs while the sender's copy is still available.
     */
    val removed: Boolean get() = unobstructed && !failed && progress?.phase in LOCALLY_REMOVED_PHASES

    /**
     * Actionable automatic policy block holding this remote attachment once local availability probes settle without
     * local bytes: untrusted sender, external server, or automatic size limit.
     */
    val policyBlock: PolicyBlockReasonFfi?
        get() {
            val remoteOrSettledIdle =
                state == AttachmentTransferState.Remote ||
                    (state == AttachmentTransferState.Resolving && idleRemoteReady)
            val eligible =
                unobstructed && remoteOrSettledIdle && !suppressed && !failed && !active && !cancelled && !removed
            if (!eligible) return null
            progress.actionablePolicyBlockReason()?.let { return it }
            if (progress.isNonActionablePolicyHold()) return null
            return PolicyBlockReasonFfi.UNTRUSTED_SENDER.takeIf { untrustedSenderBlocked }
                ?: localPolicyBlockReason.takeIf { it.isActionablePolicyBlock() }
        }

    /** True when an actionable automatic policy block requires an explicit one-tap download. */
    val policyBlocked: Boolean get() = policyBlock != null

    /**
     * Automatic download is blocked because the sender is not in this account's trusted list; the tile offers an
     * explicit one-off download action without trusting the sender once local availability probes settle.
     */
    val untrustedSender: Boolean get() = policyBlock == PolicyBlockReasonFfi.UNTRUSTED_SENDER

    /**
     * Only a deliberate recovery (`downloadAttachmentAgain`) unblocks this body: it failed, the reader cancelled it,
     * or this device removed it. An automatic size block is promoted by an ordinary explicit download instead.
     */
    val needsDeliberateRetry: Boolean
        get() = failed || cancelled || removed

    /** The tile replaces its spinner or Download action with the transfer control. */
    val visible: Boolean get() = cancelling || active || cancelled || failed || removed || policyBlocked

    /** Determinate only while the engine reports a trustworthy total for the body being received. */
    val fraction: Float? get() = progress?.fraction?.takeIf { unobstructed }

    /** Queued, paused, or waiting for a retry window rather than actively transferring bytes. */
    val waiting: Boolean get() = active && progress?.phase in WAITING_TRANSFER_PHASES
}

/**
 * Observes the shared native transfer of one attachment for a tile, without requesting, restarting or cancelling it.
 *
 * The engine feed is opened only while [observeNative] is true, that is while the tile is materializing, or while the
 * host reports another surface downloading the attachment ([tileObservesNative]), so idle tiles in a long conversation
 * hold no subscription. Own sends have no download to show and ignore native phases. With [showIdleFailure] an idle
 * probe that finds a terminal `FAILED` or `RETRY_EXHAUSTED` keeps the tile on Retry.
 * [showIdleStorageBlock] lets the gallery retain a storage-parked tile's Retry action after the batch advances.
 */
@Composable
@Suppress("LongParameterList")
internal fun rememberTileTransfer(
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
    suppressed: Boolean,
    observeNative: Boolean,
    failedLocally: Boolean = false,
    storageBlockedLocally: Boolean = false,
    idleRemoteReady: Boolean = false,
    policyBlockReason: PolicyBlockReasonFfi? = null,
    interactiveActive: Boolean = false,
    showIdleFailure: Boolean = false,
    showIdleStorageBlock: Boolean = false,
): TileTransfer {
    val key = "$messageIdHex#$attachmentIndex"
    val host = rememberTileHostTransferState(controller, messageIdHex, attachmentIndex)
    val cancellation by remember(controller, key) {
        controller.attachmentCancellationState(messageIdHex, attachmentIndex)
    }.collectAsStateWithLifecycle()
    val retryPending by remember(controller, key) {
        controller.attachmentRetryPending(messageIdHex, attachmentIndex)
    }.collectAsStateWithLifecycle(initialValue = false)
    val activeObserve = observeNative || retryPending
    val observing = tileObservesNative(activeObserve, mine, host)
    val observed by remember(controller, key, reference.ciphertextSha256, reference.sourceEpoch, observing) {
        if (observing) controller.attachmentNativeProgress(messageIdHex, attachmentIndex) else emptyFlow()
    }.collectAsStateWithLifecycle(initialValue = null)
    val probing = tileProbesNative(observing, mine, host, idleRemoteReady)
    val probed = rememberTileProbedPhase(controller, messageIdHex, attachmentIndex, reference, probing)
    val effectiveObserved = observed.suppressStalePolicyBlock(interactiveActive || retryPending, activeObserve)
    val native =
        when {
            retryPending -> null
            observing -> effectiveObserved
            else -> probedTileProgress(probed, showIdleFailure, showIdleStorageBlock)
        }
    val effectiveHost = tileHostState(host, native, activeObserve && !mine, retryPending && !mine)
    val state = attachmentFilePresentationState(effectiveHost, native, cancellation)
    val untrusted = !mine && controller.isSenderUntrustedForAutoDownload(controller.timelineMessageSender(messageIdHex))
    val sanitizedLocalReason = policyBlockReason.takeUnless { mine && it == PolicyBlockReasonFfi.UNTRUSTED_SENDER }
    val cancel =
        remember(controller, messageIdHex, attachmentIndex) {
            { controller.cancelAttachmentTransfer(messageIdHex, attachmentIndex) }
        }
    return remember(
        state,
        native,
        cancellation,
        suppressed,
        failedLocally,
        storageBlockedLocally,
        untrusted,
        idleRemoteReady,
        sanitizedLocalReason,
        cancel,
    ) {
        TileTransfer(
            state,
            native,
            cancellation,
            suppressed,
            failedLocally,
            storageBlockedLocally,
            untrusted,
            idleRemoteReady,
            sanitizedLocalReason,
            cancel,
        )
    }
}

/** Reads an idle tile's native outcome once per media cache change to recover removed, cancelled, or policy states. */
@Composable
private fun rememberTileProbedPhase(
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    probing: Boolean,
): NativeTransferOutcome? {
    if (!probing) return null
    val cacheRevision by controller.appState.mediaCacheRevision.collectAsStateWithLifecycle()
    val outcomeRevision by controller.attachmentTransfers.outcomeReadRevision.collectAsStateWithLifecycle()
    val revision = cacheRevision to outcomeRevision
    val referenceKey = "${reference.sourceEpoch}:${reference.ciphertextSha256}"
    val probed by produceState<NativeTransferOutcome?>(
        null,
        controller,
        messageIdHex,
        attachmentIndex,
        reference.ciphertextSha256,
        reference.sourceEpoch,
        probing,
        revision,
    ) { value = controller.attachmentNativeOutcome(messageIdHex, attachmentIndex, referenceKey) }
    return probed
}

/** A tile whose own load stopped for lack of free space, for surfaces that draw Retry without a live transfer. */
internal fun storageBlockedTileTransfer(): TileTransfer =
    TileTransfer(
        AttachmentTransferState.StorageBlocked,
        null,
        AttachmentCancellationState.None,
        suppressed = false,
        storageBlockedLocally = true,
        onCancel = {},
    )

/**
 * The engine feed is opened only while this tile is materializing, another surface is downloading its attachment, or
 * MDK has parked it for storage, so idle tiles in a long conversation hold no subscription yet a shared download still
 * shows its received bytes and a readmitted body is seen. Own sends have no download to show.
 */
internal fun tileObservesNative(
    materializing: Boolean,
    mine: Boolean,
    host: AttachmentTransferState,
): Boolean =
    !mine &&
        (
            materializing ||
                host == AttachmentTransferState.Downloading ||
                // MDK readmits a storage-parked body on its own, so the tile keeps watching for it.
                host == AttachmentTransferState.StorageBlocked ||
                // Only the native phase tells a body this device removed from one that is gone for good.
                host == AttachmentTransferState.NotRetained
        )

/** A progress sample for a body this device removed, as a one-shot read found it; null for any other phase. */
internal fun locallyRemovedProgress(phase: AttachmentTransferStateFfi?): NativeAttachmentProgress? =
    phase?.takeIf { it in LOCALLY_REMOVED_PHASES }?.let { NativeAttachmentProgress(it, 0uL, 0uL, null, null, null) }

/**
 * Whether an idle tile reads its native phase once: received media the cache cannot fill and that no feed already
 * watches, so locally removed, cancelled, or persisted policy-blocked bodies stay distinct from never-downloaded ones.
 */
internal fun tileProbesNative(
    observing: Boolean,
    mine: Boolean,
    host: AttachmentTransferState,
    idleRemoteReady: Boolean = false,
): Boolean =
    !observing &&
        !mine &&
        (host == AttachmentTransferState.Remote || (host == AttachmentTransferState.Resolving && idleRemoteReady))

/**
 * A tile restarts its download without the coordinator that publishes Downloading for a file card, so a Cancelled left
 * by the reader's earlier Cancel would hide the live transfer they restarted. While the tile is [materializing], a
 * stale Cancelled therefore reads as Remote until the engine confirms a cancellation of the running transfer. Once the
 * tile stops materializing the host's own answer stands, so a Cancel the reader just made shows as Cancelled.
 */
internal fun tileHostState(
    host: AttachmentTransferState,
    native: NativeAttachmentProgress?,
    materializing: Boolean,
    retryPending: Boolean = false,
): AttachmentTransferState =
    when {
        retryPending -> AttachmentTransferState.Downloading
        host == AttachmentTransferState.Cancelled &&
            materializing &&
            native?.phase != AttachmentTransferStateFfi.CANCELLED -> AttachmentTransferState.Remote
        else -> host
    }

/** The spoken and visible name of the tile's current transfer step, never presenting ciphertext completion as ready. */
@Composable
internal fun tileTransferDescription(transfer: TileTransfer): String {
    val policyBlock = transfer.policyBlock
    return when {
        transfer.cancelling -> stringResource(R.string.media_cancelling_download)
        transfer.cancellation == AttachmentCancellationState.Unconfirmed ->
            stringResource(R.string.media_cancel_unconfirmed)
        transfer.cancelled -> stringResource(R.string.media_download_cancelled)
        transfer.storageBlocked -> stringResource(R.string.media_storage_blocked)
        transfer.failed -> stringResource(R.string.media_tap_to_retry)
        policyBlock != null -> policyBlockDescription(policyBlock)
        else ->
            nativeProgressDescription(transfer.progress, transfer.state)
                ?: stringResource(R.string.media_downloading)
    }
}

/**
 * The tile's single transfer control in a fixed 52 dp slot: a progress ring with a Cancel glyph while a transfer is
 * queued or running, an indeterminate ring while Cancel awaits acknowledgement, Download again after a confirmed
 * Cancel or a local removal, and Retry after a failure. The whole slot is the target, so a tap on it never reaches
 * the tile's own open handler, including while Cancel awaits acknowledgement and the slot takes no action. With
 * [showCaption] the step and byte counts are also drawn for sighted readers, for tiles large enough.
 */
@Composable
internal fun TileTransferControl(
    transfer: TileTransfer,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    showCaption: Boolean = false,
    onDownloadOnce: (() -> Unit)? = null,
) {
    val description = tileTransferDescription(transfer)
    val cancelLabel = stringResource(R.string.media_cancel_download)
    val retryLabel =
        stringResource(if (transfer.untrustedSender) R.string.media_download_once else R.string.media_tap_to_download)
    val action: (() -> Unit)? =
        when {
            transfer.cancelling -> null
            transfer.active -> transfer.onCancel
            transfer.needsDeliberateRetry -> onRetry
            transfer.policyBlocked -> onDownloadOnce ?: onRetry
            else -> onRetry
        }
    val clickLabel = if (transfer.active) cancelLabel else retryLabel
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(TileTransferCaptionGap),
        modifier = modifier,
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier
                    .size(TILE_TRANSFER_CONTROL_SIZE)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = ScrimAlpha.AFFORDANCE))
                    .then(
                        if (action != null) {
                            Modifier.clickable(
                                onClickLabel = clickLabel,
                                role = Role.Button,
                                onClick = action,
                            )
                        } else {
                            // Awaiting acknowledgement there is nothing to do, but the tap must not fall through to the
                            // tile's open handler and promote the transfer the reader just cancelled.
                            Modifier.pointerInput(Unit) { detectTapGestures { } }
                        },
                    ).semantics(mergeDescendants = true) { contentDescription = description },
        ) {
            TileTransferGlyph(transfer, TILE_TRANSFER_CONTROL_SIZE, Color.White)
        }
        if (showCaption) {
            compactTileTransferCaption(transfer)?.let { TileTransferCaption(it) }
        }
    }
}

/**
 * The ring and glyph for the current step, drawn at [ringSize] in [color]: a determinate ring only while the engine
 * reports a trustworthy total, a calm static ring while queued/paused/waiting to retry, an indeterminate one while
 * actively moving or cancelling, with Close while Cancel is available, a download arrow after a confirmed Cancel or
 * local removal, and a refresh arrow after a failure.
 */
@Composable
internal fun TileTransferGlyph(
    transfer: TileTransfer,
    ringSize: Dp,
    color: Color,
    glyphSize: Dp = TileTransferGlyphSize,
) {
    if (transfer.active || transfer.cancelling) {
        val fraction = transfer.fraction
        if (fraction != null) {
            CircularProgressIndicator(
                progress = { fraction },
                modifier = Modifier.size(ringSize - TileTransferRingInset),
                strokeWidth = TileTransferRingStroke,
                color = color,
                trackColor = color.copy(alpha = RING_TRACK_ALPHA),
            )
        } else if (transfer.waiting) {
            Box(
                modifier =
                    Modifier
                        .size(ringSize - TileTransferRingInset)
                        .border(TileTransferRingStroke, color.copy(alpha = RING_TRACK_ALPHA), CircleShape),
            )
        } else {
            CircularProgressIndicator(
                modifier = Modifier.size(ringSize - TileTransferRingInset),
                strokeWidth = TileTransferRingStroke,
                color = color,
            )
        }
    }
    val icon =
        when {
            transfer.active || transfer.cancelling -> Icons.Default.Close
            transfer.cancelled || transfer.removed || transfer.policyBlocked -> Icons.Default.ArrowDownward
            else -> Icons.Default.Refresh
        }
    Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(glyphSize))
}

/** Compact byte or blocker text for sighted readers; the full spoken description lives on the control itself. */
@Composable
internal fun TileTransferCaption(text: String) {
    Text(
        text = text,
        color = Color.White,
        style = MaterialTheme.typography.labelMedium.copy(textDirection = TextDirection.Content),
        textAlign = TextAlign.Center,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier =
            Modifier
                .padding(horizontal = TileTransferCaptionOuterPadding)
                .clip(RoundedCornerShape(TileTransferCaptionCorner))
                .background(Color.Black.copy(alpha = ScrimAlpha.AFFORDANCE))
                .padding(horizontal = TileTransferCaptionPadding, vertical = TileTransferCaptionPadding / 2),
    )
}

private const val RING_TRACK_ALPHA = 0.3f
