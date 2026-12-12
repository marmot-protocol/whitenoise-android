package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
 * Single video tile in an album grid. Auto-materialises on first
 * composition (mine + cached short-circuit; otherwise FFI download honoring
 * the auto-download policy), decodes a scaled poster, overlays a centered
 * play affordance. An own video still being sent from its staged file is
 * neither materialized nor opened until MDK confirms it. Tap delegates the logical attachment immediately so a
 * conversation-owned viewer can continue materialization after this lazy tile is disposed.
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
    videoFileResolver: VideoViewerFileResolver = ::resolveVideoViewerFile,
    cacheFileProbe: VideoAttachmentCacheProbe = ::cachedVideoAttachmentFile,
) {
    val context = LocalContext.current
    val epoch = reference.sourceEpoch
    val cacheAvailability =
        rememberCachedVideoAttachmentFileState(context, messageIdHex, attachmentIndex, reference, cacheFileProbe)
    var localFile by cacheAvailability.file
    val openingLabel = stringResource(R.string.media_opening)
    val tapScope = rememberCoroutineScope()
    val automaticDownloadsPaused = controller.automaticAttachmentDownloadsPaused(sender.ifBlank { null })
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
            ),
        )

    val state = load.state

    /**
     * Opens a clip on the device or downloads one that is not, in place. The explicit Retry control lands here
     * directly, so it retries this tile's download even on the "+N" overflow tile.
     */
    fun downloadOrOpen(retry: Boolean = state.failed || (localFile == null && load.transfer.needsDeliberateRetry)) {
        if (load.transfer.cancelling || load.sendingFromStagedFile || !load.cacheProbeReady) return
        val download = {
            load.promoteInteractiveDownload(retry)
            controller.requestAttachmentDownload(messageIdHex, attachmentIndex)
        }
        when {
            // The reader's own clip still held in memory for its upload is on the device whatever its file did.
            load.retainedPlaintextOnEntry -> onTap()
            localFile != null && !retry ->
                tapScope.launch {
                    val playable = withContext(Dispatchers.IO) { validatedAttachmentCacheFile(localFile) }
                    if (playable != null) {
                        onTap()
                    } else {
                        localFile = null
                        state.reloadToken++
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
        isReady = { localFile != null },
        ensureMaterialization = load::ensurePersistedMaterialization,
    )

    Box(
        modifier =
            modifier
                .testTag(videoAttachmentOpenTestTag(messageIdHex, attachmentIndex))
                .combinedClickable(
                    onLongClick = onLongPress,
                    onClick = { onTileTap() },
                ),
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
            TileTransferControl(load.transfer, { downloadOrOpen(retry = true) }, Modifier.align(Alignment.Center))
        }
        if (!load.transferShown) {
            Surface(
                color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = VIDEO_PLAY_DISC_ALPHA),
                contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                shape = CircleShape,
                modifier =
                    Modifier
                        .align(Alignment.Center)
                        .size(VIDEO_PLAY_DISC_SIZE),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    val readyPlay =
                        load.sendingFromStagedFile || (!state.failed && load.cacheProbeReady && localFile != null)
                    when {
                        readyPlay ->
                            Icon(
                                painter = painterResource(R.drawable.ic_play_arrow),
                                contentDescription = stringResource(R.string.reply_media_video),
                                modifier = Modifier.size(24.dp),
                            )
                        state.failed ->
                            Icon(
                                painterResource(R.drawable.ic_refresh),
                                contentDescription = stringResource(R.string.video_failed),
                                modifier = Modifier.size(24.dp),
                            )
                        !load.cacheProbeReady -> VideoDiscProgressRing(openingLabel)
                        !load.startDownload ->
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
        VideoDurationChip(durationMs = state.durationMs, modifier = Modifier.align(Alignment.BottomEnd))
        // An unplayable clip is dimmed and badged rather than left looking merely slow. While the transfer control owns
        // the centre its Retry glyph is the failure cue, so the badge only dims the tile instead of covering it.
        if (state.failed) {
            Box(
                modifier =
                    Modifier
                        .matchParentSize()
                        .background(Color.Black.copy(alpha = VIDEO_UNAVAILABLE_SCRIM_ALPHA)),
                contentAlignment = Alignment.Center,
            ) {
                if (!load.transferShown) {
                    Icon(
                        painter = painterResource(R.drawable.ic_warning),
                        contentDescription = stringResource(R.string.video_failed),
                        modifier = Modifier.size(VIDEO_UNAVAILABLE_GLYPH),
                        tint = MaterialTheme.colorScheme.inverseOnSurface,
                    )
                }
            }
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
        if (uploading) MediaTileUploadingScrim(Modifier.matchParentSize())
    }
}

/** Album overflow tiles share one dim across photos and videos. */
private const val ALBUM_OVERFLOW_SCRIM_ALPHA = 0.58f

/** An unavailable clip keeps its poster readable under a light dim and a warning glyph. */
private const val VIDEO_UNAVAILABLE_SCRIM_ALPHA = 0.28f
private val VIDEO_UNAVAILABLE_GLYPH = 28.dp
