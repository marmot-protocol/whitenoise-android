package dev.ipf.whitenoise.android.ui.medialibrary

import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.marmotkit.AttachmentEntryFfi
import dev.ipf.marmotkit.AttachmentRoleFfi
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.PolicyBlockReasonFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AttachmentAdmissionCancelledException
import dev.ipf.whitenoise.android.state.AttachmentDemandIntent
import dev.ipf.whitenoise.android.state.AttachmentTransferCancelledByUserException
import dev.ipf.whitenoise.android.state.AttachmentTransferRequest
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.NativeBatchTransferDeferredException
import dev.ipf.whitenoise.android.state.NativeTransferOutcome
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentTransferSlotKey
import dev.ipf.whitenoise.android.state.automaticMediaBlockedFor
import dev.ipf.whitenoise.android.state.cacheKey
import dev.ipf.whitenoise.android.state.downloadAttachmentPlaintextSource
import dev.ipf.whitenoise.android.state.hasAutomaticTrustHoldFor
import dev.ipf.whitenoise.android.state.nativeAttachmentOutcome
import dev.ipf.whitenoise.android.state.runCatchingException
import dev.ipf.whitenoise.android.state.scanNativeAttachmentHistory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/** Owns the current gallery's explicit batch, including clips the pager has not loaded into the visible grid. */
@Composable
internal fun rememberSharedVideoDownloads(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    category: SharedContentCategory,
): SharedVideoDownloads {
    val scope = rememberCoroutineScope()
    val downloads =
        remember(controller, appState, category, scope) {
            SharedVideoDownloads(controller, appState, scope)
        }
    DisposableEffect(downloads) { onDispose(downloads::stop) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { downloads.stop() }
    return downloads
}

/** A top-bar action starts in-place acquisition across the Videos filter. */
@OptIn(ExperimentalMaterial3Api::class)
@Suppress("FunctionNaming")
@Composable
internal fun SharedVideoDownloadAction(downloads: SharedVideoDownloads) {
    val label = stringResource(R.string.shared_video_download_all)
    val progress = stringResource(R.string.media_downloading)
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(label) } },
        state = rememberTooltipState(),
    ) {
        IconButton(
            onClick = downloads::start,
            enabled = !downloads.running,
            modifier =
                Modifier.size(48.dp).semantics {
                    contentDescription = label
                    if (downloads.running) {
                        liveRegion = LiveRegionMode.Polite
                        stateDescription = progress
                    }
                },
        ) {
            if (downloads.running) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
            } else {
                Icon(painterResource(R.drawable.ic_download), contentDescription = null)
            }
        }
    }
}

