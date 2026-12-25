@file:Suppress("TooManyFunctions")

package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.media.AttachmentBodyRetiredException
import dev.ipf.whitenoise.android.media.AttachmentCachePublication
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.AttachmentPlaintextCache
import dev.ipf.whitenoise.android.media.EphemeralPlaybackSlot
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.PlaybackAttachmentOwner
import dev.ipf.whitenoise.android.media.holdCacheFileInUse
import dev.ipf.whitenoise.android.media.releaseCacheFileInUse
import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.automaticAttachmentHoldForMessage
import dev.ipf.whitenoise.android.state.downloadAttachmentSource
import dev.ipf.whitenoise.android.state.evictCachedAttachment
import dev.ipf.whitenoise.android.state.hasHostCachedAttachmentAfterHydration
import dev.ipf.whitenoise.android.state.retainedAttachmentVerification
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

private val videoMaterializations = SingleFlight<String, EphemeralMaterializationResult>()

/**
 * Cryptographic identity shared by viewer state that must survive metadata-only
 * source-epoch upgrades but reset before different bytes can reuse it.
 */
internal data class VideoAttachmentContentKey(
    val messageIdHex: String,
    val attachmentIndex: Int,
    val mediaType: String,
    val plaintextSha256: String,
    val ciphertextSha256: String,
    val nonceHex: String,
    val version: EncryptedMediaVersionFfi,
)

/** Builds the source-epoch-independent identity for one encrypted video attachment. */
internal fun videoAttachmentContentKey(
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
): VideoAttachmentContentKey =
    VideoAttachmentContentKey(
        messageIdHex = messageIdHex,
        attachmentIndex = attachmentIndex,
        mediaType = reference.mediaType,
        plaintextSha256 = reference.plaintextSha256,
        ciphertextSha256 = reference.ciphertextSha256,
        nonceHex = reference.nonceHex,
        version = reference.version,
    )

/** Exact materialized-content identity that owns one Media3 player instance. */
internal data class VideoViewerPlayerKey(
    val contentKey: VideoAttachmentContentKey,
    val filePath: String,
)

/** Keeps a player through metadata-only source-epoch upgrades and re-keys for a different file. */
internal fun videoViewerPlayerKey(
    file: File,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
): VideoViewerPlayerKey =
    VideoViewerPlayerKey(
        contentKey = videoAttachmentContentKey(messageIdHex, attachmentIndex, reference),
        filePath = file.absolutePath,
    )

/** Injectable owner-chain seam for deterministic device coverage of pending materialization. */
internal typealias VideoViewerFileResolver =
    suspend (
        context: Context,
        controller: ConversationController,
        messageIdHex: String,
        attachmentIndex: Int,
        reference: MediaAttachmentReferenceFfi,
        mine: Boolean,
        priority: AttachmentDownloadPriority,
    ) -> File

/** Resolves a viewer's video through the production controller-owned materialization path. */
@Suppress("LongParameterList")
internal suspend fun resolveVideoViewerFile(
    context: Context,
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
    priority: AttachmentDownloadPriority,
): File = materializeVideoAttachment(context, controller, messageIdHex, attachmentIndex, reference, mine, priority)

/**
 * Publishes supplied video bytes through the test seam into an ephemeral randomized `video_attachments` file.
 */
@VisibleForTesting
@Suppress("MissingUseCall") // materializeVideoAttachmentSource closes the returned AttachmentPlaintext.
internal suspend fun materializeVideoAttachment(
    context: android.content.Context,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    resolveBytes: suspend () -> ByteArray,
): java.io.File =
    materializeVideoAttachmentSource(
        context = context,
        messageIdHex = messageIdHex,
        attachmentIndex = attachmentIndex,
        reference = reference,
        resolveSource = { AttachmentPlaintext.Bytes(resolveBytes()) },
    )

/**
 * Explicit exports can stream a verified native lease directly, including opaque files that must never
 * enter the playback cache. Local uploads and existing playback copies stay under their usual file hold.
 */
