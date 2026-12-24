package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.PolicyBlockReasonFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.promoteActiveAttachmentDownload
import dev.ipf.whitenoise.android.ui.icons.Icons
import dev.ipf.whitenoise.android.ui.icons.filled.ArrowDownward

/** Stable action variants keep accessibility copy and glyph selection in lockstep. */
internal enum class VoiceActionVisual(
    val descriptionResource: Int,
) {
    LOADING(R.string.media_downloading),
    FAILED(R.string.voice_message_failed),
    STORAGE_BLOCKED(R.string.media_storage_blocked),
    DOWNLOAD(R.string.media_tap_to_download),
    PAUSE(R.string.voice_message_pause),
    PLAY(R.string.voice_message_play),
}

/**
 * Resolves one action variant without coupling presentation to materialization owners. A clip that is not on the
 * device yet never reads as Play: it offers Download, or shows loading once its download is accepted.
 */
internal fun voiceActionVisual(
    loading: Boolean,
    failed: Boolean,
    startDownload: Boolean,
    localFileAvailable: Boolean,
    isPlaying: Boolean,
    storageBlocked: Boolean = false,
): VoiceActionVisual =
    when {
        loading -> VoiceActionVisual.LOADING
        failed && storageBlocked -> VoiceActionVisual.STORAGE_BLOCKED
        failed -> VoiceActionVisual.FAILED
        !startDownload && !localFileAvailable -> VoiceActionVisual.DOWNLOAD
        !localFileAvailable -> VoiceActionVisual.LOADING
        isPlaying -> VoiceActionVisual.PAUSE
        else -> VoiceActionVisual.PLAY
    }

/** The 24dp glyph inside the play button for each action variant. */
@Suppress("FunctionNaming")
@Composable
internal fun VoiceActionGlyph(actionVisual: VoiceActionVisual) {
    when (actionVisual) {
        VoiceActionVisual.LOADING ->
            CircularProgressIndicator(
                modifier = Modifier.size(22.dp),
                strokeWidth = 2.dp,
                color = LocalContentColor.current,
            )
        VoiceActionVisual.FAILED,
        VoiceActionVisual.STORAGE_BLOCKED,
        ->
            Icon(painterResource(R.drawable.ic_refresh), contentDescription = null, modifier = Modifier.size(24.dp))
        VoiceActionVisual.DOWNLOAD ->
            Icon(imageVector = Icons.Default.ArrowDownward, contentDescription = null, modifier = Modifier.size(24.dp))
        VoiceActionVisual.PAUSE ->
            Icon(
                painter = painterResource(R.drawable.ic_pause),
                contentDescription = null,
                modifier = Modifier.size(24.dp),
            )
        VoiceActionVisual.PLAY ->
            Icon(
                painter = painterResource(R.drawable.ic_play_arrow),
                contentDescription = null,
                modifier = Modifier.size(24.dp),
            )
    }
}

/** Semantic M3 container color for the voice action circle: errorContainer on failure/storage block. */
@Composable
internal fun voiceActionContainerColor(
    action: VoiceAction,
    visual: VoiceActionVisual,
): Color =
    if (isVoiceActionError(action, visual)) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.secondaryContainer
    }

/** Semantic M3 content color for the voice action circle matching [voiceActionContainerColor]. */
@Composable
internal fun voiceActionContentColor(
    action: VoiceAction,
    visual: VoiceActionVisual,
): Color =
    if (isVoiceActionError(action, visual)) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSecondaryContainer
    }

private fun isVoiceActionError(
    action: VoiceAction,
    visual: VoiceActionVisual,
): Boolean =
    action.transfer?.failed == true ||
        visual == VoiceActionVisual.FAILED ||
        visual == VoiceActionVisual.STORAGE_BLOCKED

/** What the voice row's one 48 dp action looks, sounds and does like for the current step. */
internal class VoiceAction(
    val description: String,
    val clickLabel: String?,
    val onClick: () -> Unit,
    /** Non-null while the transfer owns the action, so the row draws its ring and text instead of play. */
    val transfer: TileTransfer?,
)

