package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.annotation.VisibleForTesting
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.VoicePlaybackController
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
import dev.ipf.whitenoise.android.media.isEphemeralPlaybackFileName
import dev.ipf.whitenoise.android.media.playbackErrorInvalidatesAttachmentCache
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.retryAttachmentTransfer
import dev.ipf.whitenoise.android.ui.common.shapedPressFeedback
import dev.ipf.whitenoise.android.ui.common.shapedTouchTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

private val videoPlaybackAudioAttributes =
    androidx.media3.common.AudioAttributes
        .Builder()
        .setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MOVIE)
        .setUsage(androidx.media3.common.C.USAGE_MEDIA)
        .build()

/**
 * One page of the full-screen pager. Owns its own download + decode + pan/zoom
 * state so swiping to a sibling page doesn't carry zoom across, and disposing
 * the page recycles the multi-MB native bitmap instead of leaning on GC. The
 * pager precomposes one page either side by default, so transfer and playback
 * are gated on [isCurrent] to avoid concurrent downloads and decoders. Lifecycle STOP
 * and noisy audio routes pause playback; pending or replaced files retain pause intent so
 * foreground return cannot start audio without a new page selection or an explicit Play action.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Suppress("FunctionNaming", "LongMethod", "TooGenericExceptionCaught", "SwallowedException")
@Composable
internal fun VideoViewerPage(
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    isCurrent: Boolean,
    mine: Boolean,
    onPlayerChanged: (androidx.media3.common.Player?) -> Unit = {},
    videoFileResolver: VideoViewerFileResolver = ::resolveVideoViewerFile,
    controlsVisible: Boolean = true,
    onControlsVisibleChange: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val latestReference by rememberUpdatedState(reference)
    val latestOnPlayerChanged by rememberUpdatedState(onPlayerChanged)
    val latestOnControlsVisibleChange by rememberUpdatedState(onControlsVisibleChange)
    val contentKey = videoAttachmentContentKey(messageIdHex, attachmentIndex, reference)
    // Remember STOP even while the file is pending and background recomposition is suspended.
    // A deliberate new page/open gets fresh admission; foreground return alone never rearms it.
    val autoplayAllowed =
        remember(contentKey, isCurrent, lifecycle) {
            mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        }
    DisposableEffect(autoplayAllowed, lifecycle) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) autoplayAllowed.value = false
            }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val playbackRecoveryJob = remember(contentKey) { mutableStateOf<Job?>(null) }
    cancelJobOnStopOrDisposeEffect(playbackRecoveryJob)
    val fallbackResumePositions = remember(contentKey) { VideoResumePositions(capacity = 1) }
    val pendingSeekAfterRetireMs = remember(contentKey) { mutableStateOf<Long?>(null) }
    val localFileState =
        rememberControllerCachedVideoFile(
            controller = controller,
            messageIdHex = messageIdHex,
            attachmentIndex = attachmentIndex,
            reference = reference,
        ).file
    var localFile by localFileState
    var playbackInvalidated by remember(contentKey) { mutableStateOf(false) }
    var cacheInvalidating by remember(contentKey) { mutableStateOf(false) }
    var loadFailed by remember(contentKey) { mutableStateOf(false) }
    var reloadToken by remember(contentKey) { mutableIntStateOf(0) }
    val transfer =
        rememberTileTransfer(
            controller = controller,
            messageIdHex = messageIdHex,
            attachmentIndex = attachmentIndex,
            reference = reference,
            mine = mine,
            suppressed = false,
            observeNative = isCurrent && localFile == null && (!playbackInvalidated || cacheInvalidating),
            failedLocally = loadFailed,
        )
    videoViewerMaterializationEffect(
        contentKey = contentKey,
        sourceEpoch = reference.sourceEpoch,
        isCurrent = isCurrent,
        reloadToken = reloadToken,
        playbackInvalidated = playbackInvalidated,
        localFileState = localFileState,
        videoFileResolver = videoFileResolver,
        context = context,
        controller = controller,
        messageIdHex = messageIdHex,
        attachmentIndex = attachmentIndex,
        reference = reference,
        mine = mine,
        onLoadFailedChanged = { loadFailed = it },
    )
    val file = localFile
    if (file == null) {
        // Without a player there are no controls to reveal hidden chrome, so a page that loads or loses its
        // player restores the chrome rather than stranding Close behind a retry state.
        LaunchedEffect(contentKey) { latestOnControlsVisibleChange(true) }
        VideoViewerUnavailable(
            cacheInvalidating = cacheInvalidating,
            playbackInvalidated = playbackInvalidated,
            loadFailed = loadFailed,
            transfer = transfer,
            onPlaybackRetry = {
                retryVideoPlaybackInViewer(
                    controller = controller,
                    scope = scope,
                    playbackRecoveryJob = playbackRecoveryJob,
                    context = context,
                    messageIdHex = messageIdHex,
                    attachmentIndex = attachmentIndex,
                    reference = reference,
                    mine = mine,
                    onStateChange = { invalidating, invalidated, recovered ->
                        cacheInvalidating = invalidating
                        playbackInvalidated = invalidated
                        if (recovered != null) localFile = recovered
                    },
                )
            },
            onLoadRetry = {
                controller.retryAttachmentTransfer(
                    messageIdHex,
                    attachmentIndex,
                    onAccepted = {
                        loadFailed = false
                        reloadToken++
                    },
                    onFailure = { loadFailed = true },
                )
            },
        )
        return
    }
    val playerKey = videoViewerPlayerKey(file, messageIdHex, attachmentIndex, reference)
    var retiredOnEnd by remember(playerKey) { mutableStateOf(false) }
    val exo =
        remember(playerKey) {
            createVideoViewerPlayer(context, file) { player, error ->
                handleVideoViewerPlayerError(
                    error = error,
                    file = file,
                    retiredOnEnd = retiredOnEnd,
                    playbackInvalidated = playbackInvalidated,
                    cacheInvalidating = cacheInvalidating,
                    scope = scope,
                    playbackRecoveryJob = playbackRecoveryJob,
                    clearCache = {
                        clearVideoAttachmentCacheAfterPlaybackFailure(
                            context,
                            controller,
                            messageIdHex,
                            attachmentIndex,
                            latestReference,
                            mine,
                        )
                    },
                    onRetiredReload = {
                        pendingSeekAfterRetireMs.value = player.currentPosition.takeIf { it > 0L }
                        localFile = null
                    },
                    onStateChange = { invalidated, invalidating, clearFile ->
                        playbackInvalidated = invalidated
                        cacheInvalidating = invalidating
                        if (clearFile) localFile = null
                    },
                )
            }
        }
    DisposableEffect(exo) {
        latestOnPlayerChanged(exo)
        onDispose {
            latestOnPlayerChanged(null)
            exo.release()
        }
    }
    // Where the conversation left this video; disposed before the release above, so it records the position first.
    val resume = rememberVideoResumeHandle(exo, playerKey, fallbackResumePositions)
    VideoViewerPlayerLifecycleEffects(exo, lifecycle, autoplayAllowed) { retiredOnEnd = true }
    // Hold the ephemeral playback file only while this page is current, started, and not retired at natural completion.
    HoldCacheFileWhileComposed(file, active = isCurrent && !retiredOnEnd) { localFile = null }
    VideoViewerPageActiveEffect(
        isCurrent,
        exo,
        file,
        lifecycle,
        autoplayAllowed,
        resume,
        pendingSeekAfterRetireMs,
    ) { localFile = null }
    VideoViewerSurface(
        player = exo,
        controlsVisible = controlsVisible,
        onControlsVisibleChange = latestOnControlsVisibleChange,
        onReplayEnded =
            ephemeralReplayAction(file) {
                autoplayAllowed.value = true
                pendingSeekAfterRetireMs.value = null
                localFile = null
            },
        onSeekAfterRetire =
            ephemeralSeekAfterRetireAction(file, retiredOnEnd) { targetMs ->
                autoplayAllowed.value = false
                pendingSeekAfterRetireMs.value = targetMs
                localFile = null
            },
        modifier = Modifier.fillMaxSize().background(Color.Black),
    )
}

/** Routes a viewer playback error: rematerializes retired ended files or invalidates corrupt caches. */
@VisibleForTesting
@Suppress("LongParameterList", "TooGenericExceptionCaught")
internal fun handleVideoViewerPlayerError(
    error: androidx.media3.common.PlaybackException,
    file: java.io.File,
    retiredOnEnd: Boolean,
    playbackInvalidated: Boolean,
    cacheInvalidating: Boolean,
    scope: kotlinx.coroutines.CoroutineScope,
    playbackRecoveryJob: androidx.compose.runtime.MutableState<Job?>,
    clearCache: suspend () -> Unit,
    onRetiredReload: () -> Unit,
    onStateChange: (invalidated: Boolean, invalidating: Boolean, clearFile: Boolean) -> Unit,
) {
    val ephemeral = isEphemeralPlaybackFileName(file.name) || EphemeralPlaybackStore.isKnownFile(file)
    val sweptBeforePlay =
        error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND &&
            !EphemeralPlaybackStore.isTrackedFile(file)
    when {
        !playbackErrorInvalidatesAttachmentCache(error) -> Unit
        ephemeral && (retiredOnEnd || sweptBeforePlay) -> onRetiredReload()
        playbackInvalidated || cacheInvalidating -> Unit
        else -> {
            onStateChange(true, true, false)
            playbackRecoveryJob.value =
                scope.launch {
                    try {
                        clearCache()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (
                        @Suppress("SwallowedException") _: Throwable,
                    ) {
                        // Recovery already marks playbackInvalidated and clears localFile in finally.
                    } finally {
                        onStateChange(true, false, true)
                    }
                }
        }
    }
}

/**
 * Returns [onReplay] when [file] is an ephemeral playback file that must rematerialize after natural completion.
 */
private fun ephemeralReplayAction(
    file: java.io.File,
    onReplay: () -> Unit,
): (() -> Unit)? {
    val ephemeral = isEphemeralPlaybackFileName(file.name) || EphemeralPlaybackStore.isKnownFile(file)
    return onReplay.takeIf { ephemeral }
}

/** Returns [onSeek] when an ephemeral playback [file] was retired on completion and needs rematerialization to seek. */
private fun ephemeralSeekAfterRetireAction(
    file: java.io.File,
    retiredOnEnd: Boolean,
    onSeek: (Long) -> Unit,
): ((Long) -> Unit)? {
    val ephemeral = isEphemeralPlaybackFileName(file.name) || EphemeralPlaybackStore.isKnownFile(file)
    return onSeek.takeIf { retiredOnEnd && ephemeral }
}

/** Owns the current pager page's decoder/audio focus; switching off-page saves resume position and retires the file. */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
private fun VideoViewerPageActiveEffect(
    isCurrent: Boolean,
    exo: androidx.media3.common.Player,
    file: java.io.File,
    lifecycle: Lifecycle,
    autoplayAllowed: androidx.compose.runtime.MutableState<Boolean>,
    resume: VideoResumeHandle?,
    pendingSeekAfterRetireMs: androidx.compose.runtime.MutableState<Long?>,
    onClearEphemeralFile: () -> Unit,
) {
    LaunchedEffect(isCurrent, exo) {
        if (isCurrent) {
            VoicePlaybackController.pause()
            exo.playWhenReady = autoplayAllowed.value && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            exo.prepare()
            val pendingSeek = pendingSeekAfterRetireMs.value
            if (pendingSeek != null) {
                pendingSeekAfterRetireMs.value = null
                resume?.takeRestorePosition()
                resume?.onSeek()
                exo.seekTo(pendingSeek)
            } else {
                resume?.restoreInto(exo)
            }
        } else {
            resume?.saveFrom(exo)
            exo.playWhenReady = false
            exo.stop()
            if (isEphemeralPlaybackFileName(file.name) || EphemeralPlaybackStore.isKnownFile(file)) {
                onClearEphemeralFile()
            }
        }
    }
}

/** Creates the viewer's local video player configured with audio focus, noisy-route handling, and error reporting. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun createVideoViewerPlayer(
    context: android.content.Context,
    file: java.io.File,
    onError: (androidx.media3.common.Player, androidx.media3.common.PlaybackException) -> Unit,
): androidx.media3.common.Player {
    val player = requireNotNull(localVideoPlayer(context, android.net.Uri.fromFile(file)))
    player.setAudioAttributes(videoPlaybackAudioAttributes, true)
    player.setHandleAudioBecomingNoisy(true)
    player.addListener(
        object : androidx.media3.common.Player.Listener {
            /** Forwards player errors with the owning player instance for retired-file recovery. */
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                onError(player, error)
            }
        },
    )
    return player
}

