package dev.ipf.whitenoise.android.ui.conversation.media

import android.util.Log
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.holdCacheFileInUse
import dev.ipf.whitenoise.android.media.releaseCacheFileInUse
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.FileUploadProgress
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.automaticAttachmentDownloadSuppressed
import dev.ipf.whitenoise.android.state.readerDownloadParkedForStorage
import dev.ipf.whitenoise.android.state.recordReaderParkedDownload
import dev.ipf.whitenoise.android.state.retryAttachmentTransfer
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMediaTileShape
import dev.ipf.whitenoise.android.ui.icons.Icons
import dev.ipf.whitenoise.android.ui.icons.filled.ArrowDownward
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/** Stable semantics identity for a visual-video affordance in production Compose tests. */
internal fun videoAttachmentOpenTestTag(
    messageIdHex: String,
    attachmentIndex: Int,
): String = "video-attachment-open:$messageIdHex:$attachmentIndex"

/**
 * Materializes one inline video and delegates its open request to the conversation host. While a large
 * video is being sent, [uploadProgress] is read by the play disc's ring, which fills with the send's progress.
 */
@Composable
internal fun MediaVideoBubble(
    item: TimelineMessage,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    onOpenConversationMedia: (ConversationMediaViewerOpenRequest) -> Unit,
    mine: Boolean,
    modifier: Modifier = Modifier,
    videoFileResolver: VideoViewerFileResolver = ::resolveVideoViewerFile,
    onLongPress: () -> Unit = {},
    uploading: Boolean = false,
    uploadFailed: Boolean = false,
    onRetryUpload: (() -> Unit)? = null,
    uploadProgress: () -> FileUploadProgress? = { null },
    cacheFileProbe: VideoAttachmentCacheProbe = ::cachedVideoAttachmentFile,
) {
    val record = item.record
    val messageIdHex = record.messageIdHex
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pillKey = "$messageIdHex#$attachmentIndex"
    val epoch = reference.sourceEpoch
    val bubbleAspectRatio = rememberMediaBubbleAspectRatio(messageIdHex, attachmentIndex, reference.dim)
    val playbackRecoveryJob = remember(pillKey, epoch, reference.mediaType) { mutableStateOf<Job?>(null) }
    DisposableEffect(playbackRecoveryJob) { onDispose { playbackRecoveryJob.value?.cancel() } }
    val cacheAvailability =
        rememberCachedVideoAttachmentFileState(context, messageIdHex, attachmentIndex, reference, cacheFileProbe)
    var localFile by cacheAvailability.file
    val openingLabel = stringResource(R.string.media_opening)
    val automaticDownloadsPaused = controller.automaticEncryptedAttachmentDownloadsPaused(item.record.sender)
    val load =
        rememberVideoTileLoadState(
            VideoTileBinding(
                controller = controller,
                appState = appState,
                messageIdHex = messageIdHex,
                attachmentIndex = attachmentIndex,
                reference = reference,
                mine = mine,
                sender = record.sender,
                automaticDownloadsPaused = automaticDownloadsPaused,
                cacheAvailability = cacheAvailability,
                videoFileResolver = videoFileResolver,
            ),
        )
    val state = load.state
    val markFailed: (Throwable?) -> Unit = state::markFailed

    /** Re-materializes a clip whose playback failed once the engine accepts a fresh Retry. */
    fun retryFailedPlayback() {
        controller.retryAttachmentTransfer(
            messageIdHex,
            attachmentIndex,
            onAccepted = {
                state.loading = true
                playbackRecoveryJob.value =
                    scope.launch {
                        try {
                            localFile =
                                rematerializeVideoAttachmentAfterPlaybackFailure(
                                    context,
                                    controller,
                                    messageIdHex,
                                    attachmentIndex,
                                    reference,
                                    mine,
                                )
                            state.failed = false
                        } catch (t: Throwable) {
                            currentCoroutineContext().ensureActive()
                            if (t is CancellationException) throw t
                            markFailed(t)
                            localFile = null
                        } finally {
                            state.loading = false
                        }
                    }
            },
            onFailure = { markFailed(it) },
        )
    }

    /** Downloads a clip that is not on the device yet, in place; a later tap opens it. */
    fun requestDownload(retry: Boolean = state.failed || (localFile == null && load.transfer.needsDeliberateRetry)) {
        if (!load.cacheProbeReady || load.transfer.cancelling || load.sendingFromStagedFile) return
        val download = {
            load.promoteInteractiveDownload(retry)
            controller.requestAttachmentDownload(messageIdHex, attachmentIndex)
        }
        if (retry) {
            controller.retryAttachmentTransfer(
                messageIdHex,
                attachmentIndex,
                onAccepted = { download() },
                onFailure = { markFailed(it) },
            )
        } else {
            download()
        }
    }

    /** Hands a downloaded clip to the conversation-owned viewer. */
    fun dispatchViewerOpen() {
        if (load.transfer.cancelling || load.sendingFromStagedFile) return
        onOpenConversationMedia(singleAttachmentViewerOpenRequest(record, attachmentIndex, reference, mine))
    }

    /** Revalidates a cached bubble off-main; an evicted clip downloads again in place instead of opening. */
    suspend fun dispatchReadyVideo() {
        val playableFile = withContext(Dispatchers.IO) { validatedAttachmentCacheFile(localFile) }
        if (playableFile == null) {
            localFile = null
            state.clearPoster()
            state.reloadToken++
            requestDownload()
            return
        }
        localFile = playableFile
        state.failed = false
        dispatchViewerOpen()
    }

    persistedAttachmentDownloadEffect(
        messageIdHex = messageIdHex,
        attachmentIndex = attachmentIndex,
        sourceEpoch = epoch,
        controller = controller,
        appState = appState,
        isReady = { localFile != null },
        ensureMaterialization = load::ensurePersistedMaterialization,
    )

    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = ConversationMediaTileShape,
        modifier = modifier.then(imageBubbleSizing(bubbleAspectRatio, sourceShortSideFromDim(reference.dim))),
    ) {
        Box(contentAlignment = Alignment.Center) {
            VideoPosterBackdrop(state.posterBitmap, load.thumbhashImage, messageIdHex, attachmentIndex, epoch)
            if (load.transferShown) {
                TileTransferControl(
                    load.transfer,
                    ::requestDownload,
                    Modifier.align(Alignment.Center),
                    showCaption = true,
                )
            }
            if (!load.transferShown) {
                // A failed send or playback makes Retry the disc's one action, so its glyph takes no tap of its own.
                val playbackFailed =
                    state.failed &&
                        !uploading &&
                        !state.loading &&
                        load.cacheProbeReady &&
                        (load.startDownload || localFile != null)
                val retry = if (uploadFailed) onRetryUpload ?: {} else ::retryFailedPlayback.takeIf { playbackFailed }
                VideoPlayDisc(
                    retry = retry,
                    onLongPress = onLongPress,
                    onOpen = {
                        when {
                            localFile != null -> scope.launch { dispatchReadyVideo() }
                            load.retainedPlaintextOnEntry -> dispatchViewerOpen()
                            load.sendingFromStagedFile -> Unit
                            else -> requestDownload()
                        }
                    },
                    modifier = Modifier.testTag(videoAttachmentOpenTestTag(messageIdHex, attachmentIndex)),
                ) {
                    VideoPlayDiscContent(
                        hasRetry = retry != null,
                        uploadFailed = uploadFailed,
                        uploading = uploading,
                        uploadProgress = uploadProgress,
                        cacheProbeReady = load.cacheProbeReady,
                        openingLabel = openingLabel,
                        needsExplicitDownload = !load.startDownload && localFile == null,
                        downloading = state.loading || (localFile == null && !load.sendingFromStagedFile),
                    )
                }
            }
            VideoDurationChip(durationMs = state.durationMs, modifier = Modifier.align(Alignment.BottomEnd))
        }
    }
}

