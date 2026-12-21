@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.key
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.VoicePlaybackController
import dev.ipf.whitenoise.android.audio.VoicePlaybackController.PlaybackStartResult
import dev.ipf.whitenoise.android.audio.VoicePlaybackSource
import dev.ipf.whitenoise.android.media.AttachmentCachePublication
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.EphemeralPlaybackSlot
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.KeyedMutexPool
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.automaticAttachmentDownloadSuppressed
import dev.ipf.whitenoise.android.state.downloadAttachmentSource
import dev.ipf.whitenoise.android.state.evictCachedAttachment
import dev.ipf.whitenoise.android.state.readerDownloadParkedForStorage
import dev.ipf.whitenoise.android.state.recordReaderParkedDownload
import dev.ipf.whitenoise.android.state.retryAttachmentTransfer
import dev.ipf.whitenoise.android.state.voicePlaybackSource
import dev.ipf.whitenoise.android.ui.common.rememberGroupTitleCopy
import dev.ipf.whitenoise.android.ui.common.shapedPressFeedback
import dev.ipf.whitenoise.android.ui.common.shapedTouchTarget
import dev.ipf.whitenoise.android.ui.conversation.composer.VoiceSendingIndicator
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMediaTileShape
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMessageMetrics
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private val voiceMaterializations = SingleFlight<VoiceMaterializationFlightKey, EphemeralMaterializationResult>()

/** Serializes stable cache publication across owner-scoped presentation flights. */
private val voiceMaterializationPathLocks = KeyedMutexPool()

/** Keeps in-flight source work isolated to the controller that authorized it. */
private class VoiceMaterializationFlightKey(
    private val filePath: String,
    private val presentationOwner: Any?,
) {
    override fun equals(other: Any?): Boolean =
        other is VoiceMaterializationFlightKey &&
            filePath == other.filePath &&
            presentationOwner == other.presentationOwner

    override fun hashCode(): Int = 31 * filePath.hashCode() + presentationOwner.hashCode()
}

/**
 * Reuse downloaded voice bytes in a stable per-message MediaPlayer file so
 * subsequent plays are instant. Own outgoing sends short-circuit through
 * the still-retained source bytes from the pending-attachments list while
 * the Blossom upload is in flight.
 */
@Suppress("LongParameterList")
internal suspend fun materializeVoiceAttachment(
    context: android.content.Context,
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
    priority: AttachmentDownloadPriority = AttachmentDownloadPriority.Interactive,
    materializationOwner: Any =
        voicePresentationOwnerKey(
            controller = controller,
            appState = controller.appState,
            accountRef = controller.boundAccountRef,
            runtimeGeneration = controller.appState.runtimeGeneration,
        ),
    allowWhileBackgrounded: Boolean = false,
): java.io.File =
    materializeVoiceAttachmentSource(
        context = context,
        messageIdHex = messageIdHex,
        attachmentIndex = attachmentIndex,
        reference = reference,
        materializationOwner = materializationOwner,
        allowWhileBackgrounded = allowWhileBackgrounded,
        resolveSource = {
            val retained =
                if (mine) {
                    controller.pendingAttachmentsList(messageIdHex).getOrNull(attachmentIndex)?.inMemoryBytes
                } else {
                    null
                }
            retained?.let(AttachmentPlaintext::Bytes)
                ?: controller.downloadAttachmentSource(messageIdHex, attachmentIndex, reference, priority)
        },
    )

/**
 * Publishes one closeable voice source into a randomized ephemeral playback file behind a slot-wide recheck.
 * Replacement owners reuse a live file, but resolve independently after a preceding owner fails.
 */
@VisibleForTesting
@Suppress("LongParameterList")
internal suspend fun materializeVoiceAttachmentSource(
    context: android.content.Context,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    materializationOwner: Any? = null,
    allowWhileBackgrounded: Boolean = false,
    expectedBackgroundGeneration: Long = EphemeralPlaybackStore.currentBackgroundGeneration(),
    resolveSource: suspend () -> AttachmentPlaintext,
): java.io.File {
    val slot = voiceEphemeralSlot(context, messageIdHex, attachmentIndex, reference)
    val attachmentKey = AttachmentCachePublication.attachmentKey(messageIdHex, attachmentIndex, reference.sourceEpoch)
    val flightKey = VoiceMaterializationFlightKey(slot.coordinationKey, materializationOwner)
    return withVoiceSlotWaiter(slot) { hasOtherWaiters ->
        val onAbandoned: (EphemeralMaterializationResult) -> Unit = { result ->
            if (!hasOtherWaiters()) retireAbandonedEphemeralMaterialization(result)
        }
        voiceMaterializations
            .run(flightKey, onAbandoned) {
                voiceMaterializationPathLocks.withLock(slot.coordinationKey) {
                    val existing = withContext(Dispatchers.IO) { EphemeralPlaybackStore.lookup(slot) }
                    if (existing != null) {
                        EphemeralMaterializationResult(existing, newlyPublished = false)
                    } else {
                        val published =
                            publishEphemeralPlaybackSource(
                                slot,
                                attachmentKey,
                                reference.ciphertextSha256,
                                "audio/*",
                                expectedBackgroundGeneration,
                                allowWhileBackgrounded,
                                resolveSource,
                            )
                        EphemeralMaterializationResult(published, newlyPublished = true)
                    }
                }
            }.file
    }
}

