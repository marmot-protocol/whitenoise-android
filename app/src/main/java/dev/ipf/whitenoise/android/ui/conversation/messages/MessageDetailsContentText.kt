package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.text.AnnotatedString
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.ui.EmojiShortcodes
import dev.ipf.whitenoise.android.ui.markdownDepthExceeded
import dev.ipf.whitenoise.android.ui.markdownDocumentProfileReferenceBech32s
import dev.ipf.whitenoise.android.ui.markdownDocumentTimestamps
import dev.ipf.whitenoise.android.ui.markdownInlineDepthExceeded
import dev.ipf.whitenoise.android.ui.markdownSiblingsElided
import dev.ipf.whitenoise.android.ui.markdownVisibleTable
import dev.ipf.whitenoise.android.ui.rememberTimestampRevision

/** Returns the parsed Markdown AST eligible for Message Details projection, excluding polls and elided ASTs. */
internal fun messageDetailsMarkdownDocument(record: AppMessageRecordFfi): MarkdownDocumentFfi? =
    record.contentTokens.takeIf {
        !MessageProjector.isPollKind(record.kind) &&
            !it.truncated &&
            it.blocks.isNotEmpty() &&
            !markdownBlocksElideContent(it.blocks)
    }

/** Reports whether rendering [blocks] through bounded Markdown helpers would elide any content. */
private fun markdownBlocksElideContent(
    blocks: List<MarkdownBlockFfi>,
    depth: Int = 0,
): Boolean =
    markdownDepthExceeded(depth) ||
        markdownSiblingsElided(blocks) ||
        blocks.any { block -> markdownBlockElidesContent(block, depth) }

/** Checks one block's child blocks, list items, table bounds, or inlines for elision. */
private fun markdownBlockElidesContent(
    block: MarkdownBlockFfi,
    depth: Int,
): Boolean =
    when (block) {
        is MarkdownBlockFfi.Paragraph -> markdownInlinesElideContent(block.inlines)
        is MarkdownBlockFfi.Heading -> markdownInlinesElideContent(block.inlines)
        is MarkdownBlockFfi.BlockQuote -> markdownBlocksElideContent(block.blocks, depth + 1)
        is MarkdownBlockFfi.ListBlock ->
            markdownSiblingsElided(block.items) ||
                block.items.any { markdownBlocksElideContent(it.blocks, depth + 1) }
        is MarkdownBlockFfi.Details ->
            markdownInlinesElideContent(block.summary) ||
                markdownBlocksElideContent(block.body, depth + 1)
        is MarkdownBlockFfi.Table -> markdownTableElidesContent(block)
        else -> false
    }

/** Checks a table's row/column area budget and cell inlines for elision. */
private fun markdownTableElidesContent(table: MarkdownBlockFfi.Table): Boolean {
    val visible = markdownVisibleTable(table.header, table.rows)
    if (visible.rowsElided || visible.header.cellsElided || visible.rows.any { it.cellsElided }) return true
    return visible.header.cells.any { markdownInlinesElideContent(it.inlines) } ||
        visible.rows.any { row -> row.cells.any { markdownInlinesElideContent(it.inlines) } }
}

/** Reports whether rendering [inlines] through bounded Markdown helpers would elide any inline nodes. */
private fun markdownInlinesElideContent(
    inlines: List<MarkdownInlineFfi>,
    depth: Int = 0,
): Boolean =
    markdownInlineDepthExceeded(depth) ||
        markdownSiblingsElided(inlines) ||
        inlines.any { inline ->
            val children =
                when (inline) {
                    is MarkdownInlineFfi.Emph -> inline.children
                    is MarkdownInlineFfi.Strong -> inline.children
                    is MarkdownInlineFfi.Strikethrough -> inline.children
                    is MarkdownInlineFfi.Link -> inline.children
                    is MarkdownInlineFfi.Image -> inline.alt
                    else -> null
                }
            children != null && markdownInlinesElideContent(children, depth + 1)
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
    val projected =
        focusedMessagePreviewText(
            source = record.plaintext,
            document = messageDetailsMarkdownDocument(record),
            mentionDisplayName = mentionDisplayName,
            maxLength = DETAILS_CONTENT_TEXT_BUDGET,
        )
    return if (projected.text.isBlank() && record.plaintext.isNotBlank()) {
        EmojiShortcodes.annotate(AnnotatedString(record.plaintext))
    } else {
        projected
    }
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
