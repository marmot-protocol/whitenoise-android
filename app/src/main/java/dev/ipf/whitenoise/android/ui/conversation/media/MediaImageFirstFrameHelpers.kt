@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.MediaThumbnail
import dev.ipf.whitenoise.android.media.Thumbhash
import dev.ipf.whitenoise.android.state.AutomaticAttachmentHold
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.automaticAttachmentDownloadSuppressed
import dev.ipf.whitenoise.android.state.displayAttachmentNativeState
import dev.ipf.whitenoise.android.state.displayThumbnailRequest
import dev.ipf.whitenoise.android.state.displayThumbnailWarmKey
import dev.ipf.whitenoise.android.state.enqueueInteractiveAttachmentDownload
import dev.ipf.whitenoise.android.state.foregroundAutomaticAttachmentPolicy
import dev.ipf.whitenoise.android.state.hasDisplayAttachmentOriginal
import dev.ipf.whitenoise.android.state.persistDisplayThumbnail
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference

/**
 * Decode an imeta `thumbhash` field into a tiny ARGB ImageBitmap, cached
 * for the lifetime of the composition. Returns null when the field is
 * absent or doesn't decode. Callers render the bitmap with
 * [androidx.compose.ui.layout.ContentScale.Crop] under the loading state so
 * the bubble shows a blurred preview before the real bytes arrive.
 */
@Composable
internal fun rememberThumbhashImage(thumbhash: String?): ImageBitmap? {
    val usable = thumbhash?.takeIf { it.isNotBlank() }
    val cached = remember(usable) { usable?.let { Thumbhash.cachedImageBitmap(it) } }
    // Cold decodes stay off the Compose/Main thread during scroll, then populate the process LRU cache so
    // warmed or revisited bubbles draw the blurred placeholder synchronously on frame 0.
    val state =
        produceState<ImageBitmap?>(initialValue = null, key1 = usable) {
            if (usable != null && cached == null) {
                value =
                    withContext(Dispatchers.Default) {
                        Thumbhash.decodeToImageBitmapCached(usable)
                    }
            }
        }
    return if (usable == null) null else cached ?: state.value
}

/** Returns the aspect ratio parsed from an imeta `dim` string, or null when it is absent or malformed. */
internal fun initialMediaBubbleAspectRatio(dim: String?): Float? = aspectRatioFromDim(dim)

/** Remembers the aspect ratio of [dim] per message attachment so a bubble reserves its size on frame 0. */
@Composable
internal fun rememberMediaBubbleAspectRatio(
    messageIdHex: String,
    attachmentIndex: Int,
    dim: String?,
): Float? =
    remember(messageIdHex, attachmentIndex, dim) {
        initialMediaBubbleAspectRatio(dim)
    }

/** Bundles the stable identity inputs shared by image-load side effects. */
internal class ImageLoadTarget(
    val controller: ConversationController,
    val appState: WhiteNoiseAppState,
    val messageIdHex: String,
    val attachmentIndex: Int,
    val reference: MediaAttachmentReferenceFfi,
    val keys: Array<Any>,
    val isSeededPreview: Boolean,
)

/**
 * Adopts L1 thumbnails populated by first-page, seed, or chat-list warming without duplicating FFI or disk reads.
 */
@Composable
internal fun AdoptWarmedThumbnailEffect(
    target: ImageLoadTarget,
    requestedMaxEdgePx: Int,
    hasPresentation: Boolean,
    presentationMaxEdgePx: Int,
    onAdopted: (MediaThumbnail) -> Unit,
) {
    LaunchedEffect(*target.keys, requestedMaxEdgePx) {
        if (!MediaPipeline.canSeedStaticThumbnailFromMediaType(target.reference.mediaType)) return@LaunchedEffect
        if (hasPresentation && (requestedMaxEdgePx == 0 || presentationMaxEdgePx >= requestedMaxEdgePx)) {
            return@LaunchedEffect
        }
        var bestEdge = if (hasPresentation) presentationMaxEdgePx else -1
        target.appState.mediaThumbnailRevision.collect {
            val warmed = target.controller.thumbnailEntryFor(target.messageIdHex, target.attachmentIndex)
            if (warmed != null && warmed.maxEdgePx > bestEdge) {
                bestEdge = warmed.maxEdgePx
                onAdopted(warmed)
                if (requestedMaxEdgePx == 0 || warmed.maxEdgePx >= requestedMaxEdgePx) {
                    cancel()
                }
            }
        }
    }
}

