package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.media.EphemeralPlaybackBackgroundFencedException
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority
import dev.ipf.whitenoise.android.state.ConversationController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.withLock
import java.io.File

/** Cancels an in-flight playback recovery job on composition disposal or lifecycle `ON_STOP`. */
@Composable
internal fun cancelJobOnStopOrDisposeEffect(jobState: MutableState<Job?>) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(jobState, lifecycle) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) jobState.value?.cancel()
            }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            jobState.value?.cancel()
        }
    }
}

/**
 * True when a video whose ephemeral playback copy was retired still has local encrypted or retained bytes on the
 * device, so a Play tap can reopen the viewer in one tap rather than falling back to a remote download interaction.
 */
internal suspend fun hasLocalVideoForReopen(
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    retainedPlaintextOnEntry: Boolean,
): Boolean =
    retainedPlaintextOnEntry ||
        controller.hasCachedAttachmentAfterHydration(messageIdHex, attachmentIndex)

/**
 * Routes a Play tap after off-main revalidation: opens immediately when the playback copy is valid OR when the
 * underlying attachment is still locally available (for one-tap rematerialization in the viewer), and reserves the
 * download-only interaction for genuinely remote or evicted media.
 */
@Suppress("LongParameterList")
internal suspend fun reopenOrDownloadVideo(
    playableFile: File?,
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    retainedPlaintextOnEntry: Boolean,
    onOpen: (File?) -> Unit,
    onRemoteMissing: () -> Unit,
) {
    if (playableFile != null) {
        onOpen(playableFile)
        return
    }
    if (hasLocalVideoForReopen(controller, messageIdHex, attachmentIndex, retainedPlaintextOnEntry)) {
        onOpen(null)
    } else {
        onRemoteMissing()
    }
}

/**
 * Runs lifecycle-gated, serialized video materialization in the foreground only, retiring any non-SingleFlight result
 * if cancellation lands before adoption.
 */
@Composable
internal fun videoMaterializationEffect(
    binding: VideoTileBinding,
    state: VideoTileState,
    intentState: MutableState<AttachmentMaterializationIntent>,
    cachedPlaintextOnEntry: Boolean,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleStarted = lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.STARTED)
    val fencedByBackground = remember(binding.pillKey, binding.epoch) { mutableStateOf(false) }
    val foregroundRetryToken =
        rememberForegroundRetryAfterBackgroundFence(binding.pillKey, binding.epoch, fencedByBackground)
    val materializationIntent = intentState.value
    LaunchedEffect(
        binding.pillKey,
        binding.epoch,
        materializationIntent,
        cachedPlaintextOnEntry,
        state.reloadToken,
        lifecycleStarted,
        foregroundRetryToken,
    ) {
        val readyToLoad =
            lifecycleStarted &&
                binding.cacheAvailability.file.value == null &&
                materializationIntent.shouldMaterialize
        if (!readyToLoad) return@LaunchedEffect
        runVideoTileMaterialization(context, binding, state, intentState, materializationIntent, fencedByBackground)
    }
}

@Suppress("LongParameterList", "SuspendFunSwallowedCancellation") // Rethrows real cancellation.
private suspend fun runVideoTileMaterialization(
    context: Context,
    binding: VideoTileBinding,
    state: VideoTileState,
    intentState: MutableState<AttachmentMaterializationIntent>,
    materializationIntent: AttachmentMaterializationIntent,
    fencedByBackground: MutableState<Boolean>,
) {
    state.loading = true
    try {
        val f =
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
        if (!currentCoroutineContext().isActive) {
            EphemeralPlaybackStore.retireIfUnadopted(f)
            currentCoroutineContext().ensureActive()
        }
        fencedByBackground.value = false
        binding.cacheAvailability.file.value = f
        state.failed = false
    } catch (cancelled: CancellationException) {
        intentState.value = intentState.value.afterProducerCancellation(cancelled)
    } catch (_: EphemeralPlaybackBackgroundFencedException) {
        fencedByBackground.value = true
    } catch (
        @Suppress("TooGenericExceptionCaught") error: Throwable,
    ) {
        currentCoroutineContext().ensureActive()
        intentState.value =
            intentState.value.afterMaterializationFailure(error) { cause ->
                val tag = if (binding.gridTile) "MediaVideoGridTile" else "MediaVideoBubble"
                val message =
                    if (binding.gridTile) "video_tile_auto_materialize_failed" else "video_auto_materialize_failed"
                Log.w(tag, message)
                state.markFailed(cause)
            }
    }
    state.loading = false
}