@Suppress("MissingUseCall") // withVerifiedVideoExport closes the acquired lease with useClosingOffMain.
internal suspend fun <T> withMaterializedVideoFile(
    context: android.content.Context,
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
    use: suspend (VideoExport) -> T,
): T {
    val messageFence = AttachmentCachePublication.captureMessageFence()
    val isCurrent: (String?) -> Boolean = { sha ->
        AttachmentCachePublication.isMessageFenceCurrent(messageFence, messageIdHex, sha)
    }
    // Authorship alone also covers other linked devices. Only Android's own pending and upload
    // caches can supply bytes that predate a native verdict.
    val localUpload =
        mine &&
            (
                controller.pendingAttachmentsList(messageIdHex).getOrNull(attachmentIndex) != null ||
                    controller.hasHostCachedAttachmentAfterHydration(messageIdHex, attachmentIndex)
            )
    if (localUpload) {
        val resolvedReference =
            authoritativeVisualMediaReference(reference, mine) {
                controller.authoritativeAttachmentReference(messageIdHex, attachmentIndex, reference)
            }
        val cached =
            withContext(Dispatchers.IO) {
                controller.cachedOwnedVideoFile(context, messageIdHex, attachmentIndex, resolvedReference)
            }
        return withLocalUploadVideoExport(
            context = context,
            cachedPlaybackFile = cached,
            reference = resolvedReference,
            lookup = { controller.retainedAttachmentVerification(messageIdHex, attachmentIndex) },
            acquireSource = {
                val retained =
                    controller.pendingAttachmentsList(messageIdHex).getOrNull(attachmentIndex)?.inMemoryBytes
                retained?.let(AttachmentPlaintext::Bytes)
                    ?: controller.downloadAttachmentSource(
                        messageIdHex,
                        attachmentIndex,
                        resolvedReference,
                        AttachmentDownloadPriority.Interactive,
                    )
            },
            isMessageCurrent = { isCurrent(resolvedReference.ciphertextSha256) },
            use = use,
        )
    }
    val cached =
        withContext(Dispatchers.IO) {
            controller.cachedOwnedVideoFile(context, messageIdHex, attachmentIndex, reference)
        }
    return cached.withVerifiedVideoExport(
        lookup = { controller.retainedAttachmentVerification(messageIdHex, attachmentIndex) },
        canAcquire = {
            controller.automaticAttachmentHoldForMessage(messageIdHex, includeTrustedSenderPolicy = false) == null
        },
        acquire = { attachmentSource(controller, messageIdHex, attachmentIndex, reference, mine) },
        isMessageCurrent = { isCurrent(reference.ciphertextSha256) },
        use = use,
    )
}

/**
 * Runs [use] on the file [materialize] returns while the cache holds it. A file evicted before the hold took it is
 * materialized again, under the hold that already covers its stable path.
 */
internal suspend fun <T> withHeldMaterializedFile(
    materialize: suspend () -> java.io.File,
    use: suspend (java.io.File) -> T,
): T {
    var file = materialize()
    holdCacheFileInUse(file)
    try {
        if (!withContext(Dispatchers.IO) { AttachmentPlaintextCache.isHeldFilePresent(file) }) {
            val again = materialize()
            // The path is stable today, and should it ever move, the hold moves with it before the old one ends.
            if (again != file) {
                holdCacheFileInUse(again)
                releaseCacheFileInUse(file)
                file = again
                if (!withContext(Dispatchers.IO) { AttachmentPlaintextCache.isHeldFilePresent(file) }) {
                    throw java.io.IOException("materialized video was evicted before it could be held")
                }
            } else {
                file = again
            }
        }
        return use(file)
    } finally {
        releaseCacheFileInUse(file)
    }
}

/**
 * Holds [file] in the attachment cache while the calling composition is started and [active], and retires any
 * ephemeral playback copy on disposal, `ON_STOP`, or when [active] becomes false (such as playback completion or
 * switching away from a pager page). Invokes [onRetiredOnResume] on the next `ON_START` if an ephemeral copy was
 * retired on `ON_STOP` — even when another owner (such as the originating timeline row) already removed the entry from
 * [EphemeralPlaybackStore]'s live index.
 */
