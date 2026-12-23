package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.ipf.whitenoise.android.media.MediaThumbnail
import dev.ipf.whitenoise.android.state.cachePersistedThumbnail
import dev.ipf.whitenoise.android.state.displayAttachmentNativeState
import dev.ipf.whitenoise.android.state.displayThumbnailRequest
import dev.ipf.whitenoise.android.state.persistDisplayThumbnail
import dev.ipf.whitenoise.android.state.readDisplayThumbnail
import dev.ipf.whitenoise.android.state.removesDisplayThumbnail
import java.lang.ref.WeakReference

/**
 * Seeds a video tile with its saved poster and length from the encrypted display-thumbnail store when memory has
 * none, so a clip already on the phone shows its picture after a restart without being copied out first (#5974).
 * Returns false until that lookup settles: the tile holds its automatic copy until then, so a hit can skip it. The
 * store answers only while MDK or Android still holds the clip, so a saved poster never makes a gone clip look local.
 */
@Composable
internal fun persistedVideoPosterSettled(
    binding: VideoTileBinding,
    state: VideoTileState,
    decodeRequest: ThumbnailDecodeRequest,
): Boolean {
    var settled by remember(binding.pillKey, binding.epoch) {
        mutableStateOf(state.posterBitmap != null && state.durationMs > 0L)
    }
    LaunchedEffect(binding.pillKey, binding.epoch) {
        if (settled) return@LaunchedEffect
        try {
            loadPersistedVideoPoster(binding)?.let { state.adoptPersistedPoster(it, decodeRequest) }
        } finally {
            settled = true
        }
    }
    return settled
}

/** Reads the saved poster through any in-flight first-page warm or the store, publishing it to the memory cache. */
@Suppress("ReturnCount") // Fail closed at each fence: account, native retention, removal and the store read.
private suspend fun loadPersistedVideoPoster(binding: VideoTileBinding): MediaThumbnail? {
    val controller = binding.controller
    val messageIdHex = binding.messageIdHex
    val index = binding.attachmentIndex
    awaitInFlightDisplayThumbnailWarm(controller, messageIdHex, index)
        ?.takeIf { it.durationMs > 0L }
        ?.let { return it }
    val request = controller.displayThumbnailRequest(messageIdHex, index, binding.reference) ?: return null
    val nativeState = controller.displayAttachmentNativeState(messageIdHex, index) ?: return null
    if (nativeState.removesDisplayThumbnail()) return null
    val persisted = binding.appState.readDisplayThumbnail(request, 0, nativeState) ?: return null
    if (persisted.durationMs <= 0L || !controller.cachePersistedThumbnail(messageIdHex, index, persisted, request)) {
        persisted.bitmap.recycle()
    }
    return controller.thumbnailEntryFor(messageIdHex, index)?.takeIf { it.durationMs > 0L }
}

/** Shows [entry]'s poster when it is sharper than the one on screen, and its length when none is known yet. */
private fun VideoTileState.adoptPersistedPoster(
    entry: MediaThumbnail,
    decodeRequest: ThumbnailDecodeRequest,
) {
    if (posterBitmap == null || posterMaxEdgePx < entry.maxEdgePx) {
        posterBitmap = entry.bitmap.asImageBitmap()
        posterMaxEdgePx = entry.maxEdgePx
        decodeRequest.onDecodedSize(entry.bitmap.width, entry.bitmap.height)
    }
    if (durationMs <= 0L) durationMs = entry.durationMs
}

/**
 * Saves the poster the tile shows, with its length, to the encrypted display-thumbnail store once both are known, so
 * the next start can show them without copying the clip (#5974). It covers every way a tile gets its poster: decoded
 * from the clip, from an upload's bytes with the length found later, or from memory. Each time the tile returns it
 * tries again, so a save cut short by scrolling away is retried. The store skips a size it already holds and writes
 * only while MDK or Android still holds the clip, and a deletion, expiry or account wipe fences the write.
 */
@Composable
internal fun saveShownVideoPosterEffect(
    binding: VideoTileBinding,
    state: VideoTileState,
) {
    val poster = state.posterBitmap
    val maxEdgePx = state.posterMaxEdgePx
    val lengthKnown = state.durationMs > 0L
    LaunchedEffect(binding.pillKey, binding.epoch, poster, maxEdgePx, lengthKnown) {
        if (poster == null || !lengthKnown) return@LaunchedEffect
        val request =
            binding.controller.displayThumbnailRequest(binding.messageIdHex, binding.attachmentIndex, binding.reference)
                ?: return@LaunchedEffect
        val pixels = WeakReference(poster.asAndroidBitmap())
        binding.appState.persistDisplayThumbnail(request, pixels, maxEdgePx, state.durationMs)
    }
}