/** Tracks lifecycle pause, autoplay intent, and terminal completion so ended playback releases its ephemeral file. */
@Suppress("FunctionNaming")
@Composable
private fun VideoViewerPlayerLifecycleEffects(
    exo: androidx.media3.common.Player,
    lifecycle: Lifecycle,
    autoplayAllowed: androidx.compose.runtime.MutableState<Boolean>,
    onPlaybackEnded: () -> Unit,
) {
    val latestOnPlaybackEnded by rememberUpdatedState(onPlaybackEnded)
    DisposableEffect(exo, lifecycle, autoplayAllowed) {
        val pauseListener =
            object : androidx.media3.common.Player.Listener {
                override fun onPlayWhenReadyChanged(
                    playWhenReady: Boolean,
                    reason: Int,
                ) {
                    autoplayAllowed.value = playWhenReady
                }

                /** Latches completion so ended ephemeral playback retires its file immediately. */
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == androidx.media3.common.Player.STATE_ENDED) latestOnPlaybackEnded()
                }
            }
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) exo.pause()
            }
        exo.addListener(pauseListener)
        lifecycle.addObserver(observer)
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) exo.pause()
        onDispose {
            exo.removeListener(pauseListener)
            lifecycle.removeObserver(observer)
        }
    }
}

/** Placeholder when a video cannot play: invalidated cache, invalidated playback or load failure. */
@VisibleForTesting
@Composable
@Suppress("FunctionNaming") // Jetpack Compose functions use UpperCamelCase.
internal fun VideoViewerUnavailable(
    cacheInvalidating: Boolean,
    playbackInvalidated: Boolean,
    loadFailed: Boolean,
    onPlaybackRetry: () -> Unit,
    onLoadRetry: () -> Unit,
    transfer: TileTransfer? = null,
) {
    val activeTransfer = transfer?.takeIf { it.visible }
    Box(
        modifier = Modifier.fillMaxSize().background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        when {
            cacheInvalidating && activeTransfer != null && (activeTransfer.active || activeTransfer.cancelling) ->
                TileTransferControl(
                    transfer = activeTransfer,
                    onRetry = onPlaybackRetry,
                    showCaption = true,
                )
            cacheInvalidating -> CircularProgressIndicator(color = Color.White, strokeWidth = 2.dp)
            playbackInvalidated -> {
                // The whole 48 dp box takes the tap; only the press highlight is round.
                val retryPress = remember { MutableInteractionSource() }
                Box(Modifier.size(48.dp).shapedTouchTarget(retryPress, onClick = onPlaybackRetry)) {
                    Icon(
                        painterResource(R.drawable.ic_refresh),
                        contentDescription = stringResource(R.string.video_failed),
                        tint = Color.White,
                        modifier = Modifier.matchParentSize().shapedPressFeedback(retryPress, CircleShape),
                    )
                }
            }
            loadFailed -> MediaViewerLoadFailed(onRetry = onLoadRetry, contentColor = Color.White)
            activeTransfer != null ->
                TileTransferControl(
                    transfer = activeTransfer,
                    onRetry = onLoadRetry,
                    showCaption = true,
                )
            else -> CircularProgressIndicator(color = Color.White, strokeWidth = 2.dp)
        }
    }
}