internal fun cachedVoiceAttachmentFile(
    context: android.content.Context,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
): java.io.File? = EphemeralPlaybackStore.lookup(voiceEphemeralSlot(context, messageIdHex, attachmentIndex, reference))

@Composable
internal fun rememberCachedVoiceAttachmentFileState(
    context: Context,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
): VoiceCachedFileState {
    val file =
        remember(messageIdHex, attachmentIndex, reference.sourceEpoch, reference.mediaType) {
            mutableStateOf<java.io.File?>(null)
        }
    val resolved =
        remember(messageIdHex, attachmentIndex, reference.sourceEpoch, reference.mediaType) {
            mutableStateOf(false)
        }
    LaunchedEffect(messageIdHex, attachmentIndex, reference.sourceEpoch, reference.mediaType) {
        val loaded =
            withContext(Dispatchers.IO) {
                cachedVoiceAttachmentFile(context, messageIdHex, attachmentIndex, reference)
            }
        if (file.value == null) file.value = loaded
        resolved.value = true
    }
    RetireEphemeralPlaybackFileOnDispose(file)
    return VoiceCachedFileState(file, resolved)
}

internal fun shouldStartVoiceAttachmentDownload(
    mine: Boolean,
    audioAutoDownload: Boolean,
    automaticDownloadsPaused: Boolean = false,
    hasCachedAttachment: Boolean,
    hasCachedFile: Boolean,
    hasRetainedPlaintext: Boolean = false,
): Boolean =
    shouldMaterializeAttachmentAutomatically(
        mine = mine,
        mediaAutoDownloadAllowed = audioAutoDownload,
        automaticDownloadsPaused = automaticDownloadsPaused,
        hasCachedAttachment = hasCachedAttachment,
        hasMaterializedFile = hasCachedFile,
        hasRetainedPlaintext = hasRetainedPlaintext,
    )

internal fun shouldInvalidateVoiceAttachmentCache(playbackResult: PlaybackStartResult): Boolean =
    playbackResult == VoicePlaybackController.PlaybackStartResult.PrepareFailed ||
        playbackResult == VoicePlaybackController.PlaybackStartResult.StartFailed

internal suspend fun clearVoiceAttachmentCacheAfterPlaybackFailure(
    context: android.content.Context,
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
) {
    val attachmentKey =
        AttachmentCachePublication.attachmentKey(
            messageIdHex = messageIdHex,
            attachmentIndex = attachmentIndex,
            sourceEpoch = reference.sourceEpoch,
        )
    val slot = voiceEphemeralSlot(context, messageIdHex, attachmentIndex, reference)
    val cacheFile =
        EphemeralPlaybackStore.detachForInvalidation(slot)
            ?: EphemeralPlaybackStore.allocateFile(context.cacheDir, MediaCacheDirs.VOICE)
    withContext(NonCancellable) {
        AttachmentCachePublication.invalidateAttachmentCache(
            attachmentKey = attachmentKey,
            finalFile = cacheFile,
            evictPlaintext = { controller.evictCachedAttachment(messageIdHex, attachmentIndex) },
        )
    }
}

/** In-memory ephemeral slot for one voice attachment; never serialized into a filename. */
private fun voiceEphemeralSlot(
    context: android.content.Context,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
): EphemeralPlaybackSlot =
    EphemeralPlaybackSlot(
        cacheRoot = context.cacheDir,
        directoryName = MediaCacheDirs.VOICE,
        messageIdHex = messageIdHex,
        attachmentIndex = attachmentIndex,
        sourceEpoch = reference.sourceEpoch,
        ciphertextSha256 = reference.ciphertextSha256,
    )

