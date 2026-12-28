package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.net.Uri
import dev.ipf.marmotkit.AttachmentDeclaredMatchFfi
import dev.ipf.marmotkit.AttachmentKindFfi
import dev.ipf.marmotkit.AttachmentLocalAssetFfi
import dev.ipf.marmotkit.AttachmentOpenClassFfi
import dev.ipf.marmotkit.AttachmentVerificationFfi
import dev.ipf.whitenoise.android.media.AttachmentCachePublication
import dev.ipf.whitenoise.android.media.HandedOutAttachment
import dev.ipf.whitenoise.android.media.SharedAttachmentLinks
import dev.ipf.whitenoise.android.media.exportFileName
import dev.ipf.whitenoise.android.media.exportMime
import dev.ipf.whitenoise.android.media.verifiedMime
import dev.ipf.whitenoise.android.state.OwnedAttachmentHandoff
import java.io.File

/**
 * Carries the original native verdict to Save and Open, including a delayed installer permission return.
 * Only a non-sensitive, generated path goes on disk. The sender's name is never a path component.
 */
internal open class VerifiedDocument(
    file: File,
    val verification: AttachmentVerificationFfi,
) : File(file.path)

/**
 * Verified MDK attachment handoff lease carried through external open, confirmation, and installer flows
 * without copying plaintext into `shared_media/`.
 */
internal class AttachmentHandoffFile(
    val handoff: OwnedAttachmentHandoff,
) : VerifiedDocument(handoff.file, handoff.verification)

/** Releases an undispatched handoff lease when an open flow exits before external activity launch. */
internal fun File?.releaseHandoffIfUndispatched() {
    (this as? AttachmentHandoffFile)?.handoff?.releaseIfUndispatched()
}

/** Validates either a live MDK handoff lease (including empty files) or a legacy shared-cache file. */
internal fun validatedOpenAttachmentSource(source: File): File? =
    if (source is AttachmentHandoffFile) {
        source.takeIf { it.handoff.isActive() && it.isFile && it.length() == it.handoff.byteCount }
    } else {
        validatedAttachmentCacheFile(source)
    }

/**
 * Resolves the opaque-token handoff provider URI for leases or the legacy FileProvider URI for fallbacks. A fallback
 * link is recorded with the attachment's own [fileName] and [mediaType], which can differ from the generated file name
 * and the type the viewer is launched with, so the attachment comes back as it was sent.
 */
internal fun openAttachmentContentUri(
    context: Context,
    source: File,
    fileName: String,
    mediaType: String,
): Uri? =
    if (source is AttachmentHandoffFile) {
        source.handoff.uri.takeIf { source.handoff.isActive() }
    } else {
        fileProviderUri(context.applicationContext, source).also { uri ->
            val verification = source.documentVerification
            val name = verification?.exportFileName ?: fileName
            SharedAttachmentLinks.record(uri, HandedOutAttachment(source, name, verification?.exportMime ?: mediaType))
        }
    }

/** Transfers handoff lease ownership to the coordinator once external launch succeeds. */
internal fun markOpenAttachmentDispatched(
    source: File,
    result: OpenAttachmentResult,
) {
    if (result == OpenAttachmentResult.Opened && source is AttachmentHandoffFile) {
        source.handoff.markDispatched()
    }
}

/** Verifies [source] is a ZIP archive containing a binary AndroidManifest.xml with matching declared size. */
internal fun isValidAndroidPackageArchive(source: File): Boolean =
    runCatching {
        java.util.zip.ZipFile(source).use { archive ->
            val manifest = archive.getEntry("AndroidManifest.xml")?.takeUnless { it.isDirectory } ?: return@use false
            val header = ByteArray(ANDROID_BINARY_XML_HEADER_BYTES)
            java.io.DataInputStream(archive.getInputStream(manifest)).use { input ->
                input.readFully(header)
            }
            val declaredSize =
                (header[4].toLong() and 0xffL) or
                    ((header[5].toLong() and 0xffL) shl 8) or
                    ((header[6].toLong() and 0xffL) shl 16) or
                    ((header[7].toLong() and 0xffL) shl 24)
            header[0] == 0x03.toByte() &&
                header[1] == 0x00.toByte() &&
                header[2] == 0x08.toByte() &&
                header[ANDROID_BINARY_XML_VERSION_HIGH_INDEX] == 0x00.toByte() &&
                declaredSize == manifest.size
        }
    }.getOrDefault(false)

private const val ANDROID_BINARY_XML_HEADER_BYTES = 8
private const val ANDROID_BINARY_XML_VERSION_HIGH_INDEX = 3

/** Uses the native extension even when the sender named the file for another application. */
internal fun File.forVerifiedDocument(verification: AttachmentVerificationFfi?): File {
    if (verification == null) return this
    val proposed = documentHandoffExtension(verification.fileName, verification.verifiedMime)
    val extension = inertDocumentExtension(proposed, verification.verifiedMime)
    return VerifiedDocument(File(parentFile, "${nameWithoutExtension}_verified.$extension"), verification)
}

/** Raw File values represent pending Android sources without an MDK origin. */
internal val File.documentVerification: AttachmentVerificationFfi?
    get() = (this as? VerifiedDocument)?.verification

/**
 * Android only opens verified media or documents. Archives, unrecognized content and risky files are save-only.
 * A verified APK still needs the original explicit install request, the warning and platform archive validation.
 */
internal fun AttachmentVerificationFfi.canOpenDocument(requestedInstaller: Boolean): Boolean =
    when {
        declaredMatch != AttachmentDeclaredMatchFfi.MATCHES -> false
        requestedInstaller || kind == AttachmentKindFfi.APK -> requestedInstaller && kind == AttachmentKindFfi.APK
        kind == AttachmentKindFfi.UNKNOWN || kind == AttachmentKindFfi.EXECUTABLE -> false
        else -> openClass == AttachmentOpenClassFfi.MEDIA || openClass == AttachmentOpenClassFfi.DOCUMENT
    }

/** Never let a verified request join an unverified publication for this file. */
internal fun documentMaterializationFlightKey(
    file: java.io.File,
    requireVerification: Boolean,
): String = if (requireVerification) "${file.absolutePath}#verified" else file.absolutePath

/** Attach only a fresh, usable verdict to a complete viewer file. Installers still take the source path. */
internal fun File.verifiedViewer(asset: AttachmentLocalAssetFfi?): File? {
    val verdict = asset?.verification ?: return null
    return forVerifiedDocument(verdict).takeIf {
        asset.reference != null &&
            verdict.canOpenDocument(requestedInstaller = false) &&
            it.length().toULong() == asset.byteCount
    }
}

/** A removal or invalidation during a native lookup must also prevent reusing the old file. */
internal fun ensureViewerCurrent(
    key: String,
    permit: AttachmentCachePublication.Permit,
) {
    val current = AttachmentCachePublication.capturePermit(key, permit.ciphertextSha256)
    val messageId = key.substringBefore('#')
    if (current?.wipeGeneration != permit.wipeGeneration ||
        current.stripeGeneration != permit.stripeGeneration ||
        !AttachmentCachePublication.isMessageFenceCurrent(permit.messageGeneration, messageId, permit.ciphertextSha256)
    ) {
        throw java.io.IOException("document viewer file invalidated")
    }
}
