package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.media.AttachmentTooLargeToPresentException
import dev.ipf.whitenoise.android.state.ATTACHMENT_PRESENTATION_MAX_BYTES
import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.HostPerformanceAttemptSlot
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.cachedAttachmentPlaintext
import dev.ipf.whitenoise.android.state.retainedNativeAttachmentBytes
import dev.ipf.whitenoise.android.state.runCatchingCancellable

/**
 * Gives this conversation's images the next decode worker while it is on screen. After a cold start the chat list
 * queues a worker start for each chat's group picture, and each start takes about half a second on a device that
 * exec-spawns isolated services, so an opened chat otherwise waits behind all of them.
 */
@Composable
internal fun conversationImagePriorityEffect(controller: ConversationController) {
    DisposableEffect(controller) {
        val domain = controller.mediaTrustDomain
        dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
            .prioritizeDomain(domain, prioritized = true)
        onDispose {
            dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
                .prioritizeDomain(domain, prioritized = false)
        }
    }
}

/**
 * Resolves cold cache metadata off-main and lets a rejected payload revoke its stale availability hint. A display-only
 * seed ([seeded]) keys its own hint, so the authoritative row that replaces it probes the cache afresh.
 */
@Composable
internal fun rememberImageAttachmentCacheAvailability(
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    sourceEpoch: ULong,
    alreadyDecoded: Boolean,
    seeded: Boolean = false,
): ImageCacheAvailability {
    val cached =
        remember(controller, messageIdHex, attachmentIndex, sourceEpoch, seeded) {
            mutableStateOf(alreadyDecoded || controller.hasCachedAttachment(messageIdHex, attachmentIndex))
        }
    val resolved =
        remember(controller, messageIdHex, attachmentIndex, sourceEpoch, seeded) { mutableStateOf(cached.value) }
    val cacheRevision by controller.appState.mediaCacheRevision.collectAsStateWithLifecycle()
    LaunchedEffect(controller, messageIdHex, attachmentIndex, sourceEpoch, seeded, cacheRevision) {
        if (!cached.value && !seeded) {
            cached.value =
                runCatchingCancellable {
                    controller.hasCachedAttachmentAfterHydration(messageIdHex, attachmentIndex)
                }.getOrDefault(false)
        }
        resolved.value = true
    }
    // Stable across recompositions: the readiness effect below keys on this holder.
    return remember(cached, resolved) { ImageCacheAvailability(cached, resolved) }
}

/**
 * Keeps cache-only materialization local even when an index entry is stale or fails authentication, reading host
 * copies first and MDK's own retention last.
 */
internal suspend fun imageAttachmentBytes(
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
    priority: AttachmentDownloadPriority,
    allowNetwork: Boolean,
): ByteArray? {
    if (allowNetwork) return attachmentBytes(controller, messageIdHex, attachmentIndex, reference, mine, priority)
    return localAttachmentBytes(controller, messageIdHex, attachmentIndex, mine)
}

/**
 * Reads bytes this device already holds for an attachment, never starting a transfer, and never copies more than
 * [maxBytes] from a file lease or MDK's retention onto the heap.
 */
@Suppress("LongParameterList")
internal suspend fun localAttachmentBytes(
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    mine: Boolean,
    maxBytes: Long = ATTACHMENT_PRESENTATION_MAX_BYTES,
    previewMediaType: String = "image/*",
    tolerateBodyReadFailure: Boolean = false,
): ByteArray? {
    val retained =
        if (mine) {
            controller
                .pendingAttachmentsList(messageIdHex)
                .getOrNull(attachmentIndex)
                ?.inMemoryBytes
        } else {
            null
        }
    // Host copies come first. MDK's own retention is the last local source, so media it holds still renders when
    // automatic downloads are off or the network is unavailable, without starting any transfer.
    return retained
        ?: controller.cachedAttachmentPlaintext(messageIdHex, attachmentIndex, maxBytes)
        ?: controller.retainedNativeAttachmentBytes(
            messageIdHex,
            attachmentIndex,
            maxBytes,
            previewMediaType,
            tolerateBodyReadFailure,
        )
}

/**
 * Reads bytes this device already holds for the pre-admission check, treating a transient lookup failure as a miss so
 * the regular resolver can run next (while persistent local preparation errors still propagate there). A file that is
 * here but too large to show still throws, because it must not be fetched.
 */
internal suspend fun localAttachmentBytesOrNull(
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    mine: Boolean,
): ByteArray? =
    runCatchingCancellable {
        localAttachmentBytes(controller, messageIdHex, attachmentIndex, mine)
    }.getOrElse { if (it is AttachmentTooLargeToPresentException) throw it else null }

/** Remembers and disposes one host performance attempt slot tied to [target]'s decode keys. */
@Composable
internal fun rememberMediaApplyHostAttempt(target: ImageLoadTarget): HostPerformanceAttemptSlot {
    val attempt = remember(*target.keys) { HostPerformanceAttemptSlot() }
    DisposableEffect(attempt) { onDispose(attempt::cancel) }
    return attempt
}

/** Captures the active account, runtime generation, and upload epoch used to fence async image loads. */
internal data class ImageLoadOwner(
    val accountRef: String?,
    val runtimeGeneration: Int,
    val uploadSessionEpoch: Long,
) {
    /** True while [appState] still matches this captured ownership snapshot. */
    fun isCurrent(appState: WhiteNoiseAppState): Boolean =
        accountRef == appState.activeAccountRef &&
            runtimeGeneration == appState.runtimeGeneration &&
            uploadSessionEpoch == appState.mediaUploadSessionEpoch()
}

/** Captures the current account/runtime/upload-epoch ownership tuple for an image load. */
internal fun currentImageLoadOwner(appState: WhiteNoiseAppState): ImageLoadOwner =
    ImageLoadOwner(appState.activeAccountRef, appState.runtimeGeneration, appState.mediaUploadSessionEpoch())
