package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.DisplayBitmaps
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.holdCacheFileInUse
import dev.ipf.whitenoise.android.media.permitsPreview
import dev.ipf.whitenoise.android.media.releaseCacheFileInUse
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaTrustScope
import dev.ipf.whitenoise.android.state.ATTACHMENT_PRESENTATION_MAX_BYTES
import dev.ipf.whitenoise.android.state.AttachmentTransferRequest
import dev.ipf.whitenoise.android.state.StoredAttachment
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.findNativeAttachment
import dev.ipf.whitenoise.android.state.mediaCacheKey
import dev.ipf.whitenoise.android.state.openNativeAttachment
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.useRetainedAttachment
import dev.ipf.whitenoise.android.ui.conversation.media.cachedVideoAttachmentFile
import dev.ipf.whitenoise.android.ui.conversation.media.rememberThumbhashImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File

/** Longest edge a row thumbnail decodes to: a 40 dp tile at the densest screens, with headroom for cropping. */
private const val STORED_THUMBNAIL_EDGE_PX = 192

/** How many rows load at once. A video holds its place only for its history scan. */
internal const val STORED_THUMBNAIL_LOAD_SLOTS = 2

/** Rows decode a few at a time, so opening a long list never queues dozens of reads at once. */
internal val StoredThumbnailLoads = Semaphore(permits = STORED_THUMBNAIL_LOAD_SLOTS)

/** Rows the list remembers at once; at the decode edge that is under 8 MB of pixels. */
private const val STORED_THUMBNAIL_CACHE_ROWS = 48

/**
 * What a row has to draw so far: the sender's thumbhash first, then pixels from the copy on this device. [settled]
 * marks a row resolved to draw no more than this, such as a photo too large to decode whose message has no thumbhash.
 */
internal data class StoredThumbnail(
    val thumbhash: String? = null,
    val bitmap: ImageBitmap? = null,
    val settled: Boolean = false,
)

/**
 * What the list resolved for its rows, kept for the screen rather than in the app's media cache: a 192 px poster there
 * would stand in for a chat bubble's full-size one. A row scrolled back in draws its last result at once instead of
 * scanning the chat's history and decoding again, including a row that only ever had a thumbhash.
 */
internal class StoredThumbnailCache {
    private val entries = LruCache<String, StoredThumbnail>(STORED_THUMBNAIL_CACHE_ROWS)

    /** The last result kept for [key], or null when the row has to load again. */
    operator fun get(key: String): StoredThumbnail? = entries.get(key)

    /**
     * Keeps [thumbnail] for [key] only when it has something to draw or is settled, so a row that drew nothing after a
     * miss that may pass tries again.
     */
    operator fun set(
        key: String,
        thumbnail: StoredThumbnail,
    ) {
        if (thumbnail.bitmap != null || thumbnail.thumbhash != null || thumbnail.settled) entries.put(key, thumbnail)
    }
}

/** The open list's [StoredThumbnailCache]; null outside the list, where nothing is kept. */
internal val LocalStoredThumbnails = staticCompositionLocalOf<StoredThumbnailCache?> { null }

/**
 * A photo or video row's thumbnail. A decode the chat or this list already made shows at once; otherwise the row
 * decodes the copy on this device in the isolated media decoder: a photo from the listing's own target, see
 * [loadStoredPhotoThumbnail], a video from the app's cached file, see [loadStoredVideoThumbnail]. Nothing is
 * downloaded, and a result for another account is never drawn. Null keeps the kind glyph.
 */