/** Center glyph for [VideoPlayDisc], keeping retry, upload, download, and play states distinct. */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
private fun VideoPlayDiscContent(
    hasRetry: Boolean,
    uploadFailed: Boolean,
    uploading: Boolean,
    uploadProgress: () -> FileUploadProgress?,
    cacheProbeReady: Boolean,
    openingLabel: String,
    needsExplicitDownload: Boolean,
    downloading: Boolean,
) {
    when {
        hasRetry -> VideoRetryGlyph(uploadFailed)
        uploading -> VideoUploadIndicator(uploadProgress)
        !cacheProbeReady -> VideoDiscProgressRing(openingLabel)
        needsExplicitDownload ->
            Icon(
                Icons.Default.ArrowDownward,
                contentDescription = stringResource(R.string.media_tap_to_download),
                modifier = Modifier.size(24.dp),
            )
        downloading -> VideoDownloadingRing()
        else ->
            Icon(
                painter = painterResource(R.drawable.ic_play_arrow),
                contentDescription = stringResource(R.string.reply_media_video),
                modifier = Modifier.size(24.dp),
            )
    }
}

/** Immutable attachment inputs shared across video tile state and projection effects. */
internal data class VideoTileBinding(
    val controller: ConversationController,
    val appState: WhiteNoiseAppState,
    val messageIdHex: String,
    val attachmentIndex: Int,
    val reference: MediaAttachmentReferenceFfi,
    val mine: Boolean,
    val sender: String,
    val automaticDownloadsPaused: Boolean,
    val cacheAvailability: VideoCacheAvailability,
    val videoFileResolver: VideoViewerFileResolver,
    val gridTile: Boolean = false,
) {
    val pillKey: String get() = "$messageIdHex#$attachmentIndex"
    val epoch: ULong get() = reference.sourceEpoch
}

