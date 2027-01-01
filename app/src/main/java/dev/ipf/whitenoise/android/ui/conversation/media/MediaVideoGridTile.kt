package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.retryAttachmentTransfer
import dev.ipf.whitenoise.android.ui.icons.Icons
import dev.ipf.whitenoise.android.ui.icons.filled.ArrowDownward
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Inline albums prepare video bodies according to download policy. Shared media uses existing previews and opens
 * retained videos on tap. A video still being sent from a staged file waits for MDK confirmation.
 * The conversation viewer can continue opening a video after the tile is disposed.
 */
@Suppress("FunctionNaming", "LongMethod", "CyclomaticComplexMethod")
@Composable
internal fun MediaVideoGridTile(
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    mine: Boolean,
    onTap: () -> Unit,
    overflowCount: Int,
    modifier: Modifier = Modifier,
    onLongPress: () -> Unit = {},
    uploading: Boolean = false,
    sender: String = "",
    materializeAutomatically: Boolean = true,
    batchDownloading: Boolean = false,
    videoFileResolver: VideoViewerFileResolver = ::resolveVideoViewerFile,
    cacheFileProbe: VideoAttachmentCacheProbe = ::cachedVideoAttachmentFile,
) {
    val context = LocalContext.current
    val epoch = reference.sourceEpoch
    val probe = rememberOwnedVideoProbe(controller, cacheFileProbe, videoFileResolver)
    val cacheAvailability =
        rememberCachedVideoAttachmentFileState(context, messageIdHex, attachmentIndex, reference, probe)
    var localFile by cacheAvailability.file
    val tapScope = rememberCoroutineScope()
    val automaticDownloadsPaused = controller.automaticEncryptedAttachmentDownloadsPaused(sender.ifBlank { null })
    val load =
        rememberVideoTileLoadState(
            VideoTileBinding(
                controller = controller,
                appState = appState,
                messageIdHex = messageIdHex,
                attachmentIndex = attachmentIndex,
                reference = reference,
                mine = mine,
                sender = sender,
                automaticDownloadsPaused = automaticDownloadsPaused,
                cacheAvailability = cacheAvailability,
                videoFileResolver = videoFileResolver,
                gridTile = true,
                materializeAutomatically = materializeAutomatically,
                batchDownloading = batchDownloading,
            ),
        )

    val state = load.state
    val readyPlay = load.readyToPlay(localFile, includeRetained = !materializeAutomatically)
    val hasPreview = state.posterBitmap != null || load.thumbhashImage != null
    val downloadOverPreview =
        !materializeAutomatically &&
            hasPreview &&
            !readyPlay &&
            !state.failed &&
            load.cacheProbeReady &&
            !load.startDownload

    /**
     * Opens a clip on the device or downloads one that is not, in place. The explicit Retry control lands here
     * directly, so it retries this tile's download even on the "+N" overflow tile.
     */
    fun downloadOrOpen(retry: Boolean = load.shouldRetryDownload(localFile)) {
        if (load.transfer.cancelling || load.sendingFromStagedFile || !load.cacheProbeReady) return
        val download = {
            load.promoteInteractiveDownload(retry)
            controller.requestAttachmentDownload(messageIdHex, attachmentIndex)
        }
        when {
            // The reader's own clip still held in memory for its upload is on the device whatever its file did.
            load.retainedPlaintextOnEntry -> onTap()
            load.tapOpensLocally(localFile) && !retry ->
                tapScope.launch {
                    reopenGridTileVideo(localFile, controller, messageIdHex, attachmentIndex, load, onTap) {
                        localFile = null
                        state.resetMissingForReload()
                        download()
                    }
                }
            retry ->
                controller.retryAttachmentTransfer(
                    messageIdHex,
                    attachmentIndex,
                    onAccepted = { download() },
                    onFailure = { state.markFailed(it) },
                )
            else -> download()
        }
    }

    /**
     * Handles a tap on the tile. The "+N" overflow always opens the album, whether this tile's own download failed,
     * was cancelled or was evicted. Any other tile opens a clip on the device, downloaded or the reader's own still
     * held in memory for its upload, and only downloads one that is not, in place: it never opens once it arrives,
     * and a later tap opens it. A downloaded file is checked again at tap time, off the main thread, so one the cache
     * evicted while the tile stayed on screen is downloaded again rather than opened. While the reader's Cancel awaits
     * acknowledgement a tap does nothing, so it cannot restart that transfer, and a video still being sent from its
     * staged file has nothing to download yet.
     */
    fun onTileTap() {
        if (load.transfer.cancelling) return
        // The "+N" overflow is album navigation, so it opens the album whatever this tile's own download did.
        if (overflowCount > 0) onTap() else downloadOrOpen()
    }

    persistedAttachmentDownloadEffect(
        messageIdHex = messageIdHex,
        attachmentIndex = attachmentIndex,
        sourceEpoch = epoch,
        controller = controller,
        appState = appState,
        isReady = { load.isLocalReady(localFile) },
        ensureMaterialization = load::ensurePersistedMaterialization,
    )

    Box(
        modifier =
            modifier
                .onSizeChanged(load.decodeRequest::onSizeChanged)
                .testTag(videoAttachmentOpenTestTag(messageIdHex, attachmentIndex))
                .combinedClickable(onLongClick = onLongPress, onClick = { onTileTap() }),
    ) {
        VideoPosterBackdrop(
            poster = state.posterBitmap,
            thumbhashImage = load.thumbhashImage,
            messageIdHex = messageIdHex,
            attachmentIndex = attachmentIndex,
            sourceEpoch = epoch,
            gridTile = true,
        )
        if (load.transferShown) {
            TileTransferControl(load.transfer, ::downloadOrOpen, Modifier.align(Alignment.Center))
        } else if (downloadOverPreview) {
            VideoPreviewDownloadGlyph(Modifier.align(Alignment.TopEnd).padding(6.dp))
        } else {
            VideoGridTilePlayDisc(
                readyPlay = readyPlay,
                failed = state.failed,
                cacheProbeReady = load.cacheProbeReady,
                startDownload = load.startDownload,
                openingLabel = stringResource(R.string.media_opening),
                modifier = Modifier.align(Alignment.Center),
            )
        }
        VideoDurationChip(durationMs = state.durationMs, modifier = Modifier.align(Alignment.BottomEnd))
        VideoGridTileScrims(state.failed, overflowCount)
        if (uploading) MediaTileUploadingScrim(Modifier.matchParentSize())
    }
}