/** Increments a retry token on the next `ON_START` whenever a publication was deferred by backgrounding. */
@Composable
private fun rememberForegroundRetryAfterBackgroundFence(
    key1: Any,
    key2: Any,
    fencedByBackground: MutableState<Boolean>,
): Int {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var foregroundRetryToken by remember(key1, key2) { mutableIntStateOf(0) }
    DisposableEffect(lifecycle, key1, key2, fencedByBackground) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_START && fencedByBackground.value) {
                    fencedByBackground.value = false
                    foregroundRetryToken++
                }
            }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    return foregroundRetryToken
}

/** Result of resolving one video viewer page file. */
internal sealed interface VideoViewerFileOutcome {
    /** File materialized and ready for playback. */
    data class Ready(
        val file: File,
    ) : VideoViewerFileOutcome

    /** Deferred because the app entered background; retry automatically on next foreground start. */
    data object BackgroundFenced : VideoViewerFileOutcome

    /** Resolution failed for a non-background reason; surface explicit Retry. */
    data object Failed : VideoViewerFileOutcome
}

/**
 * Resolves a [VideoViewerPage]'s playback file only while started, treating background-fenced publications as an
 * automatic retry on the next `ON_START` rather than a persistent load failure.
 */
@Suppress("LongParameterList")
@Composable
internal fun videoViewerMaterializationEffect(
    contentKey: VideoAttachmentContentKey,
    sourceEpoch: ULong,
    isCurrent: Boolean,
    reloadToken: Int,
    playbackInvalidated: Boolean,
    localFileState: MutableState<File?>,
    videoFileResolver: VideoViewerFileResolver,
    context: Context,
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
    onLoadFailedChanged: (Boolean) -> Unit,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleStarted = lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.STARTED)
    val fencedByBackground = remember(contentKey) { mutableStateOf(false) }
    val foregroundRetryToken = rememberForegroundRetryAfterBackgroundFence(contentKey, Unit, fencedByBackground)
    LaunchedEffect(
        contentKey,
        sourceEpoch,
        isCurrent,
        reloadToken,
        localFileState.value,
        lifecycleStarted,
        foregroundRetryToken,
    ) {
        if (!lifecycleStarted || !shouldLoadVideoViewerFile(isCurrent, localFileState.value, playbackInvalidated)) {
            return@LaunchedEffect
        }
        onLoadFailedChanged(false)
        when (
            val outcome =
                resolveVideoViewerFileOutcome(
                    videoFileResolver,
                    context,
                    controller,
                    messageIdHex,
                    attachmentIndex,
                    reference,
                    mine,
                )
        ) {
            is VideoViewerFileOutcome.Ready -> {
                if (!currentCoroutineContext().isActive) {
                    EphemeralPlaybackStore.retireIfUnadopted(outcome.file)
                    currentCoroutineContext().ensureActive()
                }
                fencedByBackground.value = false
                localFileState.value = outcome.file
            }
            VideoViewerFileOutcome.BackgroundFenced -> fencedByBackground.value = true
            VideoViewerFileOutcome.Failed -> onLoadFailedChanged(true)
        }
    }
}

@Suppress("TooGenericExceptionCaught", "LongParameterList")
private suspend fun resolveVideoViewerFileOutcome(
    videoFileResolver: VideoViewerFileResolver,
    context: Context,
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
): VideoViewerFileOutcome =
    try {
        VideoViewerFileOutcome.Ready(
            videoFileResolver(
                context,
                controller,
                messageIdHex,
                attachmentIndex,
                reference,
                mine,
                AttachmentDownloadPriority.Interactive,
            ),
        )
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: EphemeralPlaybackBackgroundFencedException) {
        VideoViewerFileOutcome.BackgroundFenced
    } catch (
        @Suppress("SwallowedException") _: Throwable,
    ) {
        Log.w("VideoViewerPage", "video_materialize_failed")
        VideoViewerFileOutcome.Failed
    }
