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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Locale

/**
 * One user-defined emoji: `:code:`, the file it lives in, and its decoded artwork. A file saved by an
 * earlier version in a format that cannot be sent (`<code>.img`) is not [sendable]: it still renders
 * and can be removed, but it is never offered for composing and never uploaded.
 */
@Immutable
internal class CustomEmoji(
    val shortcode: String,
    val file: File,
    val image: ImageBitmap,
) {
    val art = EmojiArt.Decoded(image)

    /** Whether the file has an extension the sender can upload. */
    val sendable: Boolean = CustomEmojiStore.hasSendableExtension(file)
}

/** The user's emoji in shortcode order. */
@Immutable
internal class CustomEmojiSet(
    val entries: List<CustomEmoji>,
    val installed: InstalledEmojiPicker? = null,
    val conversation: ConversationEmojiPicker? = null,
) {
    private val byShortcode = entries.associateBy { it.shortcode }

    /** The emoji that can be composed and sent, leaving out render-only legacy files. */
    val sendable: List<CustomEmoji> = entries.filter { it.sendable }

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
        if (entries.isEmpty()) {
            EmojiShortcodes.builtinInlineContent
        } else {
            buildMap(EmojiShortcodes.builtinInlineContent.size + this@CustomEmojiSet.entries.size * 2) {
                putAll(EmojiShortcodes.builtinInlineContent)
                for (emoji in this@CustomEmojiSet.entries) {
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
    /** The domain whose worker decodes the device's own emoji files, read at each decode. */
    private val domain: () -> dev.ipf.whitenoise.android.media.MediaTrustDomain = {
        dev.ipf.whitenoise.android.media.MediaTrustDomain.Unique
    },
) {
    private val mutex = Mutex()
    private var loaded = false

    var emoji: CustomEmojiSet by mutableStateOf(CustomEmojiSet.Empty)
        private set

    /** Reads the directory once per process. */
    suspend fun load() {
        mutex.withLock {
            if (loaded) {
                return
            }
            emoji = withContext(Dispatchers.IO) { scan() }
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
                for (file in filesFor(trimmed)) {
                    if (!file.delete() && file.exists()) allRemoved = false
                }
                emoji =
                    if (loaded && allRemoved) {
                        val remaining = emoji.entries.filterNot { it.shortcode == normalizedShortcode }
                        if (remaining.size == emoji.entries.size) emoji else CustomEmojiSet(remaining)
                    } else {
                        scan()
                    }
                loaded = true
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
                write(code, extension, clean)
            } catch (_: IOException) {
                null
            }
        if (written != null && written.cleanupComplete && loaded) {
            val decoded = decodeEmojiImage(clean, domain())
            emoji =
                if (decoded != null) {
                    val shortcode = ":$code:"
                    val updated =
                        (
                            emoji.entries.filterNot { it.shortcode == shortcode } +
                                CustomEmoji(shortcode, written.file, decoded)
                        ).sortedBy { it.shortcode }
                    CustomEmojiSet(updated)
                } else {
                    scan()
                }
        } else {
            emoji = scan()
            loaded = true
        }
        return if (written != null) CustomEmojiSaveResult.Saved else CustomEmojiSaveResult.Failed
    }

    private data class WriteOutcome(
        val file: File,
        val cleanupComplete: Boolean,
    )

    private fun write(
        code: String,
        extension: String,
        bytes: ByteArray,
    ): WriteOutcome {
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw IOException("cannot create $directory")
        }
        val staged = File(directory, ".$code.tmp")
        staged.writeBytes(bytes)

        // Install first so a failed rename keeps the previous emoji.
        val target = File(directory, "$code.$extension")
        val previous = filesFor(code).filter { it != target }
        if (!staged.renameTo(target)) {
            staged.delete()
            throw IOException("cannot store $code")
        }
        var cleanupComplete = true
        for (file in previous) {
            if (!file.delete() && file.exists()) cleanupComplete = false
        }
        return WriteOutcome(target, cleanupComplete)
    }

    private fun filesFor(code: String): List<File> {
        val files = directory.listFiles().orEmpty()
        return files.filter { it.isFile && it.nameWithoutExtension == code }
    }

    /**
     * Every decodable emoji file, legacy formats included so they stay visible and removable. A sendable
     * file sorts ahead of a legacy one with the same code, so the legacy file never shadows it.
     */
    private fun scan(): CustomEmojiSet {
        val seenShortcodes = HashSet<String>()
        val entries =
            filesForPresentation(directory)
                .mapNotNull { file ->
                    val code = file.name.substringBeforeLast('.')
                    if (code.isEmpty() || sanitizeEmojiCode(code) != code || file.length() > MAX_BYTES) {
                        return@mapNotNull null
                    }
                    val shortcode = ":$code:"
                    if (shortcode in seenShortcodes) return@mapNotNull null
                    val image = decodeEmojiImage(file.readBytes(), domain()) ?: return@mapNotNull null
                    seenShortcodes.add(shortcode)
                    CustomEmoji(shortcode, file, image)
                }.sortedBy { it.shortcode }
        return CustomEmojiSet(entries)
    }

    companion object {
        const val MAX_BYTES = 1024 * 1024
        const val DIRECTORY = "emoji"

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

/** File extension for a decodable image, from its content rather than its name, inspected in [domain]. */
private fun imageExtension(
    bytes: ByteArray,
    domain: dev.ipf.whitenoise.android.media.MediaTrustDomain,
): String? {
    val info =
        dev.ipf.whitenoise.android.media.sandbox.MediaTrustScope.within(domain) {
            dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
                .inspect(bytes)
        } ?: return null
    return when (info.mime) {
        "image/png" -> "png"
        "image/gif" -> "gif"
        "image/webp" -> "webp"
        "image/jpeg" -> "jpg"
        // Other decodable formats cannot be sent as emoji, so they are refused instead of kept as literal-only.
        else -> null
    }
}

/** The process-wide store, loaded on first use. */
@Composable
internal fun rememberCustomEmojiStore(context: Context = LocalContext.current): CustomEmojiStore {
    val application = context.applicationContext as WhiteNoiseApplication
    val store = remember(application) { application.customEmojiStore }
    LaunchedEffect(store) {
        store.load()
    }
    return store
}
