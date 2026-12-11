package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.MentionComposer
import dev.ipf.whitenoise.android.core.SnippetHighlight
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

/**
 * Extracts mentions from a global search snippet, recognizing a leading-ellipsis boundary (`…@npub1…`) produced
 * when the snippet window clips directly before a mention token. Cut references never reach [decodeNpub].
 */
internal fun searchSnippetMentions(
    text: String,
    decodeNpub: (String) -> String?,
): List<ChatDraftMention> {
    val scanText = if (text.startsWith('\u2026')) " " + text.substring(1) else text
    return chatDraftMentions(scanText, decodeNpub)
}

/**
 * Replaces mention tokens in [snippet] with resolved display names (or short public-key fallbacks) while
 * remapping [SnippetHighlight.highlightStart]..[SnippetHighlight.highlightEnd] to the rewritten string.
 */
internal fun resolveSearchSnippetMentions(
    snippet: SnippetHighlight,
    mentions: List<ChatDraftMention>,
    displayName: (String) -> String?,
): SnippetHighlight {
    if (mentions.isEmpty()) return snippet
    val text = snippet.text
    val origHlStart = snippet.highlightStart.coerceIn(0, text.length)
    val origHlEnd = snippet.highlightEnd.coerceIn(origHlStart, text.length)
    val hasHighlight = origHlStart < origHlEnd
    var mappedStart: Int? = if (hasHighlight) null else 0
    var mappedEnd: Int? = if (hasHighlight) null else 0
    var delta = 0

    val rewritten =
        buildString {
            var offset = 0
            for (mention in mentions) {
                val origStart = mention.range.first
                val origEnd = mention.range.last + 1
                append(text, offset, origStart)
                val labelStart = length
                val label = MentionComposer.chipDisplayLabel(mention.npub, mention.accountIdHex?.let(displayName))
                append(label)
                val labelEnd = length
                if (mappedStart == null) {
                    mappedStart = mapHighlightBoundary(origHlStart, origStart, origEnd, delta, labelStart)
                }
                if (mappedEnd == null) {
                    mappedEnd = mapHighlightBoundary(origHlEnd, origStart, origEnd, delta, labelEnd)
                }
                delta += label.length - (origEnd - origStart)
                offset = origEnd
            }
            append(text, offset, text.length)
        }
    val finalStart = if (hasHighlight) (mappedStart ?: (origHlStart + delta)).coerceIn(0, rewritten.length) else 0
    val finalEnd = if (hasHighlight) (mappedEnd ?: (origHlEnd + delta)).coerceIn(finalStart, rewritten.length) else 0
    return SnippetHighlight(text = rewritten, highlightStart = finalStart, highlightEnd = finalEnd)
}

private fun mapHighlightBoundary(
    originalOffset: Int,
    mentionStart: Int,
    mentionEnd: Int,
    delta: Int,
    replacementBoundary: Int,
): Int? =
    when {
        originalOffset <= mentionStart -> originalOffset + delta
        originalOffset < mentionEnd -> replacementBoundary
        else -> null
    }

/** Resolves visible mention tokens in a search result snippet off-main while keeping the match highlight aligned. */
@Composable
internal fun rememberSearchSnippetMentionHighlight(
    snippet: SnippetHighlight,
    appState: WhiteNoiseAppState,
    accountRef: String?,
): SnippetHighlight {
    val firstMention = firstPickerMentionStart(snippet.text, allowLeadingEllipsis = true)
    if (firstMention < 0) return snippet

    val parsed =
        rememberDecodedPreviewMentions(
            text = snippet.text,
            appState = appState,
            accountRef = accountRef,
            extract = ::searchSnippetMentions,
        )
    return remember(appState, accountRef, snippet, parsed) {
        derivedStateOf {
            parsed?.let { mentions ->
                resolveSearchSnippetMentions(snippet, mentions) {
                    appState.contactDisplayNameCachedOrNull(accountRef, it)
                }
            } ?: abbreviatedPendingSnippet(snippet, firstMention)
        }
    }.value
}

private fun abbreviatedPendingSnippet(
    snippet: SnippetHighlight,
    firstMention: Int,
): SnippetHighlight {
    val text = snippet.text.take(firstMention + PICKER_MENTION_PREFIX.length) + "…"
    val start = snippet.highlightStart.coerceIn(0, text.length)
    val end = snippet.highlightEnd.coerceIn(start, text.length)
    return SnippetHighlight(text, start, end)
}
