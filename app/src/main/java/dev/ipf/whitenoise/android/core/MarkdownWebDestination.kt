package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MarkdownLinkVerdictFfi

/**
 * The destination of an MDK link, image or autolink that MDK labels `Web`, for code that fetches or lists it
 * instead of rendering a tap target; null for any other inline or label.
 */
internal fun MarkdownInlineFfi.webDestinationOrNull(): String? =
    when (this) {
        is MarkdownInlineFfi.Link -> verdict.previewUrl(classification)
        is MarkdownInlineFfi.Image -> dest.takeIf { classification == MarkdownLinkDestinationKindFfi.WEB }
        is MarkdownInlineFfi.Autolink -> verdict.previewUrl(classification)
        else -> null
    }

/** Never extract or fetch the source of a blocked link, or bypass confirmation via a preview. */
private fun MarkdownLinkVerdictFfi.previewUrl(classification: MarkdownLinkDestinationKindFfi): String? =
    (this as? MarkdownLinkVerdictFfi.External)
        ?.takeIf { classification == MarkdownLinkDestinationKindFfi.WEB && it.confirmationReasons.isEmpty() }
        ?.url

/**
 * The single empty Markdown AST every locally synthesized record shares.
 *
 * [MarkdownDocumentFfi] is a UniFFI data class whose `blankLinesBefore` field
 * is a `ByteArray`, and generated `equals` compares an array by identity. A
 * freshly allocated `ByteArray(0)` per projection therefore makes two
 * value-identical records unequal, which in turn makes the enclosing
 * [dev.ipf.whitenoise.android.state.ChatListItem] unequal and defeats Compose
 * skipping for every row the projection rebuilds. Sharing one instance keeps
 * repeated projections of unchanged rows structurally equal.
 *
 * MDK records are treated as immutable values across the app (rebuilt with
 * `copy`, never mutated in place), so a shared instance is safe to hand to any
 * number of records.
 */
internal val EMPTY_MARKDOWN_DOCUMENT: MarkdownDocumentFfi =
    MarkdownDocumentFfi(
        truncated = false,
        blocks = emptyList(),
        blankLinesBefore = ByteArray(0),
    )
