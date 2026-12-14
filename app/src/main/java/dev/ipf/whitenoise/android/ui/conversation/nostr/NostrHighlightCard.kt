@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.nostr

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.MarkdownPendingLinkConfirmation
import dev.ipf.whitenoise.android.ui.common.boundedIntrinsicHeight
import dev.ipf.whitenoise.android.ui.common.rememberClipboardCopier
import dev.ipf.whitenoise.android.ui.common.rememberMeasuredControlClick
import dev.ipf.whitenoise.android.ui.openMarkdownLink
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.PillShape
import dev.ipf.whitenoise.android.ui.theme.Radii

internal const val NOSTR_HIGHLIGHT_CARD_QUOTE_TAG = "nostr-highlight-card-quote"
internal const val NOSTR_HIGHLIGHT_CARD_SOURCE_TAG = "nostr-highlight-card-source"
internal const val NOSTR_HIGHLIGHT_READER_QUOTE_TAG = "nostr-highlight-reader-quote"
internal const val NOSTR_HIGHLIGHT_READER_CONTEXT_TAG = "nostr-highlight-reader-context"
internal const val NOSTR_HIGHLIGHT_READER_COMMENT_TAG = "nostr-highlight-reader-comment"
internal const val NOSTR_HIGHLIGHT_READER_AUTHORS_TAG = "nostr-highlight-reader-authors"
internal const val NOSTR_HIGHLIGHT_READER_SOURCE_TAG = "nostr-highlight-reader-source"

private const val QUOTE_BAR_WIDTH_DP = 3
private const val CARD_QUOTE_MAX_LINES = 4

