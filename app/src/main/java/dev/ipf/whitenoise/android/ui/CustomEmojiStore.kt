package dev.ipf.whitenoise.android.ui

import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.ipf.whitenoise.android.media.ByteSizeLruCache
import dev.ipf.whitenoise.android.media.DisplayBitmaps
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.PresentationMemoryTrim
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodePolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * One user-defined emoji: `:code:`, the file it lives in, and its artwork handle (either pre-decoded or lazily
 * decoded through [CustomEmojiStore]). A file saved by an earlier version in a format that cannot be sent
 * (`<code>.img`) is not [sendable]: it still renders and can be removed, but it is never offered for composing and
 * never uploaded.
 */
@Immutable
internal class CustomEmoji(
    val shortcode: String,
    val file: File,
    val art: EmojiArt,
) {
    constructor(
        shortcode: String,
        file: File,
        image: ImageBitmap,
    ) : this(shortcode, file, EmojiArt.Decoded(image))

    /** Whether the file has an extension the sender can upload. */
    val sendable: Boolean = CustomEmojiStore.hasSendableExtension(file)

    /** The store's key for artwork that decodes on first render. */
    val cacheKey: String? get() = (art as? EmojiArt.Deferred)?.key as? String
}

/**
 * The user's emoji in shortcode order. [undrawable] holds the codes whose last decode gave nothing. They stay in
 * [entries] for Settings and count as absent everywhere else, so other artwork for the code or the code itself shows.
 */
@Immutable
internal class CustomEmojiSet(
    val entries: List<CustomEmoji>,
    val installed: InstalledEmojiPicker? = null,
    val conversation: ConversationEmojiPicker? = null,
    val undrawable: Set<String> = emptySet(),
) {
    private val drawable = entries.filterNot { it.shortcode in undrawable }
    private val byShortcode = drawable.associateBy { it.shortcode }

    /** The emoji that can be composed and sent, leaving out render-only legacy files. */
    val sendable: List<CustomEmoji> = drawable.filter { it.sendable }

    /** Installed codes follow device-local artwork and keep a stable collision winner. */
    val composerShortcodes: List<String> =
        (
            sendable.map { it.shortcode } + installed?.entries?.keys.orEmpty() + conversation?.sources?.keys.orEmpty()
        ).distinct()

    /** True when the composer sends installed artwork instead of a sendable device-local file. */
    fun usesInstalledArtwork(shortcode: String): Boolean =
        shortcode !in EmojiShortcodes.builtins &&
            installed?.entries?.containsKey(shortcode) == true &&
            byShortcode[shortcode]?.sendable != true

    /** Received sources follow bundled, device-local and installed definitions without entering device-wide recents. */
    fun usesConversationArtwork(shortcode: String): Boolean =
        shortcode !in EmojiShortcodes.builtins &&
            byShortcode[shortcode]?.sendable != true &&
            installed?.entries?.containsKey(shortcode) != true &&
            conversation?.sources?.containsKey(shortcode) == true

    /** Any emoji with this code, sendable or not, so existing artwork keeps rendering. */
    operator fun get(shortcode: String): CustomEmoji? = byShortcode[shortcode]

    /** Prebuilt inline-content map for bundled + device-local shortcodes, shared across text leaves. */
    val inlineContent: Map<String, InlineTextContent> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        if (drawable.isEmpty()) {
            EmojiShortcodes.builtinInlineContent
        } else {
            buildMap(EmojiShortcodes.builtinInlineContent.size + drawable.size * 2) {
                putAll(EmojiShortcodes.builtinInlineContent)
                for (emoji in drawable) {
                    if (emoji.shortcode !in this) {
                        val entry = emojiInlineTextContent(emoji.art)
                        put(emoji.shortcode, entry)
                        put(identityEmojiInlineId(emoji.shortcode), entry)
                    }
                }
            }
        }
    }

    companion object {
        val Empty = CustomEmojiSet(emptyList())
    }
}

internal enum class CustomEmojiSaveResult { Saved, InvalidName, TooLarge, NotAnImage, Failed }

/**
 * NIP-30's shortcode alphabet: lowercase letters, digits and `_`. `-` becomes `_` and anything
 * else is dropped, which also keeps the code safe as a filename.
 */
internal fun sanitizeEmojiCode(raw: String): String =
    buildString {
        for (c in raw.lowercase(Locale.ROOT)) {
            when (c) {
                in 'a'..'z', in '0'..'9', '_' -> append(c)
                '-' -> append('_')
            }
        }
    }.take(EmojiShortcodes.MAX_CODE_LENGTH)