/**
 * Resolves the action: a visible [transfer] owns it (Cancel while active, nothing while Cancel awaits acknowledgement,
 * Retry or Download again otherwise), and otherwise it is the ordinary play, pause or download action.
 */
@Composable
internal fun voiceAction(
    transfer: TileTransfer?,
    visual: VoiceActionVisual,
    onActionClick: () -> Unit,
    onRetryTransfer: () -> Unit,
): VoiceAction {
    if (transfer == null || !transfer.visible) {
        return VoiceAction(stringResource(visual.descriptionResource), null, onActionClick, null)
    }
    val onClick =
        when {
            transfer.cancelling -> ({})
            transfer.active -> transfer.onCancel
            transfer.needsDeliberateRetry -> onRetryTransfer
            transfer.policyBlocked -> onActionClick
            else -> onRetryTransfer
        }
    val label =
        when {
            transfer.active -> stringResource(R.string.media_cancel_download)
            transfer.untrustedSender -> stringResource(R.string.media_download_once)
            transfer.policyBlocked -> stringResource(R.string.media_tap_to_download)
            else -> null
        }
    return VoiceAction(tileTransferDescription(transfer), label, onClick, transfer)
}

/** True when local probes finished without local bytes and no download has started yet. */
internal fun isIdleRemoteAttachment(
    startDownload: Boolean,
    probesReady: Boolean,
    hasLocalBytes: Boolean,
): Boolean = !startDownload && probesReady && !hasLocalBytes

/** Disk-cache probe state for one voice note: the cached file plus whether the off-main probe settled. */
internal class VoiceCachedFileState(
    val file: MutableState<java.io.File?>,
    val resolved: State<Boolean>,
)

/** Voice tile transfer state paired with slot-scoped automatic policy-block retention and cleanup callbacks. */
@Stable
internal class VoiceTileTransferState(
    val transfer: TileTransfer,
    val recordPolicyBlock: (PolicyBlockReasonFfi?, AutomaticRefusalMarker) -> Unit,
    val clearPolicyBlock: () -> Unit,
    val promoteInteractiveDownload: () -> Unit,
)

/**
 * Observes shared native transfer state for a voice note, retaining actionable automatic policy-block reasons until
 * local bytes arrive, the user taps Download, a newer allowing permission revision arrives, the transfer is cancelled,
 * or the attachment slot changes.
 */
@Suppress("LongParameterList")
@Composable
internal fun rememberVoiceTileTransferState(
    request: VoiceAttachmentMaterializationRequest,
    cancelledByReader: Boolean,
    intentState: MutableState<AttachmentMaterializationIntent>,
    policyAllowsMaterialization: Boolean,
    failed: Boolean,
    probesReady: Boolean,
    hasLocal: Boolean,
    onReAdmit: () -> Unit,
): VoiceTileTransferState {
    val controller = request.controller
    val appState = controller.appState
    val reference = request.reference
    val policyBlockState =
        remember(
            controller,
            appState.runtimeGeneration,
            request.presentationOwner,
            request.messageIdHex,
            request.attachmentIndex,
            reference.sourceEpoch,
            reference.ciphertextSha256,
        ) { mutableStateOf<PolicyBlockReasonFfi?>(null) }
    val refusalMarker = remember(policyBlockState) { mutableStateOf<AutomaticRefusalMarker?>(null) }
    voicePermissionRecoveryEffect(
        controller,
        policyBlockState,
        refusalMarker,
        intentState,
        policyAllowsMaterialization,
        failed,
        hasLocal,
        cancelledByReader,
        onReAdmit,
    )
    val intent = intentState.value
    val startDownload = intent.shouldMaterialize
    val transfer =
        rememberVoiceTileTransfer(
            controller = controller,
            messageIdHex = request.messageIdHex,
            attachmentIndex = request.attachmentIndex,
            reference = reference,
            mine = request.mine,
            cancelledByReader = cancelledByReader,
            startDownload = startDownload,
            idleRemoteReady = isIdleRemoteAttachment(startDownload, probesReady, hasLocal),
            policyBlockReason = policyBlockState.value,
            interactiveActive = intent.readerRequested,
        )
    return rememberVoiceTransferHandle(policyBlockState, refusalMarker, transfer, request)
}