/** Coalesces onto any in-flight first-page or seed display-thumbnail warm so the bubble skips duplicate I/O. */
internal suspend fun awaitInFlightDisplayThumbnailWarm(
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
): MediaThumbnail? {
    val inFlight =
        controller.displayThumbnailWarms[displayThumbnailWarmKey(messageIdHex, attachmentIndex)]
            ?: return null
    val warmed = runCatchingCancellable { inFlight.await() }.getOrNull()
    return controller.thumbnailEntryFor(messageIdHex, attachmentIndex) ?: warmed
}

/** Seed-aware outcome of [computeImageMaterializationPolicy]. */
internal data class ImageMaterializationPolicy(
    val cancelledByReader: Boolean,
    val automaticNetworkAllowed: Boolean,
    val policyAllowsMaterialization: Boolean,
)

/** Computes seed-aware automatic download and local-materialization policy for an image bubble or grid tile. */
internal fun computeImageMaterializationPolicy(
    target: ImageLoadTarget,
    mine: Boolean,
    automaticDownloadsPaused: Boolean,
    cachedPlaintextOnEntry: Boolean,
    retainedPlaintextOnEntry: Boolean,
): ImageMaterializationPolicy {
    val cancelledByReader =
        target.controller.automaticAttachmentDownloadSuppressed(target.messageIdHex, target.attachmentIndex)
    val accountRef = target.controller.boundAccountRef ?: target.appState.activeAccountRef
    val livePolicy = accountRef?.let(target.appState::foregroundAutomaticAttachmentPolicy)
    val policyHold = livePolicy?.hold(MediaAutoDownloadType.Image)
    val liveImageAllowed =
        if (livePolicy != null) {
            policyHold == null
        } else {
            target.appState.shouldAutoDownloadMedia(MediaAutoDownloadType.Image)
        }
    val autoAllowed = !target.isSeededPreview && liveImageAllowed && !cancelledByReader
    val effectivePaused =
        automaticDownloadsPaused ||
            (policyHold != null && policyHold != AutomaticAttachmentHold.Disabled)
    val automaticNetworkAllowed =
        !target.isSeededPreview &&
            shouldMaterializeAttachmentAutomatically(mine, autoAllowed, effectivePaused)
    val policyAllowsMaterialization =
        !target.isSeededPreview &&
            shouldMaterializeAttachmentAutomatically(
                mine = mine,
                mediaAutoDownloadAllowed = autoAllowed,
                automaticDownloadsPaused = effectivePaused,
                hasCachedAttachment = cachedPlaintextOnEntry,
                hasRetainedPlaintext = retainedPlaintextOnEntry,
            )
    return ImageMaterializationPolicy(
        cancelledByReader = cancelledByReader,
        automaticNetworkAllowed = automaticNetworkAllowed,
        policyAllowsMaterialization = policyAllowsMaterialization,
    )
}