@Composable
internal fun rememberStoredAttachmentThumbnail(
    appState: WhiteNoiseAppState,
    attachment: StoredAttachment,
    kind: StoredAttachmentKind,
): ImageBitmap? {
    val account = appState.activeAccountRef
    val context = LocalContext.current
    val visual = kind == StoredAttachmentKind.Photo || kind == StoredAttachmentKind.Video
    val generation = appState.runtimeGeneration
    val cache = LocalStoredThumbnails.current
    val loaded by produceState(StoredThumbnail(), account, generation, attachment.key, visual) {
        // A restarted producer keeps its last value, so clear it before anything for a new identity is drawn.
        value = StoredThumbnail()
        if (account == null || !visual) return@produceState
        val key = mediaCacheKey(account, attachment.groupIdHex, attachment.messageIdHex, attachment.attachmentIndex)
        val known =
            appState.cachedMediaThumbnail(key)?.let { StoredThumbnail(bitmap = it.asImageBitmap()) } ?: cache?.get(key)
        if (known != null) {
            value = known
            return@produceState
        }
        val current = { appState.activeAccountRef == account && appState.runtimeGeneration == generation }
        val publish = { thumbnail: StoredThumbnail -> current().also { if (it) value = thumbnail } }
        if (kind == StoredAttachmentKind.Photo) {
            loadStoredPhotoThumbnail(appState, account, attachment, publish)
        } else {
            loadStoredVideoThumbnail(appState, context, account, attachment, publish)
        }
        // Kept only once the attempt finished, thumbhash alone included: a row cancelled mid-decode, or one that drew
        // nothing without being settled, tries again when it scrolls back rather than settling for its placeholder.
        if (current()) cache?.set(key, value)
    }
    val hash = rememberThumbhashImage(loaded.thumbhash)
    return loaded.bitmap ?: hash
}

/** The message reference MarmotKit holds for [attachment], or null when its message is gone. */
private suspend fun storedAttachmentReference(
    appState: WhiteNoiseAppState,
    account: String,
    attachment: StoredAttachment,
): MediaAttachmentReferenceFfi? {
    val request = attachment.transferRequest(account)
    return runCatchingCancellable { appState.findNativeAttachment(request)?.reference }.getOrNull()
}

/**
 * A photo row's thumbnail, handed to [publish]. Its pixels decode from the listing's own target and never wait on, or
 * depend on, a history scan. Only a photo that yields no pixels, one over the presentation budget or one that does not
 * decode, then looks up its message reference for the thumbhash placeholder: a separate step that queues for a load
 * slot again, behind the rows already waiting to decode. A photo over the budget never decodes, so once its message is
 * found the row is settled, thumbhash or not.
 */
private suspend fun loadStoredPhotoThumbnail(
    appState: WhiteNoiseAppState,
    account: String,
    attachment: StoredAttachment,
    publish: (StoredThumbnail) -> Boolean,
) {
    val overBudget = attachment.bytes > ATTACHMENT_PRESENTATION_MAX_BYTES
    val bitmap =
        if (overBudget) {
            null
        } else {
            StoredThumbnailLoads.withPermit {
                runCatchingCancellable { decodeStoredPhoto(appState, account, attachment) }.getOrNull()
            }
        }
    if (bitmap != null) {
        publish(StoredThumbnail(bitmap = bitmap.asImageBitmap()))
    } else if (publish(StoredThumbnail())) {
        // Publishing the empty start value draws nothing new, it only asks whether the row still wants a result: a
        // row whose account or runtime changed during the decode takes no second slot and scans no history.
        // MarmotKit's storage listing carries no thumbhash, so the placeholder still comes from the chat's history.
        val reference = StoredThumbnailLoads.withPermit { storedAttachmentReference(appState, account, attachment) }
        if (reference != null && (reference.thumbhash != null || overBudget)) {
            publish(StoredThumbnail(thumbhash = reference.thumbhash, settled = overBudget))
        }
    }
}

/**
 * A video row's thumbnail, handed to [publish], which says whether the row still wants it. The message reference
 * locates the app's cached file, so the history scan comes first; its thumbhash paints while the poster decodes. The
 * decode holds no load slot: the decoder reads one video at a time anyway, and a long wait must not hold up photos.
 */
