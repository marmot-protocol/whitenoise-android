@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.audio.VoicePlaybackController
import dev.ipf.whitenoise.android.audio.VoicePlaybackController.PlaybackStartResult
import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.media.AttachmentBodyRetiredException
import dev.ipf.whitenoise.android.media.AttachmentCachePublication
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.EphemeralPlaybackSlot
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.PlaybackAttachmentOwner
import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.KeyedMutexPool
import dev.ipf.whitenoise.android.state.downloadAttachmentSource
import dev.ipf.whitenoise.android.state.evictCachedAttachment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

private val voiceMaterializations = SingleFlight<VoiceMaterializationFlightKey, EphemeralMaterializationResult>()

/** Serializes stable cache publication across owner-scoped presentation flights. */
private val voiceMaterializationPathLocks = KeyedMutexPool()

/** Keeps in-flight source work isolated to the controller that authorized it. */
private class VoiceMaterializationFlightKey(
    private val filePath: String,
    private val presentationOwner: Any?,
) {
    /** Compares both the coordination path and owning presentation identity. */
    override fun equals(other: Any?): Boolean =
        other is VoiceMaterializationFlightKey &&
            filePath == other.filePath &&
            presentationOwner == other.presentationOwner

    /** Hashes the coordination path and presentation owner together. */
    override fun hashCode(): Int = 31 * filePath.hashCode() + presentationOwner.hashCode()
}

/**
 * Reuse downloaded voice bytes in a stable per-message MediaPlayer file so
 * subsequent plays are instant. Own outgoing sends short-circuit through
 * the still-retained source bytes from the pending-attachments list while
 * the Blossom upload is in flight.
 */
@Suppress("LongParameterList", "MissingUseCall") // materializeVoiceAttachmentSource closes the returned lease.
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
): java.io.File {
    val backgroundGeneration = EphemeralPlaybackStore.currentBackgroundGeneration()
    val ciphertextSha256 = reference.ciphertextSha256
    return controller.loadPlaybackAttachment(messageIdHex, attachmentIndex, ciphertextSha256) { owner, token ->
        materializeVoiceAttachmentSource(
            context = context,
            messageIdHex = messageIdHex,
            attachmentIndex = attachmentIndex,
            reference = reference,
            materializationOwner = materializationOwner,
            allowWhileBackgrounded = allowWhileBackgrounded,
            expectedBackgroundGeneration = backgroundGeneration,
            owner = owner,
            bodyToken = token,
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
    }
}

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
    owner: PlaybackAttachmentOwner? = null,
    bodyToken: AttachmentBodyFence.Token? = owner?.let { AttachmentBodyFence.capture(it.account) },
    resolveSource: suspend () -> AttachmentPlaintext,
): java.io.File {
    if (owner != null && !AttachmentBodyFence.isCurrentFor(bodyToken, owner.account)) {
        throw AttachmentBodyRetiredException("Attachment cleanup is in progress")
    }
    val slot =
        voiceEphemeralSlot(context, messageIdHex, attachmentIndex, reference)
            .copy(owner = owner, bodyToken = bodyToken)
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

/** Resolves an ephemeral voice playback file for the given attachment reference. */
internal fun cachedVoiceAttachmentFile(
    context: android.content.Context,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
): java.io.File? = EphemeralPlaybackStore.lookup(voiceEphemeralSlot(context, messageIdHex, attachmentIndex, reference))

/** Resolves a cached voice copy only within its account and chat. */
internal fun cachedVoiceAttachmentFile(
    context: android.content.Context,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    account: String,
    group: String,
): java.io.File? =
    EphemeralPlaybackStore.lookupOwned(
        voiceEphemeralSlot(context, messageIdHex, attachmentIndex, reference),
        account,
        group,
    )

/** Probes the voice playback cache off Main and retires the ephemeral copy on disposal. */
@Suppress("LongParameterList")
@Composable
internal fun rememberCachedVoiceAttachmentFileState(
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    controller: ConversationController? = null,
    context: Context = androidx.compose.ui.platform.LocalContext.current,
): VoiceCachedFileState {
    val account = controller?.boundAccountRef
    val group = controller?.group?.groupIdHex
    val file =
        remember(messageIdHex, attachmentIndex, reference.sourceEpoch, reference.mediaType) {
            mutableStateOf<java.io.File?>(null)
        }
    val resolved =
        remember(messageIdHex, attachmentIndex, reference.sourceEpoch, reference.mediaType) {
            mutableStateOf(false)
        }
    LaunchedEffect(messageIdHex, attachmentIndex, reference.sourceEpoch, reference.mediaType, account, group) {
        val loaded =
            withContext(Dispatchers.IO) {
                if (account != null && group != null) {
                    cachedVoiceAttachmentFile(context, messageIdHex, attachmentIndex, reference, account, group)
                } else {
                    cachedVoiceAttachmentFile(context, messageIdHex, attachmentIndex, reference)
                }
            }
        if (file.value == null) file.value = loaded
        resolved.value = true
    }
    RetireEphemeralPlaybackFileOnDispose(file)
    return VoiceCachedFileState(file, resolved)
}

/** Reports whether automatic voice download should start for the current availability state. */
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

/** Reports whether a voice playback error requires invalidating the materialized file. */
internal fun shouldInvalidateVoiceAttachmentCache(playbackResult: PlaybackStartResult): Boolean =
    playbackResult == VoicePlaybackController.PlaybackStartResult.PrepareFailed ||
        playbackResult == VoicePlaybackController.PlaybackStartResult.StartFailed

/** Detaches and invalidates a voice attachment's cached playback copy after playback failure. */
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
    val account = controller.boundAccountRef
    val cacheFile =
        (
            if (account != null) {
                EphemeralPlaybackStore.detachOwnedForInvalidation(slot, account, controller.group.groupIdHex)
            } else {
                EphemeralPlaybackStore.detachForInvalidation(slot)
            }
        ) ?: EphemeralPlaybackStore.allocateFile(context.cacheDir, MediaCacheDirs.VOICE)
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
