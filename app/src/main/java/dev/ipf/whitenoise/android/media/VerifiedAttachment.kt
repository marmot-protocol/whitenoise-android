package dev.ipf.whitenoise.android.media

import dev.ipf.marmotkit.AttachmentDeclaredMatchFfi
import dev.ipf.marmotkit.AttachmentKindFfi
import dev.ipf.marmotkit.AttachmentOpenClassFfi
import dev.ipf.marmotkit.AttachmentVerificationFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import java.io.IOException

/** Prefer MDK's display name. Locally composed messages can lack one until echoed by MDK. */
internal val MediaAttachmentReferenceFfi.attachmentLabel: String
    get() = displayName.ifBlank { MediaPipeline.safeDisplayName(fileName, "") }

/** MIME to hand to a decoder or FileProvider for MDK's byte kind. Never infer an installer from a name. */
internal val AttachmentVerificationFfi.verifiedMime: String
    get() =
        when (kind) {
            AttachmentKindFfi.JPEG -> "image/jpeg"
            AttachmentKindFfi.PNG -> "image/png"
            AttachmentKindFfi.GIF -> "image/gif"
            AttachmentKindFfi.WEBP -> "image/webp"
            AttachmentKindFfi.HEIC -> "image/heic"
            AttachmentKindFfi.AVIF -> "image/avif"
            AttachmentKindFfi.MP4 -> "video/mp4"
            AttachmentKindFfi.M4A -> "audio/mp4"
            AttachmentKindFfi.MP3 -> "audio/mpeg"
            AttachmentKindFfi.OGG -> "audio/ogg"
            AttachmentKindFfi.WAVE -> "audio/wav"
            AttachmentKindFfi.PDF -> "application/pdf"
            AttachmentKindFfi.PLAIN_TEXT -> "text/plain"
            AttachmentKindFfi.ZIP -> "application/zip"
            AttachmentKindFfi.APK -> "application/vnd.android.package-archive"
            AttachmentKindFfi.EXECUTABLE, AttachmentKindFfi.UNKNOWN -> "application/octet-stream"
        }

/** Even a matching generic declaration says nothing about which decoder may consume these bytes. */
internal fun AttachmentVerificationFfi.permitsPreview(mediaType: String): Boolean {
    if (declaredMatch != AttachmentDeclaredMatchFfi.MATCHES) return false
    val type = mediaType.substringBefore(';').trim().lowercase()
    return when (openClass) {
        AttachmentOpenClassFfi.MEDIA -> verifiedMime.substringBefore('/') == type.substringBefore('/')
        AttachmentOpenClassFfi.DOCUMENT ->
            when (kind) {
                AttachmentKindFfi.PDF -> type == "application/pdf"
                AttachmentKindFfi.PLAIN_TEXT -> type.startsWith("text/") || type == "application/json"
                else -> false
            }
        AttachmentOpenClassFfi.ARCHIVE, AttachmentOpenClassFfi.RUNS_CODE -> false
    }
}

/** Applies only where native bytes have a verdict. The caller still owns the source, including on refusal. */
internal fun AttachmentPlaintext.requirePreview(mediaType: String) {
    if (verification?.permitsPreview(mediaType) == false) throw IOException("attachment preview type unavailable")
}

/** A mismatched payload must never leave with the original sender's name and claimed type. */
internal fun AttachmentVerificationFfi.requireForwardable() {
    if (declaredMatch != AttachmentDeclaredMatchFfi.MATCHES) {
        throw UnverifiedForwardException()
    }
}

/** A verification refusal is final. It must not trigger another network download. */
internal class UnverifiedForwardException : IOException("attachment type cannot be forwarded")
