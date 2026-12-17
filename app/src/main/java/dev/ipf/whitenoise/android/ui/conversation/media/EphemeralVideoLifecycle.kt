package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
import dev.ipf.whitenoise.android.state.ConversationController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.withLock
import java.io.File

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
@Suppress("SuspendFunSwallowedCancellation") // afterProducerCancellation rethrows every real cancellation.
@Composable
internal fun videoMaterializationEffect(
    binding: VideoTileBinding,
    state: VideoTileState,
    intentState: MutableState<AttachmentMaterializationIntent>,
    cachedPlaintextOnEntry: Boolean,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val lifecycleStarted =
        LocalLifecycleOwner.current.lifecycle
            .currentStateAsState()
            .value
            .isAtLeast(Lifecycle.State.STARTED)
    val materializationIntent = intentState.value
    LaunchedEffect(
        binding.pillKey,
        binding.epoch,
        materializationIntent,
        cachedPlaintextOnEntry,
        state.reloadToken,
        lifecycleStarted,
    ) {
        val readyToLoad =
            lifecycleStarted &&
                binding.cacheAvailability.file.value == null &&
                materializationIntent.shouldMaterialize
        if (!readyToLoad) return@LaunchedEffect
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
            binding.cacheAvailability.file.value = f
            state.failed = false
        } catch (cancelled: CancellationException) {
            intentState.value = intentState.value.afterProducerCancellation(cancelled)
        } catch (
            @Suppress("TooGenericExceptionCaught") error: Throwable,
        ) {
            currentCoroutineContext().ensureActive()
            intentState.value =
                intentState.value.afterMaterializationFailure(error) { cause ->
                    val tag = if (binding.gridTile) "MediaVideoGridTile" else "MediaVideoBubble"
                    val message =
                        if (binding.gridTile) "video_tile_auto_materialize_failed" else "video_auto_materialize_failed"
                    android.util.Log.w(tag, message)
                    state.markFailed(cause)
                }
        }
        state.loading = false
    }
}