/** The prefilled code for a picked file: its name without the extension, sanitized. */
internal fun emojiCodeForFileName(name: String): String = sanitizeEmojiCode(name.substringBeforeLast('.'))

/**
 * User emoji as device-local files `emoji/<code>.<ext>` under the app's files directory. The
 * filename stem is the shortcode, so the directory is the whole map. These are the user's own
 * source images, never received protocol data.
 */
internal class CustomEmojiStore(
    private val directory: File,
    private val maxCacheBytes: Long = DEFAULT_ARTWORK_CACHE_MAX_BYTES,
    private val decodeImage: (ByteArray, MediaTrustDomain) -> ImageBitmap? = ::decodeEmojiImage,
    /** The domain whose worker decodes the device's own emoji files, read at each decode. */
    private val domain: () -> MediaTrustDomain = { MediaTrustDomain.Unique },
) {
    private val mutex = Mutex()
    private val cacheLock = Any()
    private val decodeSemaphore = Semaphore(DECODE_CONCURRENCY)
    private val cacheRevision = AtomicLong(0L)
    private val trimGeneration = AtomicLong(0L)
    private val liveCacheKeys = HashSet<String>()
    private val artworkCache =
        ByteSizeLruCache<String, ImageBitmap>(
            maxBytes = maxCacheBytes,
            maxEntryBytes = maxCacheBytes,
            sizeOf = { DisplayBitmaps.byteCount(it.asAndroidBitmap()) },
        )

    /** Cache keys of the listed files whose last decode gave nothing. Guarded by [cacheLock]. */
    private val undrawableKeys = HashSet<String>()

    /** Cache keys that used their timed retry since they were last drawn or trimmed. Guarded by [cacheLock]. */
    private val retriedKeys = HashSet<String>()

    /** Cache keys currently permitted one retry decode while staying marked undrawable until decode succeeds. */
    private val retryAllowedKeys = HashSet<String>()

    /** Cache keys currently running their timed retry decode so concurrent failures never cancel them. */
    private val inFlightRetries = HashSet<String>()
    private val retryOwner = Mutex()

    /** The [undrawableKeys] that still have their timed retry. */
    private val timedRetries = MutableStateFlow<Set<String>>(emptySet())

    /** Increments on [trimMemory] when failed emoji should be tried again immediately without unmarking them first. */
    private val trimRetryVersion = MutableStateFlow(0L)
    private var loaded = false

    var emoji: CustomEmojiSet by mutableStateOf(CustomEmojiSet.Empty)
        private set

    /** Resident decoded bitmap bytes currently held in the bounded artwork LRU. */
    internal val cachedArtworkBytes: Long
        get() = synchronized(cacheLock) { artworkCache.residentBytes() }

    /** Number of decoded emoji bitmaps currently held in the bounded artwork LRU. */
    internal val cachedArtworkCount: Int
        get() = synchronized(cacheLock) { artworkCache.size() }

    /** Reads and checks the directory once per process without decoding bitmaps up front. */
    suspend fun load() {
        mutex.withLock {
            if (loaded) {
                return
            }
            val entries = withContext(Dispatchers.IO) { scanEntries() }
            publishEntries(entries)
            loaded = true
        }
    }

    /** Stores [bytes] as `:code:`, replacing an emoji of the same code. */
    suspend fun save(
        code: String,
        bytes: ByteArray,
    ): CustomEmojiSaveResult {
        val rejected =
            when {
                code.isEmpty() || sanitizeEmojiCode(code) != code -> CustomEmojiSaveResult.InvalidName
                bytes.size > MAX_BYTES -> CustomEmojiSaveResult.TooLarge
                else -> null
            }
        return rejected ?: mutex.withLock { withContext(Dispatchers.IO) { store(code, bytes) } }
    }

    /** Deletes every file behind [shortcode], including a legacy file a sendable one shadows. */
    suspend fun remove(shortcode: String) {
        mutex.withLock {
            withContext(Dispatchers.IO) {
                val trimmed = shortcode.trim(':')
                val normalizedShortcode = ":$trimmed:"
                var allRemoved = true
                for (file in emojiFilesFor(directory, trimmed)) {
                    if (!file.delete() && file.exists()) allRemoved = false
                }
                val nextEntries =
                    if (loaded && allRemoved) {
                        val remaining = emoji.entries.filterNot { it.shortcode == normalizedShortcode }
                        if (remaining.size == emoji.entries.size) null else remaining
                    } else {
                        scanEntries()
                    }
                if (nextEntries != null) publishEntries(nextEntries)
                loaded = true
            }
        }
    }

    /**
     * Gives each emoji that could not be decoded one more try, once the decoder no longer refuses its file. Each file
     * keeps its own timer so an unrelated failure never postpones an earlier retry. A file that fails again waits for
     * the next [trimMemory], so a broken one neither flickers nor costs a decode every minute.
     */
    suspend fun retryFailedDecodes() {
        retryOwner.withLock {
            coroutineScope {
                val timers = HashMap<String, Job>()
                launch {
                    trimRetryVersion.collect { version ->
                        if (version == 0L) return@collect
                        val entriesToRetry =
                            synchronized(cacheLock) { emoji.entries.filter { it.cacheKey in retryAllowedKeys } }
                        entriesToRetry.forEach { entry ->
                            entry.cacheKey?.let { key -> launch { decodeAndCache(key, entry.file) } }
                        }
                    }
                }
                timedRetries.collect { keys ->
                    cancelStaleRetryTimers(timers, keys) { key -> synchronized(cacheLock) { key in inFlightRetries } }
                    for (key in keys) {
                        if (timers[key]?.isActive != true) {
                            timers[key] =
                                launch {
                                    delay(FAILED_DECODE_RETRY_MS)
                                    val entry =
                                        synchronized(cacheLock) {
                                            val eligible =
                                                key in undrawableKeys &&
                                                    key !in retriedKeys &&
                                                    key !in inFlightRetries
                                            if (eligible) {
                                                inFlightRetries.add(key)
                                                retryAllowedKeys.add(key)
                                                emoji.entries.firstOrNull { it.cacheKey == key }
                                            } else {
                                                null
                                            }
                                        } ?: return@launch
                                    var decodeCompleted = false
                                    try {
                                        decodeAndCache(key, entry.file)
                                        currentCoroutineContext().ensureActive()
                                        decodeCompleted = true
                                    } finally {
                                        synchronized(cacheLock) {
                                            inFlightRetries.remove(key)
                                            if (decodeCompleted) {
                                                if (key in undrawableKeys) retriedKeys.add(key)
                                            } else {
                                                retryAllowedKeys.remove(key)
                                            }
                                            timedRetries.value = undrawableKeys - retriedKeys
                                        }
                                    }
                                }
                        }
                    }
                }
            }
        }
    }

    /**
     * Releases decoded custom-emoji bitmaps to [trim]'s share while preserving saved shortcode metadata. An emoji that
     * could not be decoded is tried again without exposing an undrawable local file to picker or send precedence.
     */
    fun trimMemory(trim: PresentationMemoryTrim) {
        trimGeneration.incrementAndGet()
        val targetBytes = trim.targetBytes(maxCacheBytes)
        synchronized(cacheLock) {
            artworkCache.trimToSize(targetBytes)
            retriedKeys.removeAll(liveCacheKeys)
            val eligible = liveCacheKeys.filter { it in undrawableKeys }
            if (eligible.isNotEmpty()) {
                retryAllowedKeys.addAll(eligible)
                trimRetryVersion.value += 1L
                publishEntries()
            }
        }
    }

    private fun store(
        code: String,
        bytes: ByteArray,
    ): CustomEmojiSaveResult {
        val extension = imageExtension(bytes, domain())
        val clean = extension?.let { sanitizedEmojiBytes(bytes, domain()) }
        if (extension == null || clean == null) return CustomEmojiSaveResult.NotAnImage
        val written =
            try {
                writeEmojiFile(directory, code, extension, clean)
            } catch (_: IOException) {
                null
            }
        if (written != null && written.cleanupComplete && loaded) {
            val shortcode = ":$code:"
            val updated =
                (
                    emoji.entries.filterNot { it.shortcode == shortcode } +
                        createLazyEntry(shortcode, written.file)
                ).sortedBy { it.shortcode }
            publishEntries(updated)
        } else {
            publishEntries(scanEntries())
            loaded = true
        }
        return if (written != null) CustomEmojiSaveResult.Saved else CustomEmojiSaveResult.Failed
    }

    /**
     * An entry for [file] whose artwork decodes on first render, keyed by a fresh revision so a replaced file never
     * reuses stale pixels.
     */
    private fun createLazyEntry(
        shortcode: String,
        file: File,
    ): CustomEmoji {
        val cacheKey = "${file.name}:${cacheRevision.incrementAndGet()}"
        val art =
            EmojiArt.Deferred(
                key = cacheKey,
                peek = { synchronized(cacheLock) { artworkCache.get(cacheKey) } },
                load = { decodeAndCache(cacheKey, file) },
            )
        return CustomEmoji(shortcode, file, art)
    }

    /**
     * Decodes [file] off the main thread and caches it under [cacheKey], unless the entry was replaced or removed
     * meanwhile or a memory trim ran during the decode. The caller still receives the pixels in either case.
     *
     * A decode that gives nothing leaves the entry listed but marks it, so its shortcode is shown instead of a gap. The
     * decoder also gives nothing when it was busy or had to restart, so [retryFailedDecodes] and [trimMemory] lift the
     * mark again.
     */
    private suspend fun decodeAndCache(
        cacheKey: String,
        file: File,
    ): ImageBitmap? {
        synchronized(cacheLock) { artworkCache.get(cacheKey) }?.let { return it }
        val capturedTrimGen = trimGeneration.get()
        return decodeSemaphore.withPermit {
            synchronized(cacheLock) { artworkCache.get(cacheKey) }?.let { return@withPermit it }
            val blocked =
                synchronized(cacheLock) {
                    cacheKey !in liveCacheKeys || (cacheKey in undrawableKeys && !retryAllowedKeys.remove(cacheKey))
                }
            if (blocked) return@withPermit null
            val image =
                withContext(Dispatchers.IO) {
                    val bytes = runCatching { file.readBytes() }.getOrNull() ?: return@withContext null
                    if (bytes.isEmpty() || bytes.size > MAX_BYTES) return@withContext null
                    decodeImage(bytes, domain())
                }
            synchronized(cacheLock) {
                if (cacheKey !in liveCacheKeys) return@withPermit null
                if (image != null && trimGeneration.get() == capturedTrimGen) {
                    artworkCache.put(cacheKey, image)
                }
                // Another copy may have decoded the same file while this one failed.
                val drawn = image ?: artworkCache.get(cacheKey)
                recordDecode(cacheKey, drawn != null)
                drawn
            }
        }
    }

    /** Marks the file behind [cacheKey] when it could not be decoded, or unmarks it. The caller holds [cacheLock]. */
    private fun recordDecode(
        cacheKey: String,
        decoded: Boolean,
    ) {
        retryAllowedKeys.remove(cacheKey)
        if (decoded) retriedKeys.remove(cacheKey)
        val changed = if (decoded) undrawableKeys.remove(cacheKey) else undrawableKeys.add(cacheKey)
        if (changed) publishEntries()
    }

    /** Publishes [entries] with their marks. An entry that is no longer listed loses its artwork and mark. */
    private fun publishEntries(entries: List<CustomEmoji> = emoji.entries) {
        val nextKeys = entries.mapNotNullTo(HashSet(entries.size)) { it.cacheKey }
        // A screen that already read the new store must hear about its first list.
        if (!loaded) Snapshot.notifyObjectsInitialized()
        synchronized(cacheLock) {
            liveCacheKeys.clear()
            liveCacheKeys.addAll(nextKeys)
            for (cachedKey in artworkCache.keysSnapshot()) {
                if (cachedKey !in nextKeys) artworkCache.remove(cachedKey)
            }
            undrawableKeys.retainAll(nextKeys)
            retriedKeys.retainAll(nextKeys)
            retryAllowedKeys.retainAll(nextKeys)
            val undrawable = entries.filter { it.cacheKey in undrawableKeys }.mapTo(HashSet()) { it.shortcode }
            emoji = CustomEmojiSet(entries, undrawable = undrawable)
            timedRetries.value = undrawableKeys - retriedKeys
        }
    }

    /**
     * Every saved emoji file, legacy formats included so they stay visible and removable, checked via header
     * inspection without decoding bitmaps up front. A sendable file sorts ahead of a legacy one with the same code, so
     * the legacy file never shadows it. A file whose inspection got no answer stays listed and its first draw decides,
     * because the directory is read once per process. It never shadows a confirmed image of the same code.
     */
    private fun scanEntries(): List<CustomEmoji> {
        val confirmed = HashMap<String, File>()
        val unanswered = HashMap<String, File>()
        for (file in filesForPresentation(directory)) {
            val code = file.name.substringBeforeLast('.')
            val shortcode = ":$code:"
            val named = code.isNotEmpty() && sanitizeEmojiCode(code) == code
            if (!named || file.length() > MAX_BYTES || shortcode in confirmed) continue
            when (checkEmojiFile(file, domain())) {
                EmojiFileCheck.VALID -> confirmed[shortcode] = file
                EmojiFileCheck.UNANSWERED -> unanswered.putIfAbsent(shortcode, file)
                EmojiFileCheck.REJECTED -> Unit
            }
        }
        return (unanswered + confirmed)
            .map { (shortcode, file) -> createLazyEntry(shortcode, file) }
            .sortedBy { it.shortcode }
    }

    companion object {
        const val MAX_BYTES = 1024 * 1024
        const val DIRECTORY = "emoji"
        internal const val DEFAULT_ARTWORK_CACHE_MAX_BYTES = 8L * 1024L * 1024L
        private const val DECODE_CONCURRENCY = 2

        /** Longer than the decoder refuses a file that failed, or the retry would be refused as well. */
        internal const val FAILED_DECODE_RETRY_MS = MediaDecodePolicy.REFUSAL_TTL_MS + 1_000L

        /** Whether [file] has an emoji image extension, ignoring case like the sender does. */
        fun hasSendableExtension(file: File): Boolean = file.extension.lowercase(Locale.ROOT) in SENDABLE_EXTENSIONS

        /** File extensions of emoji images that can be sent, so every listed emoji is sendable. */
        val SENDABLE_EXTENSIONS = setOf("png", "gif", "webp", "jpg")

        /** Shared display precedence: modern artwork first, then decodable legacy files in name order. */
        internal fun filesForPresentation(directory: File): List<File> =
            directory
                .listFiles()
                .orEmpty()
                .filter { it.isFile && !it.name.startsWith('.') }
                .sortedWith(compareBy({ !hasSendableExtension(it) }, { it.name }))
    }
}

