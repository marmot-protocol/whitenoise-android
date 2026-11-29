package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.whitenoise.android.ui.parseMarkdownOrEmptyDocument
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

/**
 * Returns only the Markdown document that belongs to [bodyText]. An edited
 * message supplies [overrideDocument]; while that parse is pending or empty,
 * the current edited body must stay plain rather than reusing the original
 * message's stale document. A truncated parse describes only a prefix, so the
 * caller must use the full body when no complete document is available.
 */
internal fun messageMarkdownDocumentForDisplayedBody(
    bodyText: String?,
    recordPlaintext: String,
    storedDocument: MarkdownDocumentFfi,
    overrideDocument: MarkdownDocumentFfi?,
    deleted: Boolean,
    persistedFailure: Boolean,
): MarkdownDocumentFfi? =
    (overrideDocument ?: storedDocument).takeIf { document ->
        bodyText != null &&
            !deleted &&
            !persistedFailure &&
            !document.truncated &&
            document.blocks.isNotEmpty() &&
            (bodyText == recordPlaintext || overrideDocument != null)
    }

/**
 * Keeps the rendered document tied to the exact body currently on screen.
 *
 * Confirming an optimistic send can replace its locally parsed record with a
 * timeline record whose Markdown hydration has not arrived yet. In that state
 * [messageMarkdownDocumentForDisplayedBody] correctly refuses stale tokens,
 * but a long message opened through Read More must not regress to literal
 * Markdown. Parse the displayed body as a body-keyed fallback and let the
 * authoritative stored/edited document take over as soon as it is available.
 * MDK applies the same input cap to stored and on-demand parses. When tokens
 * for this body already hit that cap, render the complete source as plain text.
 */
@Composable
internal fun rememberMessageMarkdownDocumentForDisplayedBody(
    messageIdHex: String,
    bodyText: String?,
    recordPlaintext: String,
    storedDocument: MarkdownDocumentFfi,
    overrideDocument: MarkdownDocumentFfi?,
    deleted: Boolean,
    persistedFailure: Boolean,
    fallbackParsingEnabled: Boolean,
    parseMarkdown: suspend (String) -> MarkdownDocumentFfi,
): MarkdownDocumentFfi? {
    val authoritativeDocument =
        messageMarkdownDocumentForDisplayedBody(
            bodyText = bodyText,
            recordPlaintext = recordPlaintext,
            storedDocument = storedDocument,
            overrideDocument = overrideDocument,
            deleted = deleted,
            persistedFailure = persistedFailure,
        )
    val availableDocument = overrideDocument ?: storedDocument
    val hitMarkdownCap = availableDocument.truncated && (bodyText == recordPlaintext || overrideDocument != null)
    val fallbackSource =
        bodyText?.takeIf {
            authoritativeDocument == null &&
                !hitMarkdownCap &&
                fallbackParsingEnabled &&
                !deleted &&
                !persistedFailure &&
                it.isNotBlank()
        }
    var fallbackDocument by remember(messageIdHex, fallbackSource) {
        mutableStateOf<MarkdownDocumentFfi?>(null)
    }
    // Without a fallback source the document state is keyed back to null, so only a parse needs an effect.
    if (fallbackSource != null) {
        LaunchedEffect(messageIdHex, fallbackSource) {
            val parsed = parseMarkdownOrEmptyDocument(fallbackSource, parseMarkdown)
            coroutineContext.ensureActive()
            fallbackDocument = parsed.takeIf { !it.truncated && it.blocks.isNotEmpty() }
        }
    }
    return authoritativeDocument ?: fallbackDocument
}

/** Only one ordinary text leaf can share the accepted composer's actual ink geometry. */
internal fun isSinglePlainSendParagraph(document: MarkdownDocumentFfi): Boolean {
    if (document.truncated || document.blankLinesBefore.any { it.toInt() != 0 }) return false
    val paragraph = document.blocks.singleOrNull() as? MarkdownBlockFfi.Paragraph
    return paragraph?.inlines?.all {
        it is MarkdownInlineFfi.Text || it == MarkdownInlineFfi.SoftBreak || it == MarkdownInlineFfi.HardBreak
    } == true
}
