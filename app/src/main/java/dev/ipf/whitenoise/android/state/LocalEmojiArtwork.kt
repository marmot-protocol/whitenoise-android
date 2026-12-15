package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.core.Nip30Emoji
import dev.ipf.whitenoise.android.ui.CustomEmojiStore
import dev.ipf.whitenoise.android.ui.EmojiShortcodes
import dev.ipf.whitenoise.android.ui.sanitizedEmojiBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.Locale

/** Original emoji artwork prepared for upload with its filename and media metadata. */
class LocalEmojiArtwork(
    val shortcode: String,
    val fileName: String,
    val mediaType: String,
    val bytes: ByteArray,
    val dim: String? = null,
    val thumbhash: String? = null,
) {
    /** Lowercase hex SHA-256 of the image bytes, the identity of an upload. */
    val sha256: String by lazy {
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}

// Keep the aggregate at the existing per-message artwork bound even with larger installed images.
internal const val EMOJI_SEND_MAX_BYTES = 67_108_864uL

internal val EMOJI_MEDIA_TYPES =
    mapOf("png" to "image/png", "gif" to "image/gif", "webp" to "image/webp", "jpg" to "image/jpeg")

/**
 * The user's emoji files for [shortcodes] in [directory], in the order asked. A shortcode without
 * a readable, supported, sendable image file is left out, so it stays literal text instead of
 * failing a send. When several sendable files share a code, the first by name that is within
 * [CustomEmojiStore.MAX_BYTES] and readable wins, the same fall-through the picker applies.
 */
internal fun readLocalEmojiArtwork(
    directory: File,
    shortcodes: List<String>,
): List<LocalEmojiArtwork> {
    // The same extension rule as the picker, so a legacy party.img can never shadow party.png.
    val files =
        directory
            .listFiles()
            .orEmpty()
            .filter { it.isFile && !it.name.startsWith('.') && CustomEmojiStore.hasSendableExtension(it) }
            .sortedBy { it.name }
    return shortcodes.mapNotNull { shortcode ->
        if (!Nip30Emoji.isSendable(shortcode)) return@mapNotNull null
        val code = shortcode.trim(':')
        files
            .filter { it.nameWithoutExtension == code && it.length() <= CustomEmojiStore.MAX_BYTES }
            .firstNotNullOfOrNull { file -> readEmojiFile(shortcode, file) }
    }
}

/** [file] as sendable artwork for [shortcode], or null when its type is unknown or it cannot be read. */
private fun readEmojiFile(
    shortcode: String,
    file: File,
): LocalEmojiArtwork? {
    val mediaType = EMOJI_MEDIA_TYPES[file.extension.lowercase(Locale.ROOT)]
    val bytes = if (mediaType == null) null else runCatching { file.readBytes() }.getOrNull()
    // Files stored before import sanitized them are cleaned here; one that cannot be cleaned is not sent.
    val clean = bytes?.let(::sanitizedEmojiBytes)
    return if (mediaType == null || clean == null) null else LocalEmojiArtwork(shortcode, file.name, mediaType, clean)
}

/** Resolves bundled, device-local and MDK-installed artwork for the captured sending account. */
internal suspend fun WhiteNoiseAppState.emojiArtworkIn(
    account: String,
    text: String,
): List<LocalEmojiArtwork> {
    val shortcodes = Nip30Emoji.shortcodesIn(text)
    if (shortcodes.isEmpty()) return emptyList()
    val local =
        withContext(Dispatchers.IO) {
            val bundled = readBuiltinEmojiArtwork(appContext, shortcodes).associateBy { it.shortcode }
            val deviceLocal = readLocalEmojiArtwork(File(appContext.filesDir, CustomEmojiStore.DIRECTORY), shortcodes)
            (deviceLocal.associateBy { it.shortcode } + bundled).values.toList()
        }.associateBy { it.shortcode }
    val missing = shortcodes.filter { it !in local && it !in EmojiShortcodes.builtins }
    return if (missing.isEmpty()) {
        shortcodes.mapNotNull(local::get)
    } else {
        marmotIo {
            val installed = installedEmojiByCode(installedCustomEmoji(account))
            val resolved = shortcodes.filter { it in local || it in installed }
            val bytes =
                resolved.sumOf { code -> local[code]?.bytes?.size?.toULong() ?: installed.getValue(code).byteLen }
            if (resolved.size > Nip30Emoji.MAX_TAGS || bytes > EMOJI_SEND_MAX_BYTES) {
                throw EmojiSendLimitException("too much custom emoji artwork for one message")
            }
            resolved.map { code ->
                local[code] ?: readInstalledEmojiArtwork(account, code, installed.getValue(code))
            }
        }
    }
}

/**
 * Composer messages and replies carry artwork unless a test or host injects its own text publisher.
 */
internal fun emojiSendApplies(customPublisherInjected: Boolean): Boolean = !customPublisherInjected

/** The emoji send would exceed MDK's tag limits, so nothing was uploaded or sent. */
internal class EmojiSendLimitException(
    message: String,
) : IllegalArgumentException(message)

/**
 * The artwork lookup or upload stage of a custom-emoji send failed, so nothing was published. Wrapping
 * the cause keeps a connection reset there from being read as an uncertain delivery, since it is a
 * definite failure the user can retry.
 */
internal class EmojiUploadFailure(
    cause: Throwable,
) : Exception("emoji upload failed before publication", cause)

/**
 * MDK refused the uploaded references, usually because the chat moved to a new epoch between upload
 * and send. Nothing was published, and a new send re-encrypts the images.
 */
internal class EmojiChatChangedException(
    cause: Throwable,
) : Exception("the chat changed while sending", cause)

/**
 * The artwork one composer send carries, looked up on its first attempt and reused by its retries.
 * [value] stays null until a lookup succeeds, so a failed lookup is retried like an upload stage.
 */
internal class SendEmojiArtwork(
    private val lookup: suspend () -> List<LocalEmojiArtwork>,
) {
    var value: List<LocalEmojiArtwork>? = null
        private set

    /** The resolved artwork, running [lookup] only until it first succeeds. */
    suspend fun resolve(): List<LocalEmojiArtwork> = value ?: lookup().also { value = it }
}

/**
 * A received emoji original could not be read because the connection was lost. Nothing was published, so the send
 * retries its lookup instead of dropping the artwork, whatever the underlying error's text says.
 */
internal class EmojiArtworkConnectionLost(
    cause: Throwable,
) : Exception("emoji artwork read lost its connection", cause)

/** A received emoji original whose bytes differ from the digest its message named; it is never sent. */
internal class ReceivedEmojiMismatchException : IllegalStateException("emoji plaintext hash mismatch")

/** Whether [throwable] is an upload-stage failure that a connectivity recovery can retry without duplicating. */
internal fun isRetryableEmojiUploadFailure(throwable: Throwable): Boolean {
    val chain = generateSequence(throwable) { it.cause }
    return chain.any { it is EmojiUploadFailure } &&
        (chain.any { it is EmojiArtworkConnectionLost } || isConnectivityFailure(throwable))
}

/** Whether [throwable] or one of its causes reads as lost connectivity, which a later attempt may clear. */
internal fun isConnectivityFailure(throwable: Throwable): Boolean {
    val chain = generateSequence(throwable) { it.cause }.toList()
    val text = chain.joinToString("\n") { "${it.javaClass.simpleName} ${it.message}" }.lowercase(Locale.ROOT)
    return chain.any { it is MarmotKitException.TransportClosed } ||
        listOf("connection", "timed out", "timeout", "no relay", "network", "unreachable").any(text::contains)
}

/**
 * Whether [throwable] says MDK rejected a media reference, for any media kind, because of its epoch, either stale
 * (`MediaReferenceStaleEpoch`) or unsettled (`MediaReferenceEpochUnsettled`). Other rejections, such as locator
 * policy, arrive as `InvalidMediaReference`; they are not epoch problems and are not retried.
 */
internal fun isStaleMediaReferenceEpoch(throwable: Throwable): Boolean =
    generateSequence(throwable) { it.cause }.any {
        it is MarmotKitException.MediaReferenceStaleEpoch || it is MarmotKitException.MediaReferenceEpochUnsettled
    }
