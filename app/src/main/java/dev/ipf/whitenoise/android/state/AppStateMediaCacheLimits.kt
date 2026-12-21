package dev.ipf.whitenoise.android.state

import android.app.ActivityManager
import android.content.Context
import dev.ipf.whitenoise.android.media.ByteSizeLruCache
import dev.ipf.whitenoise.android.media.DisplayBitmaps
import dev.ipf.whitenoise.android.media.MediaThumbnail
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// 24 MiB cap on decrypted attachment bytes resident in memory — roughly ten
// 1920px JPEGs. Persists across conversation re-entry while the UI is shown.
// Every memory trim, including UI_HIDDEN, empties it: bubbles draw from decoded
// thumbnails, and a later read comes back from the encrypted disk cache or
// MarmotKit's retained copy.
internal const val MEDIA_PLAINTEXT_CACHE_MAX_BYTES: Long = 24L * 1024L * 1024L

// Admit ordinary photos while keeping large documents on the file-lease path.
internal const val MEDIA_PLAINTEXT_CACHE_MAX_ENTRY_BYTES: Long = 8L * 1024L * 1024L

// Decoded thumbnails (sampled to <=1280px): the floor keeps visible bubbles spinner-free on a low-memory device, the
// ceiling bounds what a long photo chat keeps decoded while it is scrolled back through. An entry evicted past the
// ceiling reloads from its persisted display thumbnail when one was written and is still kept; otherwise the row shows
// its placeholder, and the original decodes in the isolated worker when its bytes are available and materialization is
// allowed.
internal const val MEDIA_THUMBNAIL_CACHE_MIN_BYTES: Long = 48L * 1024L * 1024L
internal const val MEDIA_THUMBNAIL_CACHE_MAX_BYTES: Long = 96L * 1024L * 1024L
private const val MEDIA_THUMBNAIL_CACHE_MEMORY_SHARE = 16L

@Volatile private var mediaThumbnailCacheBytes = 0L

/**
 * The decoded-thumbnail budget for this device, read once: a sixteenth of its RAM within the floor and ceiling, and the
 * floor on a low-RAM device. [mediaThumbnailTrimTargetBytes] limits what survives once the UI is hidden.
 */
private fun mediaThumbnailCacheMaxBytes(context: Context): Long =
    mediaThumbnailCacheBytes.takeIf { it > 0L } ?: run {
        val manager = context.getSystemService(ActivityManager::class.java)
        val memory = ActivityManager.MemoryInfo().also { manager?.getMemoryInfo(it) }
        mediaThumbnailCacheBudget(memory.totalMem, manager?.isLowRamDevice != false).also {
            mediaThumbnailCacheBytes = it
        }
    }

/** Accurate byte count for a cached decoded thumbnail, including `Bitmap.Config.HARDWARE` entries. */
internal fun mediaThumbnailByteCount(thumbnail: MediaThumbnail): Int = DisplayBitmaps.byteCount(thumbnail.bitmap)

/** Probes RAM away from the UI and applies the budget on the cache's owning dispatcher. */
internal suspend fun loadMediaThumbnailCacheBudget(
    context: Context,
    cache: ByteSizeLruCache<*, *>,
) {
    val budget = withContext(Dispatchers.IO) { mediaThumbnailCacheMaxBytes(context) }
    cache.increaseCapacity(budget, budget)
}

/**
 * The thumbnail bytes a memory trim keeps. Hiding the UI keeps half the floor, the warm share of the former fixed
 * budget, and a background trim keeps none. The RAM-scaled share is therefore held only while the app is visible: a
 * process kept alive by its connection service may get only the UI-hidden trim, so halving the larger budget would
 * keep up to 48 MiB of thumbnails in the background.
 */
internal fun mediaThumbnailTrimTargetBytes(trim: dev.ipf.whitenoise.android.media.PresentationMemoryTrim): Long =
    trim.targetBytes(MEDIA_THUMBNAIL_CACHE_MIN_BYTES)

/** A sixteenth of [totalMemoryBytes] within the thumbnail floor and ceiling; a low-RAM device keeps the floor. */
internal fun mediaThumbnailCacheBudget(
    totalMemoryBytes: Long,
    lowRam: Boolean,
): Long =
    if (lowRam) {
        MEDIA_THUMBNAIL_CACHE_MIN_BYTES
    } else {
        (totalMemoryBytes / MEDIA_THUMBNAIL_CACHE_MEMORY_SHARE)
            .coerceIn(MEDIA_THUMBNAIL_CACHE_MIN_BYTES, MEDIA_THUMBNAIL_CACHE_MAX_BYTES)
    }

// ~256 MiB of persistent decrypted media on disk. OS may trim it earlier under
// device-wide cache pressure.
internal const val DISK_MEDIA_CACHE_MAX_BYTES: Long = 256L * 1024L * 1024L

// Match MDK's encrypted receive ceiling. L1 stays capped at 24 MiB so large
// documents remain durable without staying on the JVM heap after an open.
internal const val DISK_MEDIA_CACHE_MAX_ENTRY_BYTES: Long = 64L * 1024L * 1024L

/**
 * 32 MiB ceiling on the plaintext a presentation read may hold on the JVM heap: an image bubble, an album tile,
 * inline emoji artwork or a full-screen viewer page. It is the same figure as the sender cap
 * [ConversationController.MEDIA_RETAINED_MAX_BYTES], so every image this client can send can also be previewed. It
 * sits above [MEDIA_PLAINTEXT_CACHE_MAX_ENTRY_BYTES] (8 MiB), so an image too large for the L1 cache is still shown
 * from its file lease, and below MDK's 64 MiB default automatic transfer limit ([DISK_MEDIA_CACHE_MAX_ENTRY_BYTES]),
 * which bounds transport and disk rather than decoded heap. A verified image above this ceiling stays on disk and is
 * presented as too large to preview, while explicit Save and Share stream the whole file instead of reading it.
 */
internal const val ATTACHMENT_PRESENTATION_MAX_BYTES: Long = ConversationController.MEDIA_RETAINED_MAX_BYTES
