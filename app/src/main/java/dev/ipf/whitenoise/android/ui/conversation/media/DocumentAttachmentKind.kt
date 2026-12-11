package dev.ipf.whitenoise.android.ui.conversation.media

import java.util.Locale

internal enum class DocumentAttachmentKind { Pdf, Html }

private val EXCLUDED_DOCUMENT_EXTENSIONS =
    setOf(
        ANDROID_PACKAGE_EXTENSION,
        "svg",
        "svgz",
        "xml",
        "xsl",
        "xslt",
        "js",
        "mjs",
        "mht",
        "mhtml",
        "shtml",
        "xht",
        "hta",
    ) + SPLIT_ANDROID_PACKAGE_EXTENSIONS

private val EXCLUDED_DOCUMENT_MIMES =
    setOf(
        "image/svg+xml",
        "application/xml",
        "text/xml",
        "text/javascript",
        "application/javascript",
        "application/x-javascript",
        "application/ecmascript",
        "text/ecmascript",
        "message/rfc822",
        "multipart/related",
        "application/x-mimearchive",
    ) + ANDROID_PACKAGE_MIMES

/** Exclusions precede explicit document types, which precede filename hints. */
internal fun documentAttachmentKind(
    mediaType: String,
    fileName: String,
): DocumentAttachmentKind? {
    val mime = mediaType.substringBefore(';').trim().lowercase(Locale.ROOT)
    val extension = safeDocumentDisplayName(fileName).substringAfterLast('.', "").lowercase(Locale.ROOT)
    if (isUnsupportedXml(mime) ||
        extension in EXCLUDED_DOCUMENT_EXTENSIONS ||
        mime in EXCLUDED_DOCUMENT_MIMES
    ) {
        return null
    }
    return when {
        mime == "application/pdf" -> DocumentAttachmentKind.Pdf
        mime == "text/html" || mime == "application/xhtml+xml" -> DocumentAttachmentKind.Html
        extension == "pdf" -> DocumentAttachmentKind.Pdf
        extension in setOf("htm", "html", "xhtml") -> DocumentAttachmentKind.Html
        else -> null
    }
}

/** True when [mime] is an XML subtype other than XHTML, which the HTML reader does not render. */
private fun isUnsupportedXml(mime: String): Boolean = mime.endsWith("+xml") && mime != "application/xhtml+xml"

/** Shared metadata routing: document renderers take precedence over the bounded text reader. */
internal data class AttachmentReaderTarget(
    val documentKind: DocumentAttachmentKind? = null,
    val textCandidate: TextAttachmentCandidate? = null,
)

/** Selects the in-app document or text reader for [mediaType] and [fileName], or null to use external dispatch. */
internal fun attachmentReaderTarget(
    mediaType: String,
    fileName: String,
): AttachmentReaderTarget? {
    val document = documentAttachmentKind(mediaType, fileName)
    if (document != null) return AttachmentReaderTarget(documentKind = document)
    return textAttachmentCandidate(mediaType, fileName)?.let { AttachmentReaderTarget(textCandidate = it) }
}