@Suppress("FunctionNaming")
@Composable
internal fun HoldCacheFileWhileComposed(
    file: java.io.File,
    active: Boolean = true,
    onRetiredOnResume: (() -> Unit)? = null,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latestOnRetired by rememberUpdatedState(onRetiredOnResume)
    val latestActive by rememberUpdatedState(active)
    val holder = remember(file, lifecycle) { EphemeralViewerFileHolder(file) }
    DisposableEffect(holder, active) {
        if (active && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            holder.acquireOrSignalReload { latestOnRetired?.invoke() }
        } else if (!active) {
            holder.releaseAndRetire()
        }
        onDispose {}
    }
    DisposableEffect(holder, lifecycle) {
        if (latestActive && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            holder.acquireOrSignalReload { latestOnRetired?.invoke() }
        }
        val observer =
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_STOP -> holder.onStop(wasActive = latestActive)
                    Lifecycle.Event.ON_START -> {
                        if (holder.consumeRetiredOnStop()) {
                            latestOnRetired?.invoke()
                        } else if (latestActive) {
                            holder.acquireOrSignalReload { latestOnRetired?.invoke() }
                        }
                    }
                    else -> Unit
                }
            }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            holder.releaseAndRetire()
        }
    }
}

/** Resolves retained or downloaded video plaintext into the stable playback cache. */
@Suppress("LongParameterList", "MissingUseCall") // materializeVideoAttachmentSource closes the returned lease.
internal suspend fun materializeVideoAttachment(
    context: android.content.Context,
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
    priority: AttachmentDownloadPriority = AttachmentDownloadPriority.Interactive,
    senderPubkeyHex: String? = null,
    expectedBackgroundGeneration: Long = EphemeralPlaybackStore.currentBackgroundGeneration(),
): java.io.File =
    controller.loadPlaybackAttachment(messageIdHex, attachmentIndex, reference.ciphertextSha256) { owner, token ->
        val resolvedReference =
            authoritativeVisualMediaReference(reference, mine) {
                controller.authoritativeAttachmentReference(messageIdHex, attachmentIndex, reference)
            }
        materializeVideoAttachmentSource(
            context = context,
            messageIdHex = messageIdHex,
            attachmentIndex = attachmentIndex,
            reference = resolvedReference,
            expectedBackgroundGeneration = expectedBackgroundGeneration,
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
                    ?: controller.downloadAttachmentSource(
                        messageIdHex,
                        attachmentIndex,
                        resolvedReference,
                        priority,
                        senderPubkeyHex = senderPubkeyHex,
                    )
            },
        )
    }

/** Publishes a closeable video source into a randomized ephemeral file and reuses a live in-session file. */
@VisibleForTesting
@Suppress("LongParameterList")
internal suspend fun materializeVideoAttachmentSource(
    context: android.content.Context,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    expectedBackgroundGeneration: Long = EphemeralPlaybackStore.currentBackgroundGeneration(),
    owner: PlaybackAttachmentOwner? = null,
    bodyToken: AttachmentBodyFence.Token? = owner?.let { AttachmentBodyFence.capture(it.account) },
    resolveSource: suspend () -> AttachmentPlaintext,
): java.io.File {
    if (owner != null && !AttachmentBodyFence.isCurrentFor(bodyToken, owner.account)) {
        throw AttachmentBodyRetiredException("Attachment cleanup is in progress")
    }
    val slot =
        videoEphemeralSlot(context, messageIdHex, attachmentIndex, reference)
            .copy(owner = owner, bodyToken = bodyToken)
    val attachmentKey = AttachmentCachePublication.attachmentKey(messageIdHex, attachmentIndex, reference.sourceEpoch)
    return videoMaterializations
        .run(
            key = slot.coordinationKey,
            onAbandoned = ::retireAbandonedEphemeralMaterialization,
        ) {
            val existing = withContext(Dispatchers.IO) { EphemeralPlaybackStore.lookup(slot) }
            if (existing != null) {
                EphemeralMaterializationResult(existing, newlyPublished = false)
            } else {
                val published =
                    publishEphemeralPlaybackSource(
                        slot = slot,
                        attachmentKey = attachmentKey,
                        ciphertextSha256 = reference.ciphertextSha256,
                        previewMediaType = "video/*",
                        expectedBackgroundGeneration = expectedBackgroundGeneration,
                        loadSource = resolveSource,
                    )
                EphemeralMaterializationResult(published, newlyPublished = true)
            }
        }.file
}