private const val EMOJI_DECODE_PX = 128

/**
 * Emoji artwork downsampled so its longer edge is under twice [EMOJI_DECODE_PX]; null when not an image.
 * Sampling by the longer edge bounds memory for extreme aspect ratios (e.g. 100000x255). The decoding
 * worker serves only [domain].
 */
internal fun decodeEmojiImage(
    bytes: ByteArray,
    domain: dev.ipf.whitenoise.android.media.MediaTrustDomain =
        dev.ipf.whitenoise.android.media.sandbox.MediaTrustScope
            .current(),
): ImageBitmap? =
    decodeSoftwareEmojiBitmap(bytes, domain)
        ?.let(dev.ipf.whitenoise.android.media.DisplayBitmaps::toHardwareForDisplay)
        ?.asImageBitmap()

/**
 * Software `ARGB_8888` counterpart to [decodeEmojiImage] for CPU-drawn surfaces (notification chips and PNG artwork),
 * which cannot draw or compress `Bitmap.Config.HARDWARE` bitmaps.
 */
internal fun decodeSoftwareEmojiBitmap(
    bytes: ByteArray,
    domain: dev.ipf.whitenoise.android.media.MediaTrustDomain =
        dev.ipf.whitenoise.android.media.sandbox.MediaTrustScope
            .current(),
): android.graphics.Bitmap? =
    dev.ipf.whitenoise.android.media.MediaPipeline
        .decodeSampledBitmap(bytes, EMOJI_DECODE_PX, domain = domain)

