@file:Suppress("TooManyFunctions")

package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.MediaReferenceSupport
import dev.ipf.whitenoise.android.media.MediaThumbnail
import dev.ipf.whitenoise.android.media.Thumbhash
import dev.ipf.whitenoise.android.ui.conversation.media.MAX_VISIBLE_GALLERY_FRAMES
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The still images of the newest rows on [records], newest first and at most [maxAttachments]. These are the rows an
 * opened conversation shows first. Animated and video media keep their own decoders, so they are not read here.
 */
internal fun initialPresentationThumbnailTargets(
    records: List<TimelineMessageRecordFfi>,
    maxAttachments: Int = INITIAL_PRESENTATION_THUMBNAIL_LIMIT,
): List<InitialThumbnailTarget> =
    records
        .filter { !it.deleted && it.media.isNotEmpty() }
        .sortedWith(NEWEST_TIMELINE_RECORD_FIRST)
        .asSequence()
        .flatMap { record ->
            visibleStillImages(record).map { (index, reference) ->
                InitialThumbnailTarget(record.messageIdHex, index, reference)
            }
        }.take(maxAttachments.coerceAtLeast(0))
        .toList()

/**
 * The still images [record]'s bubble actually shows: its photos and videos in protocol order, cut to the album's
 * visible frames before animated and video media are dropped, so a hidden album photo never takes a visible one's read.
 */
private fun visibleStillImages(record: TimelineMessageRecordFfi) =
    MessageAttachments
        .accepted(record.media)
        .filter { (_, reference) ->
            MediaReferenceSupport.isImageMedia(reference) || MediaReferenceSupport.isVideoMedia(reference)
        }.sortedBy { it.index }
        .take(MAX_VISIBLE_GALLERY_FRAMES)
        .asSequence()
        .filter { (_, reference) ->
            MediaReferenceSupport.isImageMedia(reference) &&
                MediaPipeline.canSeedStaticThumbnailFromMediaType(reference.mediaType)
        }

/** The single-flight registry key of one attachment frame: `messageId#index`. */
internal fun displayThumbnailWarmKey(
    messageIdHex: String,
    attachmentIndex: Int,
): String = "$messageIdHex#$attachmentIndex"

/**
 * Warms already-persisted L2 display thumbnails for a construction-time photo seed into L1 memory in parallel with
 * the initial authoritative timeline query. Coalesces with [warmInitialDisplayThumbnails] and bubble loads via
 * [ConversationController.displayThumbnailWarms] so retention is checked at most once per attachment.
 */
internal suspend fun ConversationController.warmInitialSeedDisplayThumbnails(account: String) {
    if (!initialTimelineSeedActive || account != appState.activeAccountRef) return
    val sessionEpoch = appState.mediaUploadSessionEpoch()
    val pending = collectPendingSeedThumbnailWarms(account)
    if (pending.isEmpty()) return
    try {
        val published = readSeedThumbnailsVerifiedByMdk(account, sessionEpoch, pending)
        pending.forEach { entry ->
            entry.deferred.complete(published[entry.target.attachmentKey])
        }
    } finally {
        pending.forEach { entry ->
            entry.deferred.complete(null)
            displayThumbnailWarms.remove(entry.key, entry.deferred)
        }
    }
}

/** Reads the persisted thumbnails of [pending] and publishes those MDK still retains, keyed by attachment key. */
private suspend fun ConversationController.readSeedThumbnailsVerifiedByMdk(
    account: String,
    sessionEpoch: Long,
    pending: List<PendingSeedThumbnailWarm>,
): Map<String, MediaThumbnail> {
    val candidates = appState.readStoredWarmThumbnails(pending) { it.target.attachmentKey }
    if (candidates.isEmpty()) return emptyMap()
    return appState.warmPhotoPreviewGroupBatch(
        accountRef = account,
        groupIdHex = group.groupIdHex,
        sessionEpoch = sessionEpoch,
        entries = candidates.map { it.first.target to it.second },
    )
}

/** Claims a single-flight warm for every uncached visible seed photo frame; frames already warming are skipped. */
private fun ConversationController.collectPendingSeedThumbnailWarms(account: String): List<PendingSeedThumbnailWarm> =
    timeline
        .filter { it.isInitialSeed && it.seedVisualMedia.isNotEmpty() }
        .flatMap { claimSeedThumbnailWarms(account, it) }

/** Claims the single-flight warm of each uncached visible frame of one seed row. */
private fun ConversationController.claimSeedThumbnailWarms(
    account: String,
    item: TimelineMessage,
): List<PendingSeedThumbnailWarm> {
    val messageIdHex = item.record.messageIdHex
    val visibleCount = item.seedVisualMedia.size.coerceAtMost(MAX_VISIBLE_GALLERY_FRAMES)
    return (0 until visibleCount).mapNotNull { index ->
        if (thumbnailEntryFor(messageIdHex, index) != null) return@mapNotNull null
        val warmKey = displayThumbnailWarmKey(messageIdHex, index)
        val deferred = CompletableDeferred<MediaThumbnail?>()
        if (!displayThumbnailWarms.putIfAbsent(warmKey, deferred)) return@mapNotNull null
        val cacheKey = mediaCacheKey(account, group.groupIdHex, messageIdHex, index)
        PendingSeedThumbnailWarm(
            key = warmKey,
            target = ChatListPhotoWarmTarget(group.groupIdHex, messageIdHex, index, cacheKey),
            deferred = deferred,
        )
    }
}