/** Renders the compact quote card body inside a chat bubble, omitting absent fields cleanly. */
@Composable
internal fun LoadedHighlightCardBody(
    highlight: NostrHighlightContent,
    authorDisplayName: (String) -> String,
    contentColor: Color,
    onReadHighlight: () -> Unit,
    onLaunchOrigin: (Rect?) -> Unit,
) {
    val preview = highlight.cardPreviewQuote
    val sourceLine = highlight.cardSourceLine(authorDisplayName)
    if (preview != null) {
        Spacer(Modifier.height(Dimens.spaceXs))
        val (readModifier, read) =
            rememberMeasuredControlClick {
                onLaunchOrigin(it)
                onReadHighlight()
            }
        val interactiveModifier =
            readModifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Radii.sm))
                .clickable(
                    onClickLabel = stringResource(R.string.nostr_highlight_read_action),
                    role = Role.Button,
                    onClick = read,
                ).minimumInteractiveComponentSize()
                .testTag(NOSTR_NOTE_PREVIEW_ACTION_TAG)
        Row(
            modifier = interactiveModifier.boundedIntrinsicHeight(IntrinsicSize.Min).padding(vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm),
        ) {
            Box(
                modifier =
                    Modifier
                        .width(QUOTE_BAR_WIDTH_DP.dp)
                        .fillMaxHeight()
                        .clip(PillShape)
                        .background(contentColor.copy(alpha = 0.45f)),
            )
            EmojiLabel(
                text = preview,
                modifier = Modifier.weight(1f).testTag(NOSTR_HIGHLIGHT_CARD_QUOTE_TAG),
                style = MaterialTheme.typography.bodyMedium,
                color = contentColor,
                maxLines = CARD_QUOTE_MAX_LINES,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    if (sourceLine != null) {
        Spacer(Modifier.height(Dimens.spaceXs))
        EmojiLabel(
            text = sourceLine,
            modifier = Modifier.testTag(NOSTR_HIGHLIGHT_CARD_SOURCE_TAG),
            style = MaterialTheme.typography.labelSmall,
            color = contentColor.copy(alpha = 0.72f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Emits structured, labeled plain-text sections for a NIP-84 highlight inside the event reader. */
internal fun LazyListScope.nostrHighlightReaderItems(
    highlight: NostrHighlightContent,
    authorDisplayName: (String) -> String,
    mentionDisplayName: (String) -> String?,
) {
    highlight.quote?.let { quote ->
        val chunks = nostrReaderTextChunks(quote)
        item("highlight-quote-heading") {
            HighlightSectionHeading(stringResource(R.string.nostr_highlight_quote_label))
        }
        itemsIndexed(chunks, key = { index, _ -> "highlight-quote:$index" }) { _, chunk ->
            HighlightQuoteChunk(chunk)
        }
    }
    highlight.context?.let { contextText ->
        val chunks = nostrReaderTextChunks(contextText)
        item("highlight-context-heading") {
            HighlightSectionHeading(stringResource(R.string.nostr_highlight_context_label))
        }
        itemsIndexed(chunks, key = { index, _ -> "highlight-context:$index" }) { _, chunk ->
            EmojiLabel(
                text = chunk,
                modifier = Modifier.testTag(NOSTR_HIGHLIGHT_READER_CONTEXT_TAG),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    highlight.comment?.let { commentText ->
        val chunks = nostrReaderTextChunks(commentText)
        item("highlight-comment-heading") {
            HighlightSectionHeading(stringResource(R.string.nostr_highlight_comment_label))
        }
        itemsIndexed(chunks, key = { index, _ -> "highlight-comment:$index" }) { _, chunk ->
            EmojiLabel(
                text = chunk,
                modifier = Modifier.testTag(NOSTR_HIGHLIGHT_READER_COMMENT_TAG),
                style = MaterialTheme.typography.bodyLarge,
            )
        }
    }
    if (highlight.attributedPubkeys.isNotEmpty()) {
        item("highlight-attribution") {
            HighlightAttributionSection(highlight.attributedPubkeys, authorDisplayName, mentionDisplayName)
        }
    }
    if (highlight.sourceUrl != null || highlight.sourceEventRef != null || highlight.sourceCitation != null) {
        item("highlight-source") {
            HighlightSourceSection(highlight)
        }
    }
}

@Composable
private fun HighlightSectionHeading(label: String) {
    Text(
        text = label,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = Dimens.spaceXs).semantics { heading() },
    )
}

@Composable
private fun HighlightQuoteChunk(chunk: String) {
    val barColor = MaterialTheme.colorScheme.outline
    Row(
        modifier = Modifier.fillMaxWidth().boundedIntrinsicHeight(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceMd),
    ) {
        Box(
            modifier =
                Modifier
                    .width(QUOTE_BAR_WIDTH_DP.dp)
                    .fillMaxHeight()
                    .clip(PillShape)
                    .background(barColor),
        )
        EmojiLabel(
            text = chunk,
            modifier = Modifier.weight(1f).testTag(NOSTR_HIGHLIGHT_READER_QUOTE_TAG),
            style = MaterialTheme.typography.bodyLarge,
        )
    }
}

@Composable
private fun HighlightAttributionSection(
    pubkeys: List<String>,
    authorDisplayName: (String) -> String,
    mentionDisplayName: (String) -> String?,
) {
    val names =
        pubkeys
            .map { pk ->
                mentionDisplayName(pk)?.takeIf(String::isNotBlank)
                    ?: authorDisplayName(pk).takeIf(String::isNotBlank)
                    ?: IdentityFormatter.short(pk)
            }.distinct()
            .joinToString(", ")
    Column(verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
        HighlightSectionHeading(stringResource(R.string.nostr_highlight_author_label))
        EmojiLabel(
            text = names,
            modifier = Modifier.testTag(NOSTR_HIGHLIGHT_READER_AUTHORS_TAG),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun HighlightSourceSection(highlight: NostrHighlightContent) {
    val context = LocalContext.current
    val clipboard = rememberClipboardCopier()
    var pendingOpenUrl by remember(highlight.sourceUrl) { mutableStateOf<String?>(null) }
    MarkdownPendingLinkConfirmation(
        url = pendingOpenUrl,
        onDismiss = { pendingOpenUrl = null },
        onOpen = { url -> openMarkdownLink(context, url) },
    )
    Column(
        modifier = Modifier.testTag(NOSTR_HIGHLIGHT_READER_SOURCE_TAG),
        verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
    ) {
        HighlightSectionHeading(stringResource(R.string.nostr_highlight_source_label))
        highlight.sourceUrl?.let { url ->
            EmojiLabel(
                text = highlight.sourceUrlLabel ?: url,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm)) {
                TextButton(onClick = { pendingOpenUrl = url }) {
                    Text(stringResource(R.string.nostr_highlight_open_source))
                }
                TextButton(onClick = { clipboard.copy(url, url) }) {
                    Text(stringResource(R.string.nostr_highlight_copy_source))
                }
            }
        }
        highlight.sourceEventRef?.let { ref ->
            EmojiLabel(
                text = highlight.sourceEventLabel ?: ref,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = { clipboard.copy(ref, ref) }) {
                Text(stringResource(R.string.nostr_highlight_copy_source))
            }
        }
        highlight.sourceCitation?.let { citation ->
            EmojiLabel(
                text = citation,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = { clipboard.copy(citation, citation) }) {
                Text(stringResource(R.string.nostr_highlight_copy_source))
            }
        }
    }
}