/** Cancels pending retry timers whose emoji are no longer waiting and not currently decoding. */
private fun cancelStaleRetryTimers(
    timers: MutableMap<String, Job>,
    keys: Set<String>,
    isInFlight: (String) -> Boolean,
) {
    val iterator = timers.entries.iterator()
    while (iterator.hasNext()) {
        val (key, job) = iterator.next()
        if (key !in keys && !isInFlight(key)) {
            job.cancel()
            iterator.remove()
        }
    }
}

/**
 * [bytes] without EXIF, XMP, IPTC or comment metadata, or null when they cannot be cleaned safely: an
 * unrecognized container, or an EXIF orientation that stripping would turn into a sideways image. An
 * animation is cleaned only if it is still an animation afterwards.
 */
internal fun sanitizedEmojiBytes(
    bytes: ByteArray,
    domain: dev.ipf.whitenoise.android.media.MediaTrustDomain =
        dev.ipf.whitenoise.android.media.sandbox.MediaTrustScope
            .current(),
): ByteArray? {
    val pipeline = dev.ipf.whitenoise.android.media.MediaPipeline
    return if (pipeline.imageAnimationStatus(bytes) == dev.ipf.whitenoise.android.media.ImageAnimationStatus.ANIMATED) {
        pipeline.sanitizeAnimatedImageMetadata(bytes, domain)
    } else {
        val orientation = pipeline.readExifOrientation(bytes, domain)
        if (orientation == null || pipeline.exifOrientationRequiresPixelTransform(orientation)) {
            null
        } else {
            pipeline.stripOriginalImageMetadata(bytes)
        }
    }
}
