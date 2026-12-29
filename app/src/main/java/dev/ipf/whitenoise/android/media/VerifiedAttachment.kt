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
            AttachmentKindFfi.ZIP -> verifiedZipMime()
            AttachmentKindFfi.APK -> "application/vnd.android.package-archive"
            AttachmentKindFfi.EXECUTABLE, AttachmentKindFfi.UNKNOWN -> "application/octet-stream"
        }

/** MDK's MP4 kind names the container. A matching audio declaration (a recorded voice note) holds only audio. */
private val AttachmentVerificationFfi.audioOnlyMp4: Boolean
    get() =
        kind == AttachmentKindFfi.MP4 &&
            declaredMatch == AttachmentDeclaredMatchFfi.MATCHES &&
            declaredMediaType.substringBefore('/').trim().equals("audio", ignoreCase = true)

/** MIME for verified bytes that leave by forward, save or share. Audio-only MP4 must not arrive as a video. */
internal val AttachmentVerificationFfi.exportMime: String
    get() = if (audioOnlyMp4) "audio/mp4" else verifiedMime

/** MDK names MP4 bytes `.mp4`. Audio-only MP4 takes `.m4a`, so the name agrees with [exportMime]. */
internal val AttachmentVerificationFfi.exportFileName: String
    get() = if (audioOnlyMp4) "${fileName.substringBeforeLast('.')}.m4a" else fileName

/**
 * MDK keeps document extensions on ZIP-based formats. Only its final name and DOCUMENT verdict can select
 * a viewer MIME. An archive or macro-capable document must never inherit a document handler.
 */
private fun AttachmentVerificationFfi.verifiedZipMime(): String {
    if (openClass != AttachmentOpenClassFfi.DOCUMENT) return "application/zip"
    return when (fileName.substringAfterLast('.', "").lowercase()) {
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        "epub" -> "application/epub+zip"
        "odt" -> "application/vnd.oasis.opendocument.text"
        "ods" -> "application/vnd.oasis.opendocument.spreadsheet"
        "odp" -> "application/vnd.oasis.opendocument.presentation"
        else -> "application/zip"
    }
}

/** An unrecognized file may move as opaque bytes, never as a decoder or installer input. */
internal val AttachmentVerificationFfi.opaqueFile: Boolean
    get() =
        kind == AttachmentKindFfi.UNKNOWN &&
            declaredMatch == AttachmentDeclaredMatchFfi.UNRECOGNIZED &&
            openClass == AttachmentOpenClassFfi.DOCUMENT

/**
 * Even a matching generic declaration says nothing about which decoder may consume these bytes. MDK's MP4 kind
 * names the container, so audio-only MP4 (a recorded voice note) may also reach an audio player.
 */
internal fun AttachmentVerificationFfi.permitsPreview(mediaType: String): Boolean {
    if (declaredMatch != AttachmentDeclaredMatchFfi.MATCHES) return false
    val type = mediaType.substringBefore(';').trim().lowercase()
    val family = type.substringBefore('/')
    return when (openClass) {
        AttachmentOpenClassFfi.MEDIA ->
            verifiedMime.substringBefore('/') == family || (kind == AttachmentKindFfi.MP4 && family == "audio")
        AttachmentOpenClassFfi.DOCUMENT ->
            when (kind) {
                AttachmentKindFfi.PDF -> type == "application/pdf"
                AttachmentKindFfi.PLAIN_TEXT -> type.startsWith("text/") || type == "application/json"
                else -> false
            }
        AttachmentOpenClassFfi.ARCHIVE, AttachmentOpenClassFfi.RUNS_CODE -> false
    }
}

/**
 * Whether the in-app text and HTML readers may show these bytes. MDK marks HTML and scripts as running code because
 * another app could run them. These readers never do, so verified plain text still reaches them. Every other preview,
 * opening it in another app and forwarding it stay refused.
 */
internal val AttachmentVerificationFfi.permitsInertReading: Boolean
    get() =
        permitsPreview("text/plain") ||
            (
                declaredMatch == AttachmentDeclaredMatchFfi.MATCHES &&
                    kind == AttachmentKindFfi.PLAIN_TEXT &&
                    openClass == AttachmentOpenClassFfi.RUNS_CODE
            )

/**
 * NativeAttachmentLocalAccess rejects absent verification before creating any readable lease. Only pending
 * local sends and this device's own upload cache lack a verdict. The caller owns the source even on refusal.
 */
internal fun AttachmentPlaintext.requirePreview(mediaType: String) {
    if (verification?.permitsPreview(mediaType) == false) throw AttachmentPreviewRefusedException()
}

/** [requirePreview] for the in-app text and HTML readers, the only callers that may show text another app could run. */
internal fun AttachmentPlaintext.requireInertReading() {
    if (verification?.permitsInertReading == false) throw AttachmentPreviewRefusedException()
}

/** The verified bytes are not what the reader asked for. Reading them again cannot change that. */
internal class AttachmentPreviewRefusedException : IOException("attachment preview type unavailable")

/** A mismatched payload must never leave with the original sender's name and claimed type. */
internal fun AttachmentVerificationFfi.requireForwardable() {
    val refused = openClass == AttachmentOpenClassFfi.RUNS_CODE || kind == AttachmentKindFfi.EXECUTABLE
    if (refused || (declaredMatch != AttachmentDeclaredMatchFfi.MATCHES && !opaqueFile)) {
        throw UnverifiedForwardException()
    }
}

/**
 * Whether a local-only retained slot may be forwarded using only MDK's verified MIME and sanitized name.
 *
 * When a retained slot's wire descriptor could not be parsed (e.g. a legacy locator-less `imeta` tag), MDK's
 * `HandoffSource` leaves `declaredMediaType` empty and sets `declaredMatch = UNRECOGNIZED`. Safe sniffed
 * bodies are allowed while executables, runnable extensions, and declared-type mismatches stay refused.
 */
internal fun AttachmentVerificationFfi.canForwardLocalOnly(): Boolean {
    val refused = openClass == AttachmentOpenClassFfi.RUNS_CODE || kind == AttachmentKindFfi.EXECUTABLE
    return !refused &&
        (
            declaredMatch == AttachmentDeclaredMatchFfi.MATCHES ||
                opaqueFile ||
                (declaredMatch == AttachmentDeclaredMatchFfi.UNRECOGNIZED && declaredMediaType.isEmpty())
        )
}

/** Enforces [canForwardLocalOnly] before materializing a local-only retained slot without a remote descriptor. */
internal fun AttachmentVerificationFfi.requireForwardableLocalOnly() {
    if (!canForwardLocalOnly()) throw UnverifiedForwardException()
}

/** A verification refusal is final. It must not trigger another network download. */
internal class UnverifiedForwardException : IOException("attachment type cannot be forwarded")