@VisibleForTesting
internal suspend fun invalidateVideoAttachmentCacheAfterPlaybackFailure(
    attachmentKey: String,
    file: java.io.File,
    evictPlaintext: suspend () -> Unit,
) {
    withContext(NonCancellable) {
        AttachmentCachePublication.invalidateAttachmentCache(
            attachmentKey = attachmentKey,
            finalFile = file,
            evictPlaintext = evictPlaintext,
        )
    }
}

/** Detaches and invalidates a failed video playback copy and evicts its cached plaintext. */
internal suspend fun clearVideoAttachmentCacheAfterPlaybackFailure(
    context: android.content.Context,
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
) {
    val resolvedReference =
        authoritativeVisualMediaReference(reference, mine) {
            controller.authoritativeAttachmentReference(messageIdHex, attachmentIndex, reference)
        }
    val attachmentKey =
        AttachmentCachePublication.attachmentKey(
            messageIdHex = messageIdHex,
            attachmentIndex = attachmentIndex,
            sourceEpoch = resolvedReference.sourceEpoch,
        )
    val slot = videoEphemeralSlot(context, messageIdHex, attachmentIndex, resolvedReference)
    val account = controller.boundAccountRef
    val detached =
        (
            if (account != null) {
                EphemeralPlaybackStore.detachOwnedForInvalidation(slot, account, controller.group.groupIdHex)
            } else {
                EphemeralPlaybackStore.detachForInvalidation(slot)
            }
        ) ?: EphemeralPlaybackStore.allocateFile(context.cacheDir, MediaCacheDirs.VIDEO)
    invalidateVideoAttachmentCacheAfterPlaybackFailure(
        attachmentKey = attachmentKey,
        file = detached,
    ) {
        controller.evictCachedAttachment(messageIdHex, attachmentIndex)
    }
}

/** Invalidates a failed video playback copy and rematerializes a fresh ephemeral copy. */
internal suspend fun rematerializeVideoAttachmentAfterPlaybackFailure(
    context: android.content.Context,
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
): java.io.File {
    val bgGen = EphemeralPlaybackStore.currentBackgroundGeneration()
    clearVideoAttachmentCacheAfterPlaybackFailure(context, controller, messageIdHex, attachmentIndex, reference, mine)
    return materializeVideoAttachment(
        context = context,
        controller = controller,
        messageIdHex = messageIdHex,
        attachmentIndex = attachmentIndex,
        reference = reference,
        mine = mine,
        expectedBackgroundGeneration = bgGen,
    )
}

/** Returns the live ephemeral video file for this attachment slot, or null if not materialized. */
@VisibleForTesting
internal fun cachedVideoAttachmentFile(
    context: android.content.Context,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
): java.io.File? = EphemeralPlaybackStore.lookup(videoEphemeralSlot(context, messageIdHex, attachmentIndex, reference))

/** Resolves a cached video copy only within its account and chat. */
internal fun cachedVideoAttachmentFile(
    context: android.content.Context,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    account: String,
    group: String,
): java.io.File? =
    EphemeralPlaybackStore.lookupOwned(
        videoEphemeralSlot(context, messageIdHex, attachmentIndex, reference),
        account,
        group,
    )

/** Resolves a cached video copy scoped to [controller]'s active account and conversation. */
@Composable
internal fun rememberControllerCachedVideoFile(
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    videoFileResolver: VideoViewerFileResolver = ::resolveVideoViewerFile,
): VideoCacheAvailability =
    rememberCachedVideoAttachmentFileState(
        context = androidx.compose.ui.platform.LocalContext.current,
        messageIdHex = messageIdHex,
        attachmentIndex = attachmentIndex,
        reference = reference,
        probe = rememberOwnedVideoProbe(controller, videoFileResolver = videoFileResolver),
    )