private suspend fun loadStoredVideoThumbnail(
    appState: WhiteNoiseAppState,
    context: Context,
    account: String,
    attachment: StoredAttachment,
    publish: (StoredThumbnail) -> Boolean,
) {
    val reference = StoredThumbnailLoads.withPermit { storedAttachmentReference(appState, account, attachment) }
    if (reference == null || !publish(StoredThumbnail(thumbhash = reference.thumbhash))) return
    val bitmap =
        runCatchingCancellable {
            decodeStoredVideoThumbnail(context, account, attachment, reference)
        }.getOrNull()
    bitmap?.let { publish(StoredThumbnail(reference.thumbhash, it.asImageBitmap())) }
}

/** The video's poster from the app's cached file for [reference], or null when the app holds no such file. */
private suspend fun decodeStoredVideoThumbnail(
    context: Context,
    account: String,
    attachment: StoredAttachment,
    reference: MediaAttachmentReferenceFfi,
): Bitmap? =
    withContext(MediaTrustScope.element(MediaTrustDomain.conversation(account, attachment.groupIdHex))) {
        // Only a video the app already holds as a file has a poster here; copying a large video out just for a
        // thumbnail would cost more than the row is worth.
        decodeStoredVideoPoster {
            cachedVideoAttachmentFile(
                context = context,
                messageIdHex = attachment.messageIdHex,
                attachmentIndex = attachment.attachmentIndex,
                reference = reference,
                account = account,
                group = attachment.groupIdHex,
            )
        }
    }

/**
 * The video's poster frame from the app's cached file, held against cache trimming while it is read. [probe] checks
 * the file and touches the cache under its trim lock, so it runs on IO with the decode, never on the row's Main
 * producer. The decode waits for its turn for as long as the row is on screen.
 */
internal suspend fun decodeStoredVideoPoster(probe: () -> File?): Bitmap? =
    withContext(Dispatchers.IO) {
        val file = probe() ?: return@withContext null
        holdCacheFileInUse(file)
        try {
            IsolatedMediaDecoder
                .probe(file, STORED_THUMBNAIL_EDGE_PX, poster = true, domain = null) { isActive }
                ?.poster
                ?.let(DisplayBitmaps::toHardwareForDisplay)
        } finally {
            releaseCacheFileInUse(file)
        }
    }

/**
 * A photo within the presentation budget, opened from MarmotKit's copy through the listing's own target and decoded
 * small in the row's conversation domain. The copy reaches the isolated decoder as its private lease file, never as an
 * array on this heap, and the lease is deleted once the decode returns. The decoder is bound to the image lane's
 * session before the lease opens, so a lease opened across an account reset is deleted without reaching a worker.
 */
private suspend fun decodeStoredPhoto(
    appState: WhiteNoiseAppState,
    account: String,
    attachment: StoredAttachment,
): Bitmap? {
    // One session covers every wait after this: the native open, the digest, lane admission and the worker claim.
    val decoder = IsolatedMediaDecoder.fileDecoder() ?: return null
    val request = attachment.transferRequest(account)
    val domain = MediaTrustDomain.conversation(account, attachment.groupIdHex)
    return appState.useRetainedAttachment(
        account,
        open = { appState.openNativeAttachment(request, ATTACHMENT_PRESENTATION_MAX_BYTES) },
    ) { plaintext ->
        val lease = plaintext as? AttachmentPlaintext.Lease
        lease?.takeIf { it.verification?.permitsPreview("image/*") == true }?.let { image ->
            withContext(Dispatchers.IO + MediaTrustScope.element(domain)) {
                decoder.decode(image.file, STORED_THUMBNAIL_EDGE_PX)?.let(DisplayBitmaps::toHardwareForDisplay)
            }
        }
    }
}

/** The exact native identity of [this] attachment for [account]. */
internal fun StoredAttachment.transferRequest(account: String): AttachmentTransferRequest =
    AttachmentTransferRequest(
        accountRef = account,
        groupIdHex = groupIdHex,
        messageIdHex = messageIdHex,
        attachmentIndex = attachmentIndex,
        sourceMessageIdHex = sourceMessageIdHex,
    )