/** Dims an unavailable clip and draws the album overflow count above it when needed. */
@Suppress("FunctionNaming")
@Composable
@NonRestartableComposable
private fun BoxScope.VideoGridTileScrims(
    failed: Boolean,
    overflowCount: Int,
) {
    // The centered Retry control already shows the failure glyph.
    if (failed) {
        Box(
            modifier =
                Modifier
                    .matchParentSize()
                    .background(Color.Black.copy(alpha = VIDEO_UNAVAILABLE_SCRIM_ALPHA)),
        )
    }
    if (overflowCount > 0) {
        Box(
            modifier =
                Modifier
                    .matchParentSize()
                    .background(Color.Black.copy(alpha = ALBUM_OVERFLOW_SCRIM_ALPHA)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                "+$overflowCount",
                color = Color.White,
                style = MaterialTheme.typography.titleLarge,
            )
        }
    }
}

/** Revalidates a cached grid-tile clip off-main before opening or restarting its download. */
@Suppress("LongParameterList")
private suspend fun reopenGridTileVideo(
    localFile: java.io.File?,
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    load: VideoTileLoadState,
    onOpen: () -> Unit,
    onMissing: () -> Unit,
) {
    val playable = withContext(Dispatchers.IO) { validatedAttachmentCacheFile(localFile) }
    reopenOrDownloadVideo(
        playableFile = playable,
        controller = controller,
        messageIdHex = messageIdHex,
        attachmentIndex = attachmentIndex,
        retainedPlaintextOnEntry = load.retainedPlaintextOnEntry,
        onOpen = { onOpen() },
        onRemoteMissing = onMissing,
    )
}

/** A compact indicator leaves the poster readable. The entire tile remains the download control. */
@Suppress("FunctionNaming")
@Composable
private fun VideoPreviewDownloadGlyph(modifier: Modifier = Modifier) {
    Surface(
        color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = VIDEO_PLAY_DISC_ALPHA),
        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
        shape = CircleShape,
        modifier = modifier.size(26.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                Icons.Default.ArrowDownward,
                contentDescription = stringResource(R.string.media_tap_to_download),
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

/** Centered play/download/retry/progress disc for one album video tile. */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
private fun VideoGridTilePlayDisc(
    readyPlay: Boolean,
    failed: Boolean,
    cacheProbeReady: Boolean,
    startDownload: Boolean,
    openingLabel: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = VIDEO_PLAY_DISC_ALPHA),
        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
        shape = CircleShape,
        modifier = modifier.size(VIDEO_PLAY_DISC_SIZE),
    ) {
        Box(contentAlignment = Alignment.Center) {
            when {
                readyPlay ->
                    Icon(
                        painter = painterResource(R.drawable.ic_play_arrow),
                        contentDescription = stringResource(R.string.reply_media_video),
                        modifier = Modifier.size(24.dp),
                    )
                failed ->
                    Icon(
                        painterResource(R.drawable.ic_refresh),
                        contentDescription = stringResource(R.string.video_failed),
                        modifier = Modifier.size(24.dp),
                    )
                !cacheProbeReady -> VideoDiscProgressRing(openingLabel)
                !startDownload ->
                    Icon(
                        Icons.Default.ArrowDownward,
                        contentDescription = stringResource(R.string.media_tap_to_download),
                        modifier = Modifier.size(24.dp),
                    )
                else -> VideoDiscProgressRing()
            }
        }
    }
}

/** Album overflow tiles share one dim across photos and videos. */
private const val ALBUM_OVERFLOW_SCRIM_ALPHA = 0.58f

/** An unavailable clip keeps its poster readable under a light dim while Retry carries the failure glyph. */
private const val VIDEO_UNAVAILABLE_SCRIM_ALPHA = 0.28f