/**
 * Reads the persisted display thumbnails of [targets] into the memory cache their bubbles read on their first frame,
 * so an opened conversation shows those images at once instead of a tint, then a thumbhash, then the image.
 *
 * Uses one batched native retention snapshot across all targets, overlaps the encrypted disk reads and thumbhash
 * decodes with that native check, and registers single-flight entries on [ConversationController.displayThumbnailWarms]
 * so concurrently mounted bubbles coalesce onto the same read instead of repeating FFI + disk I/O.
 */
internal suspend fun ConversationController.warmInitialDisplayThumbnails(targets: List<InitialThumbnailTarget>) {
    val account = boundAccountRef?.takeIf { it == appState.activeAccountRef } ?: return
    val pending = claimSeedWarms(targets)
    val uncachedThumbhashes =
        targets.mapNotNull {
            it.reference.thumbhash?.takeIf { th -> th.isNotBlank() && Thumbhash.cachedImageBitmap(th) == null }
        }
    if (pending.isEmpty() && uncachedThumbhashes.isEmpty()) return
    try {
        coroutineScope {
            // Overlap thumbhash decodes off-main so even uncached images paint their perceptual preview on frame 0.
            uncachedThumbhashes.forEach { th ->
                launch(Dispatchers.Default) { Thumbhash.decodeToImageBitmapCached(th) }
            }
            if (pending.isEmpty()) return@coroutineScope
            // Batch all native retention checks into one FFI snapshot call instead of N sequential round-trips.
            val nativeStatesDeferred =
                async(start = CoroutineStart.UNDISPATCHED) {
                    runCatchingCancellable {
                        batchedDisplayAttachmentNativeStates(account, pending)
                    }.getOrDefault(emptyMap())
                }
            // Overlap encrypted disk reads with the batched native check; publish only retained entries.
            pending.forEach { entry ->
                launch(start = CoroutineStart.UNDISPATCHED) {
                    warmSingleDisplayThumbnail(entry, nativeStatesDeferred)
                }
            }
        }
    } finally {
        pending.forEach { entry ->
            entry.deferred.complete(null)
            displayThumbnailWarms.remove(entry.key, entry.deferred)
        }
    }
}

/** Claims a single-flight warm for each uncached, resolvable target that is not already warming. */
private fun ConversationController.claimSeedWarms(targets: List<InitialThumbnailTarget>): List<PendingThumbnailWarm> =
    targets.mapNotNull { target ->
        if (thumbnailEntryFor(target.messageIdHex, target.attachmentIndex) != null) return@mapNotNull null
        val warmKey = displayThumbnailWarmKey(target.messageIdHex, target.attachmentIndex)
        if (displayThumbnailWarms.contains(warmKey)) return@mapNotNull null
        val request =
            displayThumbnailRequest(target.messageIdHex, target.attachmentIndex, target.reference)
                ?: return@mapNotNull null
        val transfer =
            attachmentTransferRequest(target.messageIdHex, target.attachmentIndex)
                ?: return@mapNotNull null
        val deferred = CompletableDeferred<MediaThumbnail?>()
        if (!displayThumbnailWarms.putIfAbsent(warmKey, deferred)) return@mapNotNull null
        PendingThumbnailWarm(
            target = target,
            key = warmKey,
            request = request,
            transfer = transfer.copy(sourceMessageIdHex = nativeAttachmentSourceId(target.messageIdHex)),
            deferred = deferred,
        )
    }

/** Reads one target's persisted thumbnail and publishes it to L1 only when MDK still retains it. */
private suspend fun ConversationController.warmSingleDisplayThumbnail(
    entry: PendingThumbnailWarm,
    nativeStatesDeferred: Deferred<Map<String, AttachmentTransferStateFfi>>,
) {
    var published: MediaThumbnail? = null
    try {
        val candidate =
            withContext(Dispatchers.IO) {
                runCatchingCancellable {
                    appState.displayThumbnails.read(
                        entry.request.source,
                        requestedEdge = 0,
                        token = entry.request.generation,
                    )
                }.getOrNull()
            }
        val nativeState = nativeStatesDeferred.await()[entry.key]
        val retained =
            candidate != null &&
                nativeState != null &&
                !nativeState.removesDisplayThumbnail() &&
                withContext(Dispatchers.IO) {
                    nativeState.keepsDisplayThumbnail {
                        appState.hostHoldsOriginal(entry.request.source.attachmentKey)
                    }
                } &&
                appState.displayThumbnailRequestCurrent(entry.request)
        recordDisplayThumbnailReadOutcome(hit = retained)
        if (retained) {
            val warmed = checkNotNull(candidate)
            cacheThumbnail(
                entry.target.messageIdHex,
                entry.target.attachmentIndex,
                warmed.bitmap,
                warmed.maxEdgePx,
            )
            published = warmed
        } else {
            candidate?.bitmap?.recycle()
        }
    } finally {
        entry.deferred.complete(published)
        displayThumbnailWarms.remove(entry.key, entry.deferred)
    }
}

