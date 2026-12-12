package dev.ipf.whitenoise.android.ui

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextDirection
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.whitenoise.android.core.ProfileSanitizer

/** Builds the styled preview [AnnotatedString] with identity-scoped mention emoji and message-scoped prose emoji. */
internal fun buildPreviewAnnotatedString(
    document: MarkdownDocumentFfi,
    projection: MarkdownPreviewProjection,
    codeStyle: SpanStyle,
    applyProfileDirection: Boolean,
): AnnotatedString =
    EmojiShortcodes.annotate(
        buildAnnotatedString {
            append(projection.text)
            if (applyProfileDirection && length > 0 && markdownDocumentProfileReferenceBech32s(document).isNotEmpty()) {
                addStyle(ParagraphStyle(textDirection = TextDirection.Content), 0, length)
            }
            projection.ranges.forEach { range ->
                val style =
                    when (range.style) {
                        MarkdownPreviewStyle.Code -> codeStyle
                        MarkdownPreviewStyle.Bold, MarkdownPreviewStyle.ProfileMention ->
                            SpanStyle(fontWeight = FontWeight.Bold)
                        MarkdownPreviewStyle.Italic -> SpanStyle(fontStyle = FontStyle.Italic)
                        MarkdownPreviewStyle.Strike -> SpanStyle(textDecoration = TextDecoration.LineThrough)
                        MarkdownPreviewStyle.Timestamp -> SpanStyle()
                    }
                addStyle(style, range.start, range.end)
                when (range.style) {
                    MarkdownPreviewStyle.Code ->
                        addStringAnnotation(EmojiShortcodes.LITERAL_TAG, "", range.start, range.end)
                    MarkdownPreviewStyle.ProfileMention ->
                        addIdentityEmojiAnnotations(projection.text, range.start, range.end)
                    else -> Unit
                }
                range.timestampToken?.let { token ->
                    addStringAnnotation(TIMESTAMP_TAG, token, range.start, range.end)
                    addStringAnnotation(
                        markdownTimestampInlineContentTag,
                        "markdown-timestamp-clock:" + token,
                        range.start,
                        range.start + 1,
                    )
                }
            }
        },
    )

/**
 * Resolves profile mentions in raw plaintext, clips to [maxLength] on a safe boundary before annotating,
 * and scopes resolved mention shortcodes to identity-only artwork while annotating prose normally.
 */
internal fun resolveMentionsInPlaintextAnnotated(
    text: String,
    resolver: ((String) -> String?)?,
    maxLength: Int = MARKDOWN_PREVIEW_MAX_LENGTH,
): AnnotatedString {
    val sanitized = ProfileSanitizer.stripUnsafeDisplayText(text)
    val mentionRanges = mutableListOf<IntRange>()
    val resolved = StringBuilder()
    var cursor = 0
    for (match in PLAINTEXT_PROFILE_MENTION.findAll(sanitized)) {
        resolved.append(sanitized, cursor, match.range.first)
        val bech32 = match.groupValues[2]
        val relayHintSuffix = match.value.removePrefix(match.groupValues[1] + bech32)
        val trailingPunctuation =
            relayHintSuffix
                .takeIf { it.startsWith("?relay=", ignoreCase = true) }
                ?.takeLastWhile { it in PLAINTEXT_RELAY_HINT_TRAILING_PUNCTUATION }
                .orEmpty()
        val resolvedName = resolver?.invoke(bech32)
        val start = resolved.length
        resolved.append('@')
        resolved.append(resolvedName ?: shortenedBech32(bech32))
        if (resolvedName != null) mentionRanges += start until resolved.length
        resolved.append(trailingPunctuation)
        cursor = match.range.last + 1
    }
    resolved.append(sanitized, cursor, sanitized.length)
    val clipped = resolved.toString().previewTake(maxLength)
    return EmojiShortcodes.annotate(
        buildAnnotatedString {
            append(clipped)
            for (range in mentionRanges) {
                if (range.first >= clipped.length) break
                val end = minOf(range.last + 1, clipped.length)
                if (end > range.first) addIdentityEmojiAnnotations(clipped, range.first, end)
            }
        },
    )
}

/** Copies identity-scoped emoji and literal annotations for [text] slice `[start, end)` shifted by [start]. */
private fun AnnotatedString.Builder.addIdentityEmojiAnnotations(
    text: String,
    start: Int,
    end: Int,
) {
    val annotated = EmojiShortcodes.annotate(AnnotatedString(text.substring(start, end)), identityOnly = true)
    annotated.getStringAnnotations(0, annotated.length).forEach { ann ->
        if (ann.tag == EmojiShortcodes.inlineContentTag || ann.tag == EmojiShortcodes.LITERAL_TAG) {
            addStringAnnotation(ann.tag, ann.item, start + ann.start, start + ann.end)
        }
    }
}

/**
 * Clips inert preview text [this] to [maxLength] on a safe grapheme boundary and drops any inline-content
 * annotation whose original span extended past the cut so half-clipped `:mar` never draws artwork.
 * Does not preserve interactive `LinkAnnotation` entries.
 */
internal fun AnnotatedString.clipPreviewDroppingSplitInlineContent(maxLength: Int): AnnotatedString {
    if (length <= maxLength) return this
    val cut = text.previewTake(maxLength).length
    val clipped = subSequence(0, cut)
    val splitInline =
        getStringAnnotations(EmojiShortcodes.inlineContentTag, 0, length).any {
            it.start < cut && it.end > cut
        }
    return if (!splitInline) {
        clipped
    } else {
        buildAnnotatedString {
            append(clipped.text)
            clipped.spanStyles.forEach { addStyle(it.item, it.start, it.end) }
            clipped.paragraphStyles.forEach { addStyle(it.item, it.start, it.end) }
            getStringAnnotations(0, length).forEach { ann ->
                if (ann.start < cut) {
                    val keep = ann.tag != EmojiShortcodes.inlineContentTag || ann.end <= cut
                    if (keep) addStringAnnotation(ann.tag, ann.item, ann.start, minOf(ann.end, cut))
                }
            }
        }
    }
}