/** Snapshot of local disk, MDK-retained, and pending-upload availability for one video tile. */
private data class VideoTileAvailability(
    val hasLocalFile: Boolean,
    val cachedPlaintextOnEntry: Boolean,
    val retainedPlaintextOnEntry: Boolean,
    val sendingFromStagedFile: Boolean,
    val cacheProbeReady: Boolean,
) {
    /** True when local probes finished with no local bytes and no download has started. */
    fun isIdleRemoteReady(startDownload: Boolean): Boolean =
        !startDownload &&
            cacheProbeReady &&
            !hasLocalFile &&
            !cachedPlaintextOnEntry &&
            !retainedPlaintextOnEntry &&
            !sendingFromStagedFile
}

/** Epoch-scoped mutable Compose state owned by [rememberVideoTileLoadState]. */
internal class VideoTileState(
    initialPoster: ImageBitmap?,
) {
    val materializationLock = Mutex()
    var loading by mutableStateOf(false)
    var failed by mutableStateOf(false)
    var storageFailed by mutableStateOf(false)
    var posterBitmap by mutableStateOf(initialPoster)
    var durationMs by mutableLongStateOf(0L)
    var reloadToken by mutableIntStateOf(0)

    /** Fails this attachment, saying "Not enough storage" only when [cause] is a storage park. */
    fun markFailed(cause: Throwable? = null) {
        storageFailed = cause.parksForStorage()
        failed = true
    }

    fun clearPoster() {
        posterBitmap = null
        durationMs = 0L
    }
}

/** Shared load, availability, transfer, and poster state consumed by [MediaVideoBubble] and [MediaVideoGridTile]. */
@Suppress("LongParameterList")
internal class VideoTileLoadState(
    val state: VideoTileState,
    private val intentState: MutableState<AttachmentMaterializationIntent>,
    val retainedPlaintextOnEntry: Boolean,
    val sendingFromStagedFile: Boolean,
    val cacheProbeReady: Boolean,
    val startDownload: Boolean,
    val transfer: TileTransfer,
    val transferShown: Boolean,
    val thumbhashImage: ImageBitmap?,
) {
    /** Promotes this tile to an interactive download, clearing prior failure and restarting when retrying. */
    fun promoteInteractiveDownload(retry: Boolean) {
        if (retry) {
            state.failed = false
            state.reloadToken++
        }
        intentState.value = intentState.value.afterInteractiveRequest()
    }

    /** Re-arms materialization for a persisted in-place download once the clip is not staged for send. */
    fun ensurePersistedMaterialization() {
        if (!sendingFromStagedFile) promoteInteractiveDownload(state.failed)
    }
}

/** Intent, transfer observation, and whether the intent effect has absorbed the current policy. */
private data class VideoTileIntentAndTransfer(
    val intentState: MutableState<AttachmentMaterializationIntent>,
    val transfer: TileTransfer,
    val policySettled: Boolean,
)

/** Shared video attachment state for single bubbles and album tiles: local-availability probing, pending-upload
 * detection, auto-download policy, monotonic materialization intent, parked-storage restore, transfer observation,
 * materialization, and poster/duration projection.
 */