/** Resolves all targets and fetches their native retention state in a single FFI snapshot call. */
private suspend fun ConversationController.batchedDisplayAttachmentNativeStates(
    account: String,
    pending: List<PendingThumbnailWarm>,
): Map<String, AttachmentTransferStateFfi> {
    val resolved =
        pending.mapNotNull { entry ->
            appState.resolveNativeAttachmentTarget(entry.transfer)?.let { target -> entry.key to target }
        }
    val snapshot =
        if (resolved.isEmpty()) {
            null
        } else {
            appState.marmotIo {
                attachmentTransferSnapshot(account, group.groupIdHex, resolved.map { it.second.toFfi() })
            }
        }
    if (snapshot == null || snapshot.items.size != resolved.size) return emptyMap()
    return buildMap(resolved.size) {
        resolved.forEachIndexed { index, (key, _) ->
            put(key, snapshot.items[index].state)
        }
    }
}

/** A first-page target holding its single-flight claim, display request and native transfer identity. */
private class PendingThumbnailWarm(
    val target: InitialThumbnailTarget,
    val key: String,
    val request: DisplayThumbnailRequest,
    val transfer: AttachmentTransferRequest,
    val deferred: CompletableDeferred<MediaThumbnail?>,
)

/** A seed photo frame holding its single-flight claim and chat-list-style warm target. */
private class PendingSeedThumbnailWarm(
    val key: String,
    val target: ChatListPhotoWarmTarget,
    val deferred: CompletableDeferred<MediaThumbnail?>,
)

/** The first page's newest still images read ahead of the route; enough to fill an opened conversation's screen. */
private const val INITIAL_PRESENTATION_THUMBNAIL_LIMIT = 6

/**
 * True for MDK's removal states: the attachment was deleted, cleaned by a retention setting or is gone for good, so
 * its original and every derivative are removed. COMPLETED_UNRETAINED is not one: MDK only declined to keep the body
 * (over its budget, or quarantined), so this device's own copy of a file it sent stays. Exhaustive on purpose: a
 * state added by a future MarmotKit fails the build here instead of granting reads.
 */
internal fun AttachmentTransferStateFfi.removesDisplayThumbnail(): Boolean =
    when (this) {
        AttachmentTransferStateFfi.UNAVAILABLE,
        AttachmentTransferStateFfi.REMOVED,
        AttachmentTransferStateFfi.CLEANED_BY_SETTING,
        AttachmentTransferStateFfi.PREVIOUSLY_ACQUIRED_UNAVAILABLE,
        -> true
        AttachmentTransferStateFfi.COMPLETED_UNRETAINED,
        AttachmentTransferStateFfi.NOT_REQUESTED,
        AttachmentTransferStateFfi.QUEUED,
        AttachmentTransferStateFfi.DOWNLOADING,
        AttachmentTransferStateFfi.VERIFYING_CIPHERTEXT,
        AttachmentTransferStateFfi.DECRYPTING,
        AttachmentTransferStateFfi.VERIFYING_PLAINTEXT,
        AttachmentTransferStateFfi.READY,
        AttachmentTransferStateFfi.RETRY_SCHEDULED,
        AttachmentTransferStateFfi.FAILED,
        AttachmentTransferStateFfi.CANCELLED,
        AttachmentTransferStateFfi.PAUSED,
        AttachmentTransferStateFfi.POLICY_BLOCKED,
        AttachmentTransferStateFfi.RETRY_EXHAUSTED,
        AttachmentTransferStateFfi.STORAGE_BLOCKED,
        -> false
    }

/**
 * True when a derivative may be read, written or kept: MDK still retains the body (READY), or Android still holds
 * its own original ([hostOriginal], a file this device uploaded), asked only when the state is not READY. Any other
 * state has no body behind the derivative, for example CANCELLED or FAILED after media that a retention setting
 * cleaned was requested again.
 */
internal fun AttachmentTransferStateFfi.keepsDisplayThumbnail(hostOriginal: () -> Boolean): Boolean =
    this == AttachmentTransferStateFfi.READY || (!removesDisplayThumbnail() && hostOriginal())

/** Whether Android's own original cache holds attachment [key]. It may hydrate the cache index, so run it off main. */
internal fun WhiteNoiseAppState.hostHoldsOriginal(key: String): Boolean = diskMediaCache.containsAfterHydration(key)
