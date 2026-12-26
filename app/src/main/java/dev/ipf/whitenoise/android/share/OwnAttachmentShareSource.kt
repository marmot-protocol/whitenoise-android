package dev.ipf.whitenoise.android.share

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import dev.ipf.whitenoise.android.media.AttachmentHandoffProvider
import dev.ipf.whitenoise.android.media.AttachmentPlaintextCache
import dev.ipf.whitenoise.android.media.HandoffProviderLookup
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.attachmentHandoffAccountsRoot
import dev.ipf.whitenoise.android.media.attachmentHandoffAuthority
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale

/** FileProvider adds this parameter when a share names its file. */
private const val DISPLAY_NAME_PARAMETER = "displayName"
private const val COPY_KIND_GROUP = 1
private const val COPY_EXTENSION_GROUP = 2

/**
 * Names given to attachment copies handed to other apps. Each carries a digest over a per-process random value or a
 * random number, so only an app that received the URI can name the file. QR cards, drafts and other files in the same
 * directory do not match.
 */
private val SHARED_ATTACHMENT_NAME =
    Regex(
        """^account_[0-9a-f]{64}_(?:(document)_[0-9a-f]{64}(?:_verified)?|(?:message|share)_-?\d+)""" +
            """\.([A-Za-z0-9]{1,16})$""",
    )

/**
 * Admits a chat attachment that White Noise handed to another app and that app now shares back, such as a PDF opened
 * from a chat in an external viewer. The viewer forwards our own provider URI, which the importer otherwise rejects.
 *
 * Trust rests on the URI itself: both kinds name an unguessable token or file that only a recipient of the attachment
 * knows, and that app could already read the same bytes. A URI therefore works more than once, so one file can go to
 * several chats. It stops working when the attachment does: message removal, account wipe and eviction drop the
 * handoff entry or the copy. Every other URI on our providers stays rejected.
 */
internal fun ownAttachmentShareSource(
    context: Context,
    uri: Uri,
): TrustedShareSource? = handoffShareSource(context, uri) ?: sharedCopySource(context, uri)

/** Resolves a live MDK handoff through the same checks its provider applies before serving it. */
private fun handoffShareSource(
    context: Context,
    uri: Uri,
): TrustedShareSource? {
    val lookup =
        AttachmentHandoffProvider.registryOverride.resolveForProvider(
            attachmentHandoffAuthority(context),
            uri,
            AttachmentHandoffProvider.allowedRootOverride ?: attachmentHandoffAccountsRoot(context),
        )
    val entry = (lookup as? HandoffProviderLookup.Valid)?.entry ?: return null
    return attachmentSource(entry.canonicalFile, entry.displayName, entry.verifiedMime)
        ?.takeIf { it.size == entry.byteCount }
}

/** Resolves a FileProvider attachment copy, used when MDK held no body to hand off, such as a file still sending. */
@Suppress("ReturnCount") // Each provenance and confinement guard fails closed on its own.
private fun sharedCopySource(
    context: Context,
    uri: Uri,
): TrustedShareSource? {
    if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority != "${context.packageName}.fileprovider") {
        return null
    }
    if (uri.encodedFragment != null || uri.queryParameterNames.any { it != DISPLAY_NAME_PARAMETER }) return null
    val name = uri.pathSegments.takeIf { it.size == 2 && it[0] == MediaCacheDirs.SHARED }?.get(1) ?: return null
    val match = SHARED_ATTACHMENT_NAME.matchEntire(name) ?: return null
    val file = File(File(context.cacheDir, MediaCacheDirs.SHARED), name)
    if (AttachmentPlaintextCache.isRetired(file)) return null
    val extension = match.groupValues[COPY_EXTENSION_GROUP]
    // The generated name holds an account tag, so it must never become the name recipients see.
    val fallbackName = "${match.groupValues[COPY_KIND_GROUP].ifEmpty { "attachment" }}.$extension"
    val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension.lowercase(Locale.ROOT)).orEmpty()
    return attachmentSource(file, uri.getQueryParameter(DISPLAY_NAME_PARAMETER) ?: fallbackName, mime)
}

/** Reads [file] directly, never following a link in its place. */
private fun attachmentSource(
    file: File,
    name: String,
    mime: String,
): TrustedShareSource? {
    val path = file.toPath()
    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null
    return TrustedShareSource(
        name = name,
        mime = mime,
        size = file.length(),
        sha256 = null,
        open = { Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS) },
    )
}
