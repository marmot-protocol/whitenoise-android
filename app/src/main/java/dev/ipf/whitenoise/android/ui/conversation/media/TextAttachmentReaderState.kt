package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.ui.text.AnnotatedString
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.media.AttachmentTooLargeToPresentException
import dev.ipf.whitenoise.android.ui.conversation.messages.readerTextLeaves
import dev.ipf.whitenoise.android.ui.legacyTextToSpeakableProjection
import dev.ipf.whitenoise.android.ui.markdownDocumentToSpeakableText
import dev.ipf.whitenoise.android.ui.plainLeavesToSpeakableProjection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class TextAttachmentPreview(
    val candidate: TextAttachmentCandidate,
    val text: String,
    val markdownDocument: MarkdownDocumentFfi? = null,
    val byteCount: Long? = null,
) {
    val isTruncated: Boolean
        get() = markdownDocument?.truncated == true
}

internal enum class TextAttachmentUnavailableReason {
    DownloadFailed,
    TooLarge,
    InvalidEncoding,
    Binary,
}

internal sealed interface TextAttachmentReaderState {
    data object Loading : TextAttachmentReaderState

    data class Ready(
        val preview: TextAttachmentPreview,
    ) : TextAttachmentReaderState

    data class Unavailable(
        val reason: TextAttachmentUnavailableReason,
    ) : TextAttachmentReaderState
}

/**
 * A file larger than the reader may hold is too large to preview, which a retry cannot change, every other load
 * failure is a failed download the reader offers to retry.
 */
internal fun textAttachmentLoadFailureState(failure: Throwable): TextAttachmentReaderState =
    TextAttachmentReaderState.Unavailable(
        if (failure is AttachmentTooLargeToPresentException) {
            TextAttachmentUnavailableReason.TooLarge
        } else {
            TextAttachmentUnavailableReason.DownloadFailed
        },
    )

/** Decodes bytes into a preview, parsing Markdown when the type calls for it. */
internal suspend fun loadTextAttachmentPreview(
    candidate: TextAttachmentCandidate,
    bytes: ByteArray,
    parseMarkdown: suspend (String) -> MarkdownDocumentFfi,
): TextAttachmentReaderState {
    val decoded = withContext(Dispatchers.Default) { decodeTextAttachment(bytes) }
    return when (decoded) {
        TextAttachmentDecodeResult.Binary ->
            TextAttachmentReaderState.Unavailable(TextAttachmentUnavailableReason.Binary)
        TextAttachmentDecodeResult.InvalidEncoding ->
            TextAttachmentReaderState.Unavailable(TextAttachmentUnavailableReason.InvalidEncoding)
        TextAttachmentDecodeResult.TooLarge ->
            TextAttachmentReaderState.Unavailable(TextAttachmentUnavailableReason.TooLarge)
        is TextAttachmentDecodeResult.Success -> {
            val document =
                if (candidate.format == TextAttachmentFormat.Markdown) {
                    parseMarkdown(decoded.text)
                } else {
                    null
                }
            TextAttachmentReaderState.Ready(
                TextAttachmentPreview(
                    candidate = candidate,
                    text = decoded.text,
                    markdownDocument = document,
                    byteCount = bytes.size.toLong(),
                ),
            )
        }
    }
}

internal fun textAttachmentCopyText(
    selected: List<AnnotatedString>,
    fullText: String,
): String = selected.joinToString(separator = "\n", transform = AnnotatedString::text).ifEmpty { fullText }

internal fun textAttachmentSpeakableText(preview: TextAttachmentPreview): String =
    preview.markdownDocument
        ?.takeIf { it.blocks.isNotEmpty() }
        ?.let(::markdownDocumentToSpeakableText)
        ?: legacyTextToSpeakableProjection(preview.text).text

/** Documents read body-first; filename display metadata never masquerades as a message sender. */
internal fun textAttachmentTtsEntry(
    preview: TextAttachmentPreview,
    senderKey: String,
    senderDisplayName: String,
    messageIdHex: String,
    attachmentIndex: Int,
): TtsSpeakableEntry {
    val projection =
        preview.markdownDocument
            ?.takeIf { it.blocks.isNotEmpty() }
            ?.let {
                dev.ipf.whitenoise.android.ui
                    .markdownDocumentToSpeakableProjection(it)
            }
            ?: plainLeavesToSpeakableProjection(readerTextLeaves(preview.text))
    return TtsSpeakableEntry(
        senderKey = senderKey,
        senderDisplayName = senderDisplayName,
        attachmentDisplayName = preview.candidate.displayName,
        text = projection.text,
        messageIdHex = "attachment:$messageIdHex:$attachmentIndex",
        projectionId = projection.projectionId,
        speechRoles = projection.speechRoles,
        visibleLeaves = projection.visibleLeaves,
        spokenTextSpans =
            projection.spans.map { span ->
                dev.ipf.whitenoise.android.audio.tts.TtsSpokenTextSpan(
                    dev.ipf.whitenoise.android.audio.tts
                        .TtsTextRange(span.spokenStart, span.spokenEnd),
                    dev.ipf.whitenoise.android.audio.tts
                        .TtsVisibleTextSpan(span.leafId, span.visibleStart, span.visibleEnd),
                )
            },
    )
}