/** Pending spinner indicator for an authoritative image bubble whose bytes are opening locally or downloading. */
@Composable
internal fun MediaImagePendingIndicator(
    localBytesOnEntry: Boolean,
    openingLabel: String,
    downloadingLabel: String,
    openLabel: String,
    onOpen: () -> Unit,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier
                .size(48.dp)
                .then(
                    if (localBytesOnEntry) {
                        Modifier
                            .semantics { contentDescription = openingLabel }
                            .clickable(onClickLabel = openLabel, onClick = onOpen)
                    } else {
                        Modifier.semantics { contentDescription = downloadingLabel }
                    },
                ),
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(28.dp),
            strokeWidth = 2.dp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Handles taps on a single album grid tile while ignoring taps on provisional first-frame seeds. */
internal fun handleMediaImageGridTileTap(
    isSeededPreview: Boolean,
    load: ImageLoadState,
    retryDownload: () -> Unit,
    requestDownload: () -> Unit,
    onTap: () -> Unit,
) {
    if (isSeededPreview) return
    when {
        load.transfer.cancelling -> Unit
        load.tooLargeToPreview -> onTap()
        load.presentation != null -> onTap()
        load.failed || load.transfer.needsDeliberateRetry -> retryDownload()
        load.cachedPlaintextOnEntry || load.retainedPlaintextOnEntry -> onTap()
        else -> requestDownload()
    }
}

/** Ensures an explicit user download intent either marks the original ready or enqueues an interactive transfer. */
@Composable
internal fun ObserveAttachmentDownloadIntentEffect(
    target: ImageLoadTarget,
    owner: Any,
    downloadRevision: Int,
    availabilityProbe: Int,
    ownerCurrent: () -> Boolean,
    onOriginalAvailable: () -> Unit,
) {
    LaunchedEffect(*target.keys, owner, downloadRevision, availabilityProbe) {
        if (target.isSeededPreview) return@LaunchedEffect
        if (!target.controller.hasAttachmentDownloadIntent(target.messageIdHex, target.attachmentIndex)) {
            return@LaunchedEffect
        }
        val phase = target.controller.displayAttachmentNativeState(target.messageIdHex, target.attachmentIndex)
        val available =
            phase !in LOCALLY_REMOVED_PHASES &&
                target.controller.hasDisplayAttachmentOriginal(target.messageIdHex, target.attachmentIndex)
        currentCoroutineContext().ensureActive()
        if (!ownerCurrent() ||
            !target.controller.hasAttachmentDownloadIntent(target.messageIdHex, target.attachmentIndex)
        ) {
            return@LaunchedEffect
        }
        if (available) {
            onOriginalAvailable()
        } else {
            target.controller.enqueueInteractiveAttachmentDownload(
                target.messageIdHex,
                target.attachmentIndex,
                target.reference,
            )
        }
    }
}

/** Persists a newly decoded static presentation to the encrypted L2 display thumbnail store off-main. */
@Composable
internal fun PersistStaticDisplayThumbnailEffect(
    target: ImageLoadTarget,
    owner: Any,
    presentation: DecodedAttachmentPresentation?,
    presentationMaxEdgePx: Int,
    presentationPersisted: Boolean,
) {
    val staticPixels = (presentation as? DecodedAttachmentPresentation.Static)?.takeUnless { it.animationDeferred }
    val pendingPixels = remember(staticPixels) { staticPixels?.bitmap?.let { WeakReference(it) } }
    LaunchedEffect(*target.keys, pendingPixels, presentationMaxEdgePx, owner, presentationPersisted) {
        if (pendingPixels == null || !shouldPersistStaticThumbnail(target, presentationPersisted)) {
            return@LaunchedEffect
        }
        val request =
            target.controller.displayThumbnailRequest(
                target.messageIdHex,
                target.attachmentIndex,
                target.reference,
            ) ?: return@LaunchedEffect
        target.appState.persistDisplayThumbnail(request, pendingPixels, presentationMaxEdgePx)
    }
}

/** True when a decoded static presentation of a non-seed, seedable media type is not yet persisted to L2. */
private fun shouldPersistStaticThumbnail(
    target: ImageLoadTarget,
    presentationPersisted: Boolean,
): Boolean =
    !target.isSeededPreview &&
        !presentationPersisted &&
        MediaPipeline.canSeedStaticThumbnailFromMediaType(target.reference.mediaType)