/** Admits one body at a time through the ordinary deduplicated acquisition gate. */
internal class SharedVideoDownloads(
    private val controller: ConversationController,
    private val appState: WhiteNoiseAppState,
    private val scope: CoroutineScope,
) {
    private var job: Job? = null
    var running by mutableStateOf(false)
        private set
    private var active by mutableStateOf<AttachmentTransferRequest?>(null)

    /** Lets visible tiles observe only their own active batch transfer. */
    fun isDownloading(tile: SharedMediaTile): Boolean {
        val request = active ?: return false
        return tile.messageIdHex == request.messageIdHex && tile.attachmentIndex == request.attachmentIndex
    }

    /** Stops submitting further requests; admitted native work keeps its existing lifecycle. */
    fun stop() {
        job?.cancel()
    }

    /** Starts one batch on the current connection and reports when the connection cannot support it. */
    fun start() {
        if (running) return
        val account = controller.boundAccountRef?.takeIf { controller.ownsRetainedForegroundPresentation } ?: return
        if (!appState.network.hasUnmeteredInternet()) {
            appState.presentTransient(R.string.shared_video_download_unmetered)
            return
        }
        running = true
        job =
            scope.launch {
                try {
                    val candidates = runCatchingException { history(account) }.getOrNull()
                    if (candidates == null) {
                        if (controller.ownsRetainedForegroundPresentation) {
                            appState.presentTransient(R.string.shared_content_page_failed)
                        }
                        return@launch
                    }
                    var eligibleVideoFound = false
                    for (candidate in candidates) {
                        if (!checkBatchOwnerAndNetwork()) return@launch
                        if (!runCatchingException { eligible(candidate) }.getOrDefault(false)) continue
                        eligibleVideoFound = true
                        acquire(candidate)
                    }
                    if (!eligibleVideoFound && checkBatchOwnerAndNetwork()) {
                        appState.presentTransient(R.string.shared_video_download_none)
                    }
                } finally {
                    active = null
                    running = false
                }
            }
    }

    /** Scans local metadata across a stable history generation before authorizing any network demand. */
    private suspend fun history(account: String): Collection<VideoCandidate>? {
        val group = controller.group.groupIdHex
        val found = LinkedHashMap<Pair<String, Int>, VideoCandidate>()
        return appState.scanNativeAttachmentHistory(account, group, restartBudget = 1, finish = { found.values }) {
            found.clear()
            val collectPage: (List<AttachmentEntryFfi>) -> Collection<VideoCandidate>? = { entries ->
                entries.forEach { entry ->
                    entry.downloadCandidate(account, group)?.let { video ->
                        found.putIfAbsent(video.request.messageIdHex to video.request.attachmentIndex, video)
                    }
                }
                null
            }
            collectPage
        }
    }

    /** Leaves locally available, restricted and previously started clips on their existing tile workflow. */
    private suspend fun eligible(video: VideoCandidate): Boolean {
        val request = video.request
        val restricted =
            controller.automaticMediaBlockedFor(video.sender) ||
                controller.hasAutomaticTrustHoldFor(video.sender)
        if (restricted) return false
        if (appState.hasCachedAttachmentAfterHydration(request)) return false
        val native = appState.nativeAttachmentOutcome(request)
        return native?.acceptsBulkJoin() == true &&
            !appState.hasActiveAttachmentAcquisition(request.cacheKey()) &&
            !appState.hasInteractive(request) &&
            !appState.automaticAttachmentDownloadSuppressed(request)
    }

    /** Holds one gallery slot until the native body settles without preparing a playback copy. */
    private suspend fun acquire(video: VideoCandidate) {
        if (!controller.ownsRetainedForegroundPresentation || !appState.network.hasUnmeteredInternet()) return
        val batchOwner = currentCoroutineContext().job
        active = video.request
        val slot = attachmentTransferSlotKey(video.request.messageIdHex, video.request.attachmentIndex)
        runCatchingException {
            try {
                // The native cache owns the downloaded video. The batch needs no playback file or plaintext lease.
                appState
                    .downloadAttachmentPlaintextSource(
                        video.request,
                        video.reference,
                        persistInteractiveIntent = false,
                        demandIntent = AttachmentDemandIntent.BatchJoin,
                        readBudget = 0L,
                        allowNativeDemand = {
                            appState.hasInteractive(video.request) ||
                                (
                                    batchOwner.isActive &&
                                        controller.ownsRetainedForegroundPresentation &&
                                        appState.network.hasUnmeteredInternet()
                                )
                        },
                    ).close()
            } catch (_: AttachmentTransferCancelledByUserException) {
                // Cancel on one tile does not cancel the gallery's other requests.
            } catch (_: NativeBatchTransferDeferredException) {
                // Retry backoff belongs to the engine. Let the next eligible video use the batch slot.
            } catch (stopped: AttachmentAdmissionCancelledException) {
                if (batchOwner.isActive) checkBatchOwnerAndNetwork()
                throw stopped
            }
        }
        controller.attachmentTransfers.supersedeNativeOutcomeRead(slot)
        active = null
    }

    /** Ends further batch admission when the owning chat or the unmetered connection is gone. */
    private fun checkBatchOwnerAndNetwork(): Boolean {
        if (!controller.ownsRetainedForegroundPresentation) return false
        return appState.network.hasUnmeteredInternet().also { allowed ->
            if (!allowed) appState.presentTransient(R.string.shared_video_download_unmetered)
        }
    }
}

/** Converts accepted shared video metadata into its native acquisition slot. */
private fun AttachmentEntryFfi.downloadCandidate(
    account: String,
    group: String,
): VideoCandidate? {
    if (role != AttachmentRoleFfi.SHARED || category != AttachmentCategoryFfi.VIDEO) return null
    val video = attachment as? MediaAttachmentOutcomeFfi.Accepted ?: return null
    val index = video.attachmentIndex.toInt()
    val request = AttachmentTransferRequest(account, group, messageIdHex, index, sourceMessageIdHex)
    return VideoCandidate(request, video.reference, sender).takeUnless { video.reference.sourceEpoch == 0uL }
}

private data class VideoCandidate(
    val request: AttachmentTransferRequest,
    val reference: MediaAttachmentReferenceFfi,
    val sender: String,
)

/** Terminal or more sensitive policy states stay on each tile's existing Download or Retry path. */
private fun NativeTransferOutcome.acceptsBulkJoin(): Boolean =
    when (state) {
        AttachmentTransferStateFfi.NOT_REQUESTED -> true
        AttachmentTransferStateFfi.POLICY_BLOCKED ->
            policyBlockReason == PolicyBlockReasonFfi.NETWORK_OR_CATEGORY ||
                policyBlockReason == PolicyBlockReasonFfi.DISABLED
        else -> false
    }
