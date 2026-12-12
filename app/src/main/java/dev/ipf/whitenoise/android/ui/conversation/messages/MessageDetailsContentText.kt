package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.text.AnnotatedString
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.ui.markdownDocumentProfileReferenceBech32s
import dev.ipf.whitenoise.android.ui.markdownDocumentTimestamps
import dev.ipf.whitenoise.android.ui.rememberTimestampRevision

/** Returns the parsed Markdown AST eligible for Message Details projection, excluding polls and truncated ASTs. */
internal fun messageDetailsMarkdownDocument(record: AppMessageRecordFfi): MarkdownDocumentFfi? =
    record.contentTokens.takeIf {
        !MessageProjector.isPollKind(record.kind) && !it.truncated && it.blocks.isNotEmpty()
    }

/**
 * Projects a message's content for the inert Message Details card using the shared profile-reference
 * projection so recognized `npub`/`nprofile` labels match the chat bubble while code stays literal.
 */
internal fun messageDetailsContentText(
    record: AppMessageRecordFfi,
    pollPreviewText: String,
    mentionDisplayName: ((String) -> String?)? = null,
): AnnotatedString {
    if (MessageProjector.isPollKind(record.kind)) return AnnotatedString(pollPreviewText)
    return focusedMessagePreviewText(
        source = record.plaintext,
        document = messageDetailsMarkdownDocument(record),
        mentionDisplayName = mentionDisplayName,
        maxLength = DETAILS_CONTENT_TEXT_BUDGET,
    )
}

private const val DETAILS_CONTENT_TEXT_BUDGET = 262_144

/** Composes [messageDetailsContentText] with live profile-revision and timestamp-revision subscriptions. */
@Composable
internal fun rememberMessageDetailsContentText(
    record: AppMessageRecordFfi,
    pollPreviewText: String,
    mentionDisplayName: ((String) -> String?)?,
): AnnotatedString {
    val detailsDocument =
        remember(record.kind, record.contentTokens) {
            messageDetailsMarkdownDocument(record)
        }
    val profileReferences =
        remember(detailsDocument) {
            detailsDocument?.let(::markdownDocumentProfileReferenceBech32s).orEmpty()
        }
    // Resolve profile names in composition so late-arriving profiles invalidate the remembered text.
    val profileNames =
        if (mentionDisplayName == null || profileReferences.isEmpty()) {
            emptyMap()
        } else {
            profileReferences.associateWith(mentionDisplayName)
        }
    val timestampRevision =
        rememberTimestampRevision(
            remember(detailsDocument) { detailsDocument?.let(::markdownDocumentTimestamps).orEmpty() },
        )
    return remember(record.kind, record.plaintext, detailsDocument, pollPreviewText, profileNames, timestampRevision) {
        messageDetailsContentText(
            record = record,
            pollPreviewText = pollPreviewText,
            mentionDisplayName = profileNames::get,
        )
    }
}