@Composable
internal fun rememberVideoTileLoadState(binding: VideoTileBinding): VideoTileLoadState {
    val controller = binding.controller
    val messageIdHex = binding.messageIdHex
    val attachmentIndex = binding.attachmentIndex
    val pillKey = binding.pillKey
    val epoch = binding.epoch
    val localFile by binding.cacheAvailability.file
    // MDK-retained bytes from a background download count as local, so the tile plays offline (#3308).
    val localAvailability =
        rememberLocalAttachmentAvailability(controller, messageIdHex, attachmentIndex, Pair(pillKey, epoch))
    val cachedPlaintextOnEntry by localAvailability
    val pending = if (binding.mine) controller.pendingAttachmentsList(messageIdHex).getOrNull(attachmentIndex) else null
    val retainedPendingVideoBytes = pending?.takeIf { it.isPendingVideo }?.inMemoryBytes
    val retainedPlaintextOnEntry = pending?.inMemoryBytes != null
    val sendingFromStagedFile = pending?.isFileBacked == true
    val state =
        remember(pillKey, epoch) {
            VideoTileState(controller.thumbnailFor(messageIdHex, attachmentIndex)?.asImageBitmap())
        }
    val probesReady =
        (binding.cacheAvailability.resolved.value && localAvailability.resolved.value) ||
            localFile != null ||
            cachedPlaintextOnEntry ||
            retainedPlaintextOnEntry ||
            sendingFromStagedFile
    val availability =
        VideoTileAvailability(
            hasLocalFile = localFile != null,
            cachedPlaintextOnEntry = cachedPlaintextOnEntry,
            retainedPlaintextOnEntry = retainedPlaintextOnEntry,
            sendingFromStagedFile = sendingFromStagedFile,
            cacheProbeReady = probesReady,
        )
    val (intentState, transfer, policySettled) = rememberVideoIntentAndTransfer(binding, state, availability)
    val startDownload = intentState.value.shouldMaterialize
    // Offer Download only once both host/MDK probes answered and the intent absorbed the policy they produced.
    val cacheProbeReady = localFile != null || sendingFromStagedFile || startDownload || (probesReady && policySettled)
    videoMaterializationEffect(binding, state, intentState, cachedPlaintextOnEntry)
    videoPosterEffects(binding, state, localFile, retainedPendingVideoBytes)
    return VideoTileLoadState(
        state = state,
        intentState = intentState,
        retainedPlaintextOnEntry = retainedPlaintextOnEntry,
        sendingFromStagedFile = sendingFromStagedFile,
        cacheProbeReady = cacheProbeReady,
        startDownload = startDownload,
        transfer = transfer,
        transferShown = transfer.visible && localFile == null,
        thumbhashImage = rememberThumbhashImage(binding.reference.thumbhash),
    )
}

/** Computes auto-download policy, monotonic materialization intent, parked-storage restore, and transfer state. */
@Composable
private fun rememberVideoIntentAndTransfer(
    binding: VideoTileBinding,
    state: VideoTileState,
    availability: VideoTileAvailability,
): VideoTileIntentAndTransfer {
    val controller = binding.controller
    val messageIdHex = binding.messageIdHex
    val attachmentIndex = binding.attachmentIndex
    val cancelledByReader = controller.automaticAttachmentDownloadSuppressed(messageIdHex, attachmentIndex)
    val autoDownload = binding.appState.shouldAutoDownloadMedia(MediaAutoDownloadType.Video) && !cancelledByReader
    val policyAllowsMaterialization =
        availability.cacheProbeReady &&
            shouldStartVideoAttachmentDownload(
                mine = binding.mine,
                videoAutoDownload = autoDownload,
                automaticDownloadsPaused = binding.automaticDownloadsPaused,
                hasCachedAttachment = availability.cachedPlaintextOnEntry,
                hasCachedFile = availability.hasLocalFile,
                hasRetainedPlaintext = availability.retainedPlaintextOnEntry,
                sendingFromStagedFile = availability.sendingFromStagedFile,
            )
    var appliedPolicy by remember(binding.pillKey) { mutableStateOf<Boolean?>(null) }
    val intentState =
        rememberAttachmentMaterializationIntent(
            identity = binding.pillKey,
            policyAllowsMaterialization = policyAllowsMaterialization,
            onPolicyApplied = { appliedPolicy = it },
        )
    val materializationIntent = intentState.value
    val startDownload = materializationIntent.shouldMaterialize
    val failed = state.failed
    val storageFailed = state.storageFailed
    restoreParkedDownloadOnEntry(
        identity = Triple(controller, messageIdHex, attachmentIndex),
        enabled = !binding.mine && !startDownload && !cancelledByReader,
        parkedByReader = failed && storageFailed && materializationIntent.readerRequested,
        recordParkedByReader = { controller.recordReaderParkedDownload(messageIdHex, attachmentIndex) },
        readerParkHeld = { controller.readerDownloadParkedForStorage(messageIdHex, attachmentIndex) },
    ) { intentState.value = intentState.value.afterParkedDownloadFound() }
    val transfer =
        rememberTileTransfer(
            controller = controller,
            messageIdHex = messageIdHex,
            attachmentIndex = attachmentIndex,
            reference = binding.reference,
            mine = binding.mine,
            suppressed = cancelledByReader,
            observeNative = startDownload,
            failedLocally = failed && !availability.hasLocalFile && !state.loading,
            storageBlockedLocally = storageFailed && failed && !availability.hasLocalFile && !state.loading,
            idleRemoteReady = availability.isIdleRemoteReady(startDownload),
        )
    storageReadmissionEffect(controller, messageIdHex, attachmentIndex, parked = failed && storageFailed) {
        state.failed = false
        state.storageFailed = false
        state.reloadToken++
    }
    return VideoTileIntentAndTransfer(
        intentState = intentState,
        transfer = transfer,
        policySettled = appliedPolicy == policyAllowsMaterialization,
    )
}

