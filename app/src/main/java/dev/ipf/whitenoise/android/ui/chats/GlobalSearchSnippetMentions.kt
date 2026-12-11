package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.MentionComposer
import dev.ipf.whitenoise.android.core.SnippetHighlight
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

/**
 * Extracts mentions from a global search snippet, recognizing a leading-ellipsis boundary (`…@npub1…`) produced
 * when the snippet window clips directly before a mention token. When [allowedMentionBech32s] is provided from
 * MDK's parsed `contentTokens`, only mentions present in that set (or right-clipped prefixes of them) are
 * relabeled, so mentions inside fenced code blocks stay raw. Cut references never reach [decodeNpub].
 */
internal fun searchSnippetMentions(
    text: String,
    allowedMentionBech32s: Set<String>? = null,
    decodeNpub: (String) -> String?,
): List<ChatDraftMention> {
    if (allowedMentionBech32s?.isEmpty() == true) return emptyList()
    val scanText = if (text.startsWith('\u2026')) " " + text.substring(1) else text
    val parsed = chatDraftMentions(scanText, decodeNpub)
    return if (allowedMentionBech32s == null) {
        parsed
    } else {
        parsed.filter { mention -> isAllowedSnippetMention(mention, allowedMentionBech32s) }
    }
}

/** Keeps complete parsed mentions or right-clipped prefixes of them when MDK token metadata is present. */
private fun isAllowedSnippetMention(
    mention: ChatDraftMention,
    allowedMentionBech32s: Set<String>,
): Boolean =
    mention.npub in allowedMentionBech32s ||
        (mention.accountIdHex == null && allowedMentionBech32s.any { it.startsWith(mention.npub) })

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
                val label = snippetMentionLabel(mention, text, origEnd, displayName)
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

/** Formats a snippet mention label, dropping `...` when the snippet's own `…` follows a cut token. */
private fun snippetMentionLabel(
    mention: ChatDraftMention,
    text: String,
    origEnd: Int,
    displayName: (String) -> String?,
): String {
    val label = MentionComposer.chipDisplayLabel(mention.npub, mention.accountIdHex?.let(displayName))
    val clippedBySnippetEllipsis =
        mention.accountIdHex == null && origEnd < text.length && text[origEnd] == '\u2026'
    return if (clippedBySnippetEllipsis) label.removeSuffix("...") else label
}

/** Maps an original highlight boundary across one rewritten mention span, or returns null if it lies after the span. */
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
    allowedMentionBech32s: Set<String>? = null,
): SnippetHighlight {
    val firstMention = firstPickerMentionStart(snippet.text, allowLeadingEllipsis = true)
    if (firstMention < 0 || allowedMentionBech32s?.isEmpty() == true) return snippet

    val parsed =
        rememberDecodedPreviewMentions(
            text = snippet.text,
            appState = appState,
            accountRef = accountRef,
            cacheKey = allowedMentionBech32s,
            extract = { text, decode -> searchSnippetMentions(text, allowedMentionBech32s, decode) },
        )
    return remember(appState, accountRef, snippet, parsed, allowedMentionBech32s) {
        derivedStateOf {
            parsed?.let { mentions ->
                resolveSearchSnippetMentions(snippet, mentions) {
                    appState.contactDisplayNameCachedOrNull(accountRef, it)
                }
            } ?: abbreviatedPendingSnippet(snippet, allowedMentionBech32s)
        }
    }.value
}

/** Abbreviates only the mention tokens before off-main decoding finishes, keeping matched prose visible. */
internal fun abbreviatedPendingSnippet(
    snippet: SnippetHighlight,
    allowedMentionBech32s: Set<String>? = null,
): SnippetHighlight {
    val pendingMentions = searchSnippetMentions(snippet.text, allowedMentionBech32s) { null }
    return resolveSearchSnippetMentions(snippet, pendingMentions) { null }
}
