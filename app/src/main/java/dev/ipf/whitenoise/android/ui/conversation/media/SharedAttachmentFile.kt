package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.webkit.MimeTypeMap
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.sharedPlaintextPrefix
import java.io.File
import java.io.IOException
import java.security.SecureRandom

private const val NAME_TOKEN_BYTES = 32
private const val DOCUMENT_COPY_GROUP = 1
private const val EXTENSION_GROUP = 2
private const val MAX_SHARE_EXTENSION_LENGTH = 12
private val nameRandom = SecureRandom()

/** Which share action made an attachment copy; [tag] is the matching part of its generated name. */
internal enum class SharedAttachmentKind(
    val tag: String,
) {
    Message("message"),
    Video("share"),
}

/**
 * Names of attachment copies handed to other apps. The digest of a document copy covers a per-process random value,
 * and the token of a shared copy comes from [SecureRandom], so only an app that received the URI can name the file.
 * QR cards, drafts and other files in the same directory do not match.
 */
private val sharedAttachmentName =
    Regex(
        "^account_[0-9a-f]{64}_(?:(document)_[0-9a-f]{64}(?:_verified)?|" +
            "(?:${SharedAttachmentKind.entries.joinToString("|") { it.tag }})_[0-9a-f]{64})\\.([^.]+)$",
    )

/**
 * Creates an empty shared-cache file for one outbound attachment copy. Its extension comes from
 * [sharedCopyExtension], so FileProvider and a later share back into this app see the type it was sent with.
 */
internal fun createSharedAttachmentFile(
    context: Context,
    accountRef: String,
    kind: SharedAttachmentKind,
    fileName: String,
    mediaType: String,
): File {
    val directory = File(context.cacheDir, MediaCacheDirs.SHARED).apply { mkdirs() }
    check(directory.isDirectory) { "Unable to create outbound share cache" }
    val token = ByteArray(NAME_TOKEN_BYTES).also(nameRandom::nextBytes).joinToString("") { "%02x".format(it) }
    val extension = sharedCopyExtension(fileName, mediaType)
    val file = File(directory, "${sharedPlaintextPrefix(context, accountRef)}${kind.tag}_$token.$extension")
    if (!file.createNewFile()) throw IOException("shared attachment name already exists")
    return file
}

/**
 * The extension that makes FileProvider report [mediaType]. [documentHandoffExtension] keeps the name's extension
 * for active content, which an opened copy later replaces with text, and for a type Android has no extension for.
 * A share copy has no such later step, so a PDF named `scan.svg` would be reported, and shared back, as an image.
 */
private fun sharedCopyExtension(
    fileName: String,
    mediaType: String,
): String {
    val extension = documentHandoffExtension(fileName, mediaType)
    val declared = normalizeDocumentMime(mediaType)
    val reported = platformMimeForExtension(extension)?.let(::normalizeDocumentMime)
    val untyped = reported == null || declared == GENERIC_BINARY_MIME
    if (untyped || handlingOf(reported.orEmpty()) == handlingOf(declared)) return extension
    return MimeTypeMap
        .getSingleton()
        .getExtensionFromMimeType(declared)
        ?.takeIf(::isDocumentExtension)
        ?: "bin"
}

/** How a receiver treats [mime]: as an image, a video, audio or a document, and whether it may run content. */
private fun handlingOf(mime: String): Pair<String, Boolean> {
    val family = mime.substringBefore('/').takeIf { it in setOf("image", "video", "audio") } ?: "document"
    return family to isActiveContentMime(mime)
}

/** The parts of a generated copy name that a share back into this app needs. */
internal data class SharedAttachmentCopyName(
    val extension: String,
    /** Shown when the URI names no file. The generated name holds an account tag, so recipients must not see it. */
    val neutralName: String,
)

/** Parses [name] only when one of this app's attachment producers could have generated it. */
internal fun sharedAttachmentCopyName(name: String): SharedAttachmentCopyName? {
    val match = sharedAttachmentName.matchEntire(name) ?: return null
    val extension = match.groupValues[EXTENSION_GROUP].takeIf(::isDocumentExtension) ?: return null
    val stem = match.groupValues[DOCUMENT_COPY_GROUP].ifEmpty { "attachment" }
    return SharedAttachmentCopyName(extension, "$stem.$extension")
}

/** Keeps staging names below the filesystem limit while FileProvider supplies the original display name. */
internal fun sharedPlaintextSuffix(displayName: String): String {
    val extension = displayName.substringAfterLast('.', "")
    val safeExtension =
        extension.length in 1..MAX_SHARE_EXTENSION_LENGTH &&
            extension.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }
    return if (safeExtension) ".$extension" else ".bin"
}