/** Runs serialized video materialization and records cancellation or failure against the tile state. */
@Composable
private fun videoMaterializationEffect(
    binding: VideoTileBinding,
    state: VideoTileState,
    intentState: MutableState<AttachmentMaterializationIntent>,
    cachedPlaintextOnEntry: Boolean,
) {
    val context = LocalContext.current
    val materializationIntent = intentState.value
    LaunchedEffect(binding.pillKey, binding.epoch, materializationIntent, cachedPlaintextOnEntry, state.reloadToken) {
        if (binding.cacheAvailability.file.value != null || !materializationIntent.shouldMaterialize) {
            return@LaunchedEffect
        }
        state.loading = true
        runCatching {
            // Drain the old shared publication before Retry can join a fresh file load.
            state.materializationLock.withLock {
                binding.videoFileResolver(
                    context,
                    binding.controller,
                    binding.messageIdHex,
                    binding.attachmentIndex,
                    binding.reference,
                    binding.mine,
                    materializationIntent.priority,
                )
            }
        }.onSuccess { f ->
            currentCoroutineContext().ensureActive()
            binding.cacheAvailability.file.value = f
            state.failed = false
        }.onFailure {
            currentCoroutineContext().ensureActive()
            intentState.value =
                intentState.value.afterMaterializationFailure(it) { cause ->
                    val tag = if (binding.gridTile) "MediaVideoGridTile" else "MediaVideoBubble"
                    val message =
                        if (binding.gridTile) "video_tile_auto_materialize_failed" else "video_auto_materialize_failed"
                    Log.w(tag, message)
                    state.markFailed(cause)
                }
        }
        state.loading = false
    }
}

/** Projects pending in-memory bytes and materialized files into cached poster bitmaps and durations. */
@Composable
private fun videoPosterEffects(
    binding: VideoTileBinding,
    state: VideoTileState,
    localFile: File?,
    retainedPendingVideoBytes: ByteArray?,
) {
    LaunchedEffect(binding.pillKey, retainedPendingVideoBytes) {
        val bytes = retainedPendingVideoBytes ?: return@LaunchedEffect
        if (state.posterBitmap != null && state.durationMs > 0L) return@LaunchedEffect
        val frame = withContext(Dispatchers.IO) { pendingVideoPosterFrame(bytes, state.posterBitmap == null) }
        if (frame.durationMs > 0L) state.durationMs = frame.durationMs
        val bitmap = frame.bitmap
        if (bitmap != null && state.posterBitmap == null) {
            binding.controller.cacheThumbnail(binding.messageIdHex, binding.attachmentIndex, bitmap)
            state.posterBitmap = bitmap.asImageBitmap()
        }
    }
    LaunchedEffect(localFile) {
        val f = localFile ?: return@LaunchedEffect
        // Poster may already be seeded from cache after a sourceEpoch upgrade; still read duration without decoding.
        val posterBitmap = state.posterBitmap
        if (posterBitmap != null && state.durationMs > 0L) return@LaunchedEffect
        val needsPoster = posterBitmap == null
        val domain = receivedVideoTrustDomain(binding.controller, binding.reference, binding.mine, binding.sender)
        val (bm, dur) =
            withContext(Dispatchers.IO) {
                holdCacheFileInUse(f)
                try {
                    val probed = probeVideoPoster(f, needsPoster, domain)
                    probed?.poster to (probed?.durationMs ?: 0L)
                } finally {
                    releaseCacheFileInUse(f)
                }
            }
        if (dur > 0L) state.durationMs = dur
        if (bm != null && state.posterBitmap == null) {
            binding.controller.cacheThumbnail(binding.messageIdHex, binding.attachmentIndex, bm)
            state.posterBitmap = bm.asImageBitmap()
        }
    }
}

// The prototype's video affordances: a 44dp inverse-surface disc with a 24dp glyph, and a duration chip.
internal val VIDEO_PLAY_DISC_SIZE = 44.dp
internal const val VIDEO_PLAY_DISC_ALPHA = 0.88f
internal const val VIDEO_DURATION_CHIP_ALPHA = 0.8f