/**
 * Retains validated bytes across metadata-only epoch changes without crossing content identity.
 * Disk validation and cache recency updates run on IO; state publication returns to Main.
 */
@Composable
internal fun rememberCachedVideoAttachmentFileState(
    context: Context,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    probe: VideoAttachmentCacheProbe = ::cachedVideoAttachmentFile,
): VideoCacheAvailability {
    val contentKey = videoAttachmentContentKey(messageIdHex, attachmentIndex, reference)
    val cachedFile =
        remember(contentKey) {
            newVideoAttachmentCacheFileState()
        }
    val resolved = remember(contentKey, reference.sourceEpoch) { mutableStateOf(false) }
    LaunchedEffect(contentKey, reference.sourceEpoch, probe) {
        val expectedFile = cachedFile.value
        val (file, retained) =
            withContext(Dispatchers.IO) {
                val probed = probe(context, messageIdHex, attachmentIndex, reference)
                probed to validatedAttachmentCacheFile(expectedFile)
            }
        // A metadata-only epoch change can retain validated bytes for the same content key, but an IO probe
        // must not overwrite a file the resolver published while it was suspended.
        publishVideoAttachmentCacheProbe(cachedFile, expectedFile, file ?: retained)
        resolved.value = true
    }
    RetireEphemeralPlaybackFileOnDispose(cachedFile)
    return remember(cachedFile, resolved) { VideoCacheAvailability(cachedFile, resolved) }
}

/** Keeps a resolver's newly materialized file observable even when it reuses the same cache path. */
internal fun newVideoAttachmentCacheFileState(): MutableState<File?> = mutableStateOf(null, referentialEqualityPolicy())

/** Publishes a disk probe only while no resolver has replaced the state it observed. */
internal fun publishVideoAttachmentCacheProbe(
    cachedFile: MutableState<java.io.File?>,
    expectedFile: java.io.File?,
    probedFile: java.io.File?,
) {
    if (cachedFile.value === expectedFile) cachedFile.value = probedFile
}

/**
 * Whether a video tile materializes its file on its own. A video this device is still sending from its staged
 * file never does: it has no bytes in memory and nothing published, so a fetch could only fail and replace the
 * upload ring with a failed transfer.
 */
@VisibleForTesting
internal fun shouldStartVideoAttachmentDownload(
    mine: Boolean,
    videoAutoDownload: Boolean,
    automaticDownloadsPaused: Boolean = false,
    hasCachedAttachment: Boolean,
    hasCachedFile: Boolean,
    hasRetainedPlaintext: Boolean = false,
    sendingFromStagedFile: Boolean = false,
): Boolean =
    !sendingFromStagedFile &&
        shouldMaterializeAttachmentAutomatically(
            mine = mine,
            mediaAutoDownloadAllowed = videoAutoDownload,
            automaticDownloadsPaused = automaticDownloadsPaused,
            hasCachedAttachment = hasCachedAttachment,
            hasMaterializedFile = hasCachedFile,
            hasRetainedPlaintext = hasRetainedPlaintext,
        )

/**
 * Whether [attachmentIndex] of the pending message [messageIdHex] is this device's own attachment, still being sent
 * from its staged file. Only documents, audio and videos are ever staged. Once MDK confirms the message it carries its
 * published id, which has no pending attachments.
 */
internal fun ConversationController.isSendingFromStagedFile(
    messageIdHex: String,
    attachmentIndex: Int,
    mine: Boolean,
): Boolean = mine && pendingAttachmentsList(messageIdHex).getOrNull(attachmentIndex)?.isFileBacked == true

/** In-memory ephemeral slot for one video attachment; never serialized into a filename. */
private fun videoEphemeralSlot(
    context: android.content.Context,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
): EphemeralPlaybackSlot =
    EphemeralPlaybackSlot(
        cacheRoot = context.cacheDir,
        directoryName = MediaCacheDirs.VIDEO,
        messageIdHex = messageIdHex,
        attachmentIndex = attachmentIndex,
        sourceEpoch = reference.sourceEpoch,
        ciphertextSha256 = reference.ciphertextSha256,
    )
