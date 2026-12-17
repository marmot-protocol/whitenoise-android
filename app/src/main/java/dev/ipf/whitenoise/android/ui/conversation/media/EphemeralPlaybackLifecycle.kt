package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import dev.ipf.whitenoise.android.media.AttachmentCachePublication
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.AttachmentPlaintextCache
import dev.ipf.whitenoise.android.media.EphemeralPlaybackSlot
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
import dev.ipf.whitenoise.android.media.holdCacheFileInUse
import dev.ipf.whitenoise.android.media.releaseCacheFileInUse
import dev.ipf.whitenoise.android.media.requirePreview
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * Retires an ephemeral playback [file] when the owning composition disposes or replaces it. Active holds (such as
 * ongoing voice playback, transcription, or video export) keep the file alive until the last hold releases.
 */
@Suppress("FunctionNaming")
@Composable
internal fun RetireEphemeralPlaybackFileOnDispose(file: File?) {
    DisposableEffect(file) {
        onDispose {
            if (file != null) EphemeralPlaybackStore.retireIfTracked(file)
        }
    }
}

/**
 * Publishes one closeable playback source to a freshly allocated CSPRNG filename tracked in [EphemeralPlaybackStore].
 * Any failure, cancellation, or concurrent message purge aborts the pending entry and schedules off-main deletion.
 */
internal suspend fun publishEphemeralPlaybackSource(
    slot: EphemeralPlaybackSlot,
    attachmentKey: String,
    ciphertextSha256: String?,
    previewMediaType: String,
    loadSource: suspend () -> AttachmentPlaintext,
): File {
    val entry = EphemeralPlaybackStore.beginPublication(slot)
    var committed = false
    return try {
        val permit =
            AttachmentCachePublication.capturePermit(attachmentKey, ciphertextSha256)
                ?: throw IOException("stale playback attachment publication")
        withContext(Dispatchers.IO) {
            loadSource().use { source ->
                source.requirePreview(previewMediaType)
                val published =
                    AttachmentCachePublication.publishSourceWithPermit(attachmentKey, entry.file, source, permit) &&
                        EphemeralPlaybackStore.commitPublication(entry)
                if (!published) throw IOException("attachment cache publication aborted")
                committed = true
                source.verification?.let { VerifiedDocument(entry.file, it) } ?: entry.file
            }
        }
    } finally {
        if (!committed) EphemeralPlaybackStore.abortPublication(entry)
    }
}

/**
 * Holds [file] while verifying it on IO, re-materializes locally retained voice clips whose ephemeral playback copy
 * was retired after an earlier stop or background sweep, and invokes [onPlay] under the active hold or [onMissing]
 * when the attachment is no longer on the device.
 */
@Suppress("LongParameterList")
internal suspend fun playOrRevalidateVoiceFile(
    file: File,
    request: VoiceAttachmentMaterializationRequest,
    runtime: VoiceAttachmentPresentationRuntime,
    retainedPlaintextOnEntry: Boolean,
    validate: () -> File?,
    onMissing: () -> Unit,
    onPlay: suspend (File) -> Unit,
) {
    var held = file
    holdCacheFileInUse(held)
    try {
        val present =
            withContext(Dispatchers.IO) {
                if (AttachmentPlaintextCache.isHeldFilePresent(file)) validate() else null
            }
        val playable = present ?: rematerializeLocalVoiceForPlay(request, runtime, retainedPlaintextOnEntry)
        if (playable == null) {
            onMissing()
            return
        }
        if (playable != held) {
            holdCacheFileInUse(playable)
            releaseCacheFileInUse(held)
            held = playable
        }
        onPlay(playable)
    } finally {
        releaseCacheFileInUse(held)
    }
}

/**
 * Re-materializes a voice clip from local retained or encrypted storage when its prior ephemeral playback copy was
 * retired (for example after playback stopped or the app backgrounded), without hitting relays.
 */
internal suspend fun rematerializeLocalVoiceForPlay(
    request: VoiceAttachmentMaterializationRequest,
    runtime: VoiceAttachmentPresentationRuntime,
    retainedPlaintextOnEntry: Boolean,
): File? {
    val local =
        retainedPlaintextOnEntry ||
            request.controller.hasCachedAttachmentAfterHydration(request.messageIdHex, request.attachmentIndex)
    if (!local) return null
    return runCatchingCancellable { runtime.materialize(request) }.getOrNull()
}