@VisibleForTesting
internal fun shouldLoadVideoViewerFile(
    isCurrent: Boolean,
    localFile: java.io.File?,
    playbackInvalidated: Boolean,
): Boolean = isCurrent && localFile == null && !playbackInvalidated

@VisibleForTesting
@Suppress("TooGenericExceptionCaught", "SwallowedException", "LongParameterList")
internal fun retryVideoPlaybackInViewer(
    controller: ConversationController,
    scope: kotlinx.coroutines.CoroutineScope,
    playbackRecoveryJob: androidx.compose.runtime.MutableState<Job?>,
    context: android.content.Context,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
    onStateChange: (cacheInvalidating: Boolean, playbackInvalidated: Boolean, recovered: java.io.File?) -> Unit,
    recover: suspend () -> java.io.File? = {
        recoverVideoViewerFileAfterPlaybackFailure(
            context = context,
            controller = controller,
            messageIdHex = messageIdHex,
            attachmentIndex = attachmentIndex,
            reference = reference,
            mine = mine,
        )
    },
) {
    controller.retryAttachmentTransfer(
        messageIdHex,
        attachmentIndex,
        onAccepted = {
            onStateChange(true, true, null)
            playbackRecoveryJob.value =
                scope.launch {
                    var recovered: java.io.File? = null
                    try {
                        recovered = recover()
                    } finally {
                        onStateChange(false, recovered == null, recovered)
                    }
                }
        },
        onFailure = { onStateChange(false, true, null) },
    )
}

@Suppress("TooGenericExceptionCaught", "SwallowedException", "LongParameterList")
private suspend fun recoverVideoViewerFileAfterPlaybackFailure(
    context: android.content.Context,
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
): java.io.File? =
    try {
        rematerializeVideoAttachmentAfterPlaybackFailure(
            context = context,
            controller = controller,
            messageIdHex = messageIdHex,
            attachmentIndex = attachmentIndex,
            reference = reference,
            mine = mine,
        )
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Throwable) {
        currentCoroutineContext().ensureActive()
        null
    }
