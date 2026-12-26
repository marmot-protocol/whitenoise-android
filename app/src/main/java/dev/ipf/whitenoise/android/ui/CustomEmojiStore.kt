package dev.ipf.whitenoise.android.ui

import android.content.Context
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.media.ByteSizeLruCache
import dev.ipf.whitenoise.android.media.DisplayBitmaps
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.PresentationMemoryTrim
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodePolicy
import dev.ipf.whitenoise.android.media.sandbox.MediaTrustScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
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

    /** The [undrawableKeys] that still have their timed retry. */
    private val timedRetries = MutableStateFlow<Set<String>>(emptySet())
    private var loaded = false

    var emoji: CustomEmojiSet by mutableStateOf(CustomEmojiSet.Empty)
        private set

    /** Resident decoded bitmap bytes currently held in the bounded artwork LRU. */
    internal val cachedArtworkBytes: Long
        get() = synchronized(cacheLock) { artworkCache.residentBytes() }

    /** Number of decoded emoji bitmaps currently held in the bounded artwork LRU. */
    internal val cachedArtworkCount: Int
        get() = synchronized(cacheLock) { artworkCache.size() }

    /** Reads and validates the directory once per process without decoding bitmaps up front. */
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
        coroutineScope {
            val timers = HashMap<String, Job>()
            timedRetries.collect { keys ->
                val iterator = timers.entries.iterator()
                while (iterator.hasNext()) {
                    val (key, job) = iterator.next()
                    if (key !in keys) {
                        job.cancel()
                        iterator.remove()
                    }
                }
                for (key in keys) {
                    if (key !in timers) {
                        timers[key] =
                            launch {
                                delay(FAILED_DECODE_RETRY_MS)
                                synchronized(cacheLock) {
                                    if (key in undrawableKeys && key !in retriedKeys) {
                                        retriedKeys.add(key)
                                        undrawableKeys.remove(key)
                                        publishEntries()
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
     * could not be decoded is tried again the next time it is drawn.
     */
    fun trimMemory(trim: PresentationMemoryTrim) {
        trimGeneration.incrementAndGet()
        val targetBytes = trim.targetBytes(maxCacheBytes)
        synchronized(cacheLock) {
            artworkCache.trimToSize(targetBytes)
            retriedKeys.removeAll(liveCacheKeys)
            if (undrawableKeys.removeAll(liveCacheKeys)) publishEntries()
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
            val blocked = synchronized(cacheLock) { cacheKey !in liveCacheKeys || cacheKey in undrawableKeys }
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
            val undrawable = entries.filter { it.cacheKey in undrawableKeys }.mapTo(HashSet()) { it.shortcode }
            emoji = CustomEmojiSet(entries, undrawable = undrawable)
            timedRetries.value = undrawableKeys - retriedKeys
        }
    }

    /**
     * Every valid emoji file, legacy formats included so they stay visible and removable, validated via header
     * inspection without decoding bitmaps up front. A sendable file sorts ahead of a legacy one with the same code, so
     * the legacy file never shadows it.
     */
    private fun scanEntries(): List<CustomEmoji> {
        val seenShortcodes = HashSet<String>()
        return filesForPresentation(directory)
            .mapNotNull { file ->
                val code = file.name.substringBeforeLast('.')
                if (code.isEmpty() || sanitizeEmojiCode(code) != code || file.length() > MAX_BYTES) {
                    return@mapNotNull null
                }
                val shortcode = ":$code:"
                if (shortcode in seenShortcodes) return@mapNotNull null
                if (!isValidEmojiFile(file, domain())) return@mapNotNull null
                seenShortcodes.add(shortcode)
                createLazyEntry(shortcode, file)
            }.sortedBy { it.shortcode }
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

/**
 * The domain of the device's own custom-emoji files: [dev.ipf.whitenoise.android.media.MediaTrustDomain.Local]
 * of the active account. The store is device-wide, so every account's user already holds these files.
 */
internal fun customEmojiDomain(context: android.content.Context): dev.ipf.whitenoise.android.media.MediaTrustDomain {
    val app = context.applicationContext as? dev.ipf.whitenoise.android.WhiteNoiseApplication
    return dev.ipf.whitenoise.android.media.MediaTrustDomain
        .local(app?.initializedAppState()?.activeAccountRef)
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

/** Validates an emoji file's image header and source bounds in [domain] without allocating a decoded bitmap. */
private fun isValidEmojiFile(
    file: File,
    domain: MediaTrustDomain,
): Boolean {
    val bytes = runCatching { file.readBytes() }.getOrNull() ?: return false
    if (bytes.isEmpty() || bytes.size > CustomEmojiStore.MAX_BYTES) return false
    val info = MediaTrustScope.within(domain) { IsolatedMediaDecoder.inspect(bytes) } ?: return false
    return MediaDecodePolicy.sourceAllowed(info.width, info.height)
}

/** The installed emoji file, and whether every superseded file for the same code was deleted. */
private data class EmojiWriteOutcome(
    val file: File,
    val cleanupComplete: Boolean,
)

/** Atomically writes [bytes] to `<code>.<extension>` in [directory] and deletes superseded files for [code]. */
private fun writeEmojiFile(
    directory: File,
    code: String,
    extension: String,
    bytes: ByteArray,
): EmojiWriteOutcome {
    if (!directory.isDirectory && !directory.mkdirs()) {
        throw IOException("cannot create $directory")
    }
    val staged = File(directory, ".$code.tmp")
    staged.writeBytes(bytes)

    // Install first so a failed rename keeps the previous emoji.
    val target = File(directory, "$code.$extension")
    val previous = emojiFilesFor(directory, code).filter { it != target }
    if (!staged.renameTo(target)) {
        staged.delete()
        throw IOException("cannot store $code")
    }
    var cleanupComplete = true
    for (file in previous) {
        if (!file.delete() && file.exists()) cleanupComplete = false
    }
    return EmojiWriteOutcome(target, cleanupComplete)
}

/** Lists every file in [directory] whose filename stem matches [code]. */
private fun emojiFilesFor(
    directory: File,
    code: String,
): List<File> {
    val files = directory.listFiles().orEmpty()
    return files.filter { it.isFile && it.nameWithoutExtension == code }
}

/** File extension for a decodable image, from its content rather than its name, inspected in [domain]. */
private fun imageExtension(
    bytes: ByteArray,
    domain: MediaTrustDomain,
): String? {
    val info = MediaTrustScope.within(domain) { IsolatedMediaDecoder.inspect(bytes) } ?: return null
    if (!MediaDecodePolicy.sourceAllowed(info.width, info.height)) return null
    return when (info.mime) {
        "image/png" -> "png"
        "image/gif" -> "gif"
        "image/webp" -> "webp"
        "image/jpeg" -> "jpg"
        // Other decodable formats cannot be sent as emoji, so they are refused instead of kept as literal-only.
        else -> null
    }
}

/** The process-wide store, loaded on first use. While shown, it gives failed emoji their timed retry. */
@Composable
internal fun rememberCustomEmojiStore(context: Context = LocalContext.current): CustomEmojiStore {
    val application = context.applicationContext as WhiteNoiseApplication
    val store = remember(application) { application.customEmojiStore }
    LaunchedEffect(store) {
        store.load()
        store.retryFailedDecodes()
    }
    return store
}
