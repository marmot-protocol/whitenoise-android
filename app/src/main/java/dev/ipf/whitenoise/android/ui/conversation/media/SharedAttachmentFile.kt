package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import dev.ipf.whitenoise.android.media.HandedOutAttachment
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.SharedAttachmentLinks
import dev.ipf.whitenoise.android.media.sharedPlaintextPrefix
import java.io.File
import java.io.IOException
import java.security.SecureRandom

private const val NAME_TOKEN_BYTES = 32
private const val MAX_SHARE_EXTENSION_LENGTH = 12
private val nameRandom = SecureRandom()

/**
 * Creates an empty shared-cache file for one outbound attachment copy. Its [SecureRandom] token means that only an app
 * that received the link can name the file, which is what a later share back into this app relies on.
 */
internal fun createSharedAttachmentFile(
    context: Context,
    accountRef: String,
    kind: String,
    fileName: String,
): File {
    val directory = File(context.cacheDir, MediaCacheDirs.SHARED).apply { mkdirs() }
    check(directory.isDirectory) { "Unable to create outbound share cache" }
    val token = ByteArray(NAME_TOKEN_BYTES).also(nameRandom::nextBytes).joinToString("") { "%02x".format(it) }
    val prefix = sharedPlaintextPrefix(context, accountRef)
    val file = File(directory, "$prefix${kind}_$token${sharedPlaintextSuffix(fileName)}")
    if (!file.createNewFile()) throw IOException("shared attachment name already exists")
    return file
}

/** The link to a share copy, which receivers see as [fileName]. It is recorded so the attachment can come back. */
internal fun sharedAttachmentUri(
    context: Context,
    file: File,
    fileName: String,
    mediaType: String,
): Uri =
    FileProvider
        .getUriForFile(context, "${context.packageName}.fileprovider", file, fileName)
        .also { SharedAttachmentLinks.record(it, HandedOutAttachment(file, fileName, mediaType)) }

/** Keeps staging names below the filesystem limit while FileProvider supplies the original display name. */
internal fun sharedPlaintextSuffix(displayName: String): String {
    val extension = displayName.substringAfterLast('.', "")
    val safeExtension =
        extension.length in 1..MAX_SHARE_EXTENSION_LENGTH &&
            extension.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }
    return if (safeExtension) ".$extension" else ".bin"
}