/** Builds stable voice policy-block mutation and interactive-promotion callbacks for one attachment slot. */
@Composable
private fun rememberVoiceTransferHandle(
    policyBlockState: MutableState<PolicyBlockReasonFfi?>,
    refusalMarker: MutableState<AutomaticRefusalMarker?>,
    transfer: TileTransfer,
    request: VoiceAttachmentMaterializationRequest,
): VoiceTileTransferState =
    remember(
        policyBlockState,
        refusalMarker,
        transfer,
        request.controller,
        request.messageIdHex,
        request.attachmentIndex,
    ) {
        VoiceTileTransferState(
            transfer = transfer,
            recordPolicyBlock = { reason, marker ->
                policyBlockState.value = reason.takeIf { it.isActionablePolicyBlock() }
                refusalMarker.value = marker
            },
            clearPolicyBlock = {
                policyBlockState.value = null
                refusalMarker.value = null
            },
            promoteInteractiveDownload = {
                policyBlockState.value = null
                refusalMarker.value = null
                request.controller.promoteActiveAttachmentDownload(request.messageIdHex, request.attachmentIndex)
            },
        )
    }

/** Clears voice policy-block state on local bytes/cancel/tap and re-admits once per newer allowing revision. */
@Suppress("LongParameterList")
@Composable
private fun voicePermissionRecoveryEffect(
    controller: ConversationController,
    policyBlockState: MutableState<PolicyBlockReasonFfi?>,
    refusalMarker: MutableState<AutomaticRefusalMarker?>,
    intentState: MutableState<AttachmentMaterializationIntent>,
    policyAllowsMaterialization: Boolean,
    failed: Boolean,
    hasLocal: Boolean,
    cancelledByReader: Boolean,
    onReAdmit: () -> Unit,
) {
    val appState = controller.appState
    val accountRef = controller.boundAccountRef ?: appState.activeAccountRef
    val allowingRevision = rememberAppliedAllowingRevision(appState, accountRef, MediaAutoDownloadType.Audio)
    val intent = intentState.value
    val wasLocal = remember(policyBlockState) { mutableStateOf(hasLocal) }
    LaunchedEffect(policyBlockState, hasLocal, cancelledByReader, intent, failed) {
        val becameLocal = hasLocal && !wasLocal.value
        wasLocal.value = hasLocal
        if (hasLocal || cancelledByReader) {
            policyBlockState.value = null
            refusalMarker.value = null
        }
        if (becameLocal && intent == AttachmentMaterializationIntent.Idle && !failed) {
            intentState.value = intent.withPolicyAllowed(true)
            onReAdmit()
        }
    }
    LaunchedEffect(
        policyBlockState,
        intent,
        allowingRevision,
        policyAllowsMaterialization,
        failed,
        refusalMarker.value,
    ) {
        if (intent == AttachmentMaterializationIntent.Interactive || failed) {
            policyBlockState.value = null
            refusalMarker.value = null
        }
        val shouldReAdmit =
            refusalMarker.value?.shouldReAdmit(intent, policyAllowsMaterialization, failed, allowingRevision)
        if (shouldReAdmit == true) {
            policyBlockState.value = null
            refusalMarker.value = null
            intentState.value = intent.withPolicyAllowed(true)
            onReAdmit()
        }
    }
}

/** Observes shared native transfer state for a voice note, including settled idle policy-blocked placeholders. */
@Suppress("LongParameterList")
@Composable
internal fun rememberVoiceTileTransfer(
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
    cancelledByReader: Boolean,
    startDownload: Boolean,
    idleRemoteReady: Boolean,
    policyBlockReason: PolicyBlockReasonFfi? = null,
    interactiveActive: Boolean = false,
): TileTransfer =
    rememberTileTransfer(
        controller = controller,
        messageIdHex = messageIdHex,
        attachmentIndex = attachmentIndex,
        reference = reference,
        mine = mine,
        suppressed = cancelledByReader,
        observeNative = startDownload,
        idleRemoteReady = idleRemoteReady,
        policyBlockReason = policyBlockReason,
        interactiveActive = interactiveActive,
    )
