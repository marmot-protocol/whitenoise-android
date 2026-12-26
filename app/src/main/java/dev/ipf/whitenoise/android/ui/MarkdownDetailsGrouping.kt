package dev.ipf.whitenoise.android.ui

import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import java.util.Locale

/** One recognized `<details>` disclosure: optional summary label + the collapsed inline content. */
internal data class MarkdownDetailsSection(
    val summary: String?,
    val content: List<MarkdownInlineFfi>,
)

// Opening line: bare `<details>`, optionally carrying the `<summary>…</summary>` on the same line.
private val DETAILS_OPEN_LINE = Regex("(?i)^<details>\\s*(?:<summary>(.*)</summary>)?$")

// A `<summary>…</summary>` line of its own directly after the opening tag.
private val DETAILS_SUMMARY_LINE = Regex("(?i)^<summary>(.*)</summary>$")

private const val DETAILS_CLOSE_TAG = "</details>"

private fun isMarkdownLineBreak(inline: MarkdownInlineFfi): Boolean =
    when (inline) {
        MarkdownInlineFfi.SoftBreak, MarkdownInlineFfi.HardBreak -> true
        else -> false
    }

/**
 * Detects a GitHub-style `<details>`/`<summary>` disclosure written as one
 * paragraph. The engine's markdown parser does not recognize HTML, so the
 * markup arrives as literal per-line [MarkdownInlineFfi.Text] runs separated
 * by soft breaks; this matches that shape: an opening `<details>` line
 * (optionally carrying the summary), an optional `<summary>…</summary>` line
 * of its own, the hidden inline content, and a closing `</details>` line.
 * Anything else — no closing tag, tags sharing a line with content — is not a
 * disclosure and renders as the literal text it is.
 *
 * Known limitation: a blank line, or a construct that interrupts a paragraph
 * (list, heading, fence), inside the markup splits it across blocks; cross-block
 * reassembly is not attempted, so those documents render literally too.
 */
internal fun markdownDetailsSection(inlines: List<MarkdownInlineFfi>): MarkdownDetailsSection? {
    val nodes = markdownVisibleSiblings(inlines)
    val openMatch =
        (nodes.firstOrNull() as? MarkdownInlineFfi.Text)
            ?.content
            ?.trim()
            ?.let { DETAILS_OPEN_LINE.matchEntire(it) }
    val closed =
        nodes.size > 1 &&
            (nodes.last() as? MarkdownInlineFfi.Text)?.content?.trim().equals(DETAILS_CLOSE_TAG, ignoreCase = true)
    if (openMatch == null || !closed) return null
    var summary = openMatch.groupValues[1].trim().takeIf { it.isNotEmpty() }
    var content = nodes.subList(1, nodes.size - 1).dropWhile(::isMarkdownLineBreak).dropLastWhile(::isMarkdownLineBreak)
    if (summary == null && openMatch.groups[1] == null) {
        val summaryLine =
            (content.firstOrNull() as? MarkdownInlineFfi.Text)
                ?.content
                ?.trim()
                ?.let { DETAILS_SUMMARY_LINE.matchEntire(it) }
        if (summaryLine != null) {
            summary = summaryLine.groupValues[1].trim().takeIf { it.isNotEmpty() }
            content = content.drop(1).dropWhile(::isMarkdownLineBreak)
        }
    }
    return MarkdownDetailsSection(summary, content)
}

/**
 * A message's blocks grouped so a `<details>` disclosure that spans several
 * blocks (the canonical GitHub form: a blank line after `</summary>`, then
 * lists/code/quotes, then `</details>`) collapses as one unit. The engine emits
 * no HTML block, so the tags arrive as literal-text paragraphs around ordinary
 * content blocks; this reassembles them.
 */
internal sealed interface MarkdownRenderGroup {
    data class Plain(
        val block: MarkdownBlockFfi,
    ) : MarkdownRenderGroup

    data class Details(
        val summary: String?,
        val content: List<MarkdownBlockFfi>,
    ) : MarkdownRenderGroup
}

private data class MarkdownDetailsOpen(
    val summary: String?,
)

/**
 * Render groups plus, for each one, the index of the source block it starts at.
 * A `<details>` group swallows a variable number of blocks, so group position
 * alone can't index per-block source metadata like `blankLinesBefore` (#1719).
 */
internal data class MarkdownGroupedBlocks(
    val groups: List<MarkdownRenderGroup>,
    val sourceIndices: List<Int>,
)

/**
 * Groups [blocks] as [groupMarkdownDetailsBlocks] does, recording each group's first source block. Each block is
 * classified once and every opener's close found in one pass, so the work stays linear in the blocks and their lines;
 * scanning forward from every unclosed opener re-read every later paragraph (#6393).
 */
internal fun groupMarkdownDetailsBlocksWithSource(blocks: List<MarkdownBlockFfi>): MarkdownGroupedBlocks {
    val roles = blocks.map(::markdownDetailsRole)
    val closeIndices = markdownDetailsCloseIndices(roles)
    val out = ArrayList<MarkdownRenderGroup>()
    val sources = ArrayList<Int>()
    var index = 0
    while (index < blocks.size) {
        val opener = (roles[index] as? MarkdownDetailsRole.Opener)?.open
        val closeIndex = if (opener == null) -1 else closeIndices[index]
        sources += index
        if (opener == null || closeIndex < 0) {
            out += MarkdownRenderGroup.Plain(blocks[index])
            index += 1
        } else {
            val content = ArrayList<MarkdownBlockFfi>(blocks.subList(index + 1, closeIndex))
            stripTrailingDetailsClose(blocks[closeIndex])?.let { content += it }
            out += MarkdownRenderGroup.Details(opener.summary, content)
            index = closeIndex + 1
        }
    }
    return MarkdownGroupedBlocks(out, sources)
}

/**
 * Reassemble multi-block `<details>` groups. A self-contained single-paragraph
 * disclosure is left as a Plain block — [MarkdownBlockView] renders that case
 * inline via [markdownDetailsSection]. An opener with no matching close renders
 * literally (stays Plain), so unterminated markup never swallows the rest.
 */
@Suppress("MaxLineLength")
internal fun groupMarkdownDetailsBlocks(blocks: List<MarkdownBlockFfi>): List<MarkdownRenderGroup> = groupMarkdownDetailsBlocksWithSource(blocks).groups

/** What one block means to `<details>` grouping, decided once per block. */
private sealed interface MarkdownDetailsRole {
    /** A multi-block opener carrying its summary. */
    data class Opener(
        val open: MarkdownDetailsOpen,
    ) : MarkdownDetailsRole

    /**
     * A complete one-paragraph disclosure. It owns its closing tag and is rendered inline by MarkdownBlockView, so it
     * must not close a surrounding multi-block disclosure.
     */
    data object SelfContained : MarkdownDetailsRole

    /** A paragraph whose last line ends with `</details>`. */
    data object Close : MarkdownDetailsRole

    /** Anything else. */
    data object Other : MarkdownDetailsRole
}

/**
 * Classifies [block] as an opener, a self-contained disclosure or a close, in that order of precedence. A
 * self-contained disclosure is never an opener, so it is ruled out first.
 */
private fun markdownDetailsRole(block: MarkdownBlockFfi): MarkdownDetailsRole {
    val paragraph = block as? MarkdownBlockFfi.Paragraph ?: return MarkdownDetailsRole.Other
    return if (markdownDetailsSection(paragraph.inlines) != null) {
        MarkdownDetailsRole.SelfContained
    } else {
        markdownDetailsLinesRole(markdownVisibleSiblings(paragraph.inlines).filterNot(::isMarkdownLineBreak))
    }
}

/**
 * Classifies the visible [lines] of a paragraph that is not a self-contained disclosure. An opener is a paragraph
 * whose only lines are the `<details>` tag (optional same-line summary) and optionally an own-line `<summary>`.
 * Residual content on the opening paragraph is not the canonical multi-block form and renders literally.
 */
private fun markdownDetailsLinesRole(lines: List<MarkdownInlineFfi>): MarkdownDetailsRole {
    val opener = detailsOpenFromLines(lines)
    val lastLine = (lines.lastOrNull() as? MarkdownInlineFfi.Text)?.content?.trim()
    return when {
        opener != null -> MarkdownDetailsRole.Opener(opener)
        lastLine?.endsWith(DETAILS_CLOSE_TAG, ignoreCase = true) == true -> MarkdownDetailsRole.Close
        else -> MarkdownDetailsRole.Other
    }
}

/** Returns the parsed opener lines, or null when [lines] are not exactly a `<details>` opener. */
private fun detailsOpenFromLines(lines: List<MarkdownInlineFfi>): MarkdownDetailsOpen? {
    val openMatch =
        (lines.firstOrNull() as? MarkdownInlineFfi.Text)?.content?.trim()?.let { DETAILS_OPEN_LINE.matchEntire(it) }
            ?: return null
    val sameLineSummary = openMatch.groupValues[1].trim().takeIf { it.isNotEmpty() }
    val ownLineSummary =
        (lines.getOrNull(1) as? MarkdownInlineFfi.Text)?.content?.trim()?.let { DETAILS_SUMMARY_LINE.matchEntire(it) }
    return when {
        sameLineSummary != null -> if (lines.size == 1) MarkdownDetailsOpen(sameLineSummary) else null
        lines.size == 1 -> MarkdownDetailsOpen(null)
        lines.size == 2 && ownLineSummary != null ->
            MarkdownDetailsOpen(ownLineSummary.groupValues[1].trim().takeIf { it.isNotEmpty() })
        else -> null
    }
}

/**
 * Pairs every opener in [roles] with its close: the first later close not taken by an opener nested after it. An
 * unclosed inner opener still takes the next close, as the forward scan it replaces did. Unmatched openers get -1.
 */
private fun markdownDetailsCloseIndices(roles: List<MarkdownDetailsRole>): IntArray {
    val closes = IntArray(roles.size) { -1 }
    val openers = ArrayDeque<Int>()
    roles.forEachIndexed { index, role ->
        when (role) {
            is MarkdownDetailsRole.Opener -> openers.addLast(index)
            MarkdownDetailsRole.Close -> openers.removeLastOrNull()?.let { closes[it] = index }
            MarkdownDetailsRole.SelfContained, MarkdownDetailsRole.Other -> Unit
        }
    }
    return closes
}

// The closing paragraph minus its trailing </details>. Null when the paragraph
// is only the close tag (contributes no content). The close may sit alone or
// trail a content paragraph's last line.
@Suppress("ReturnCount")
private fun stripTrailingDetailsClose(block: MarkdownBlockFfi): MarkdownBlockFfi? {
    val inlines = (block as? MarkdownBlockFfi.Paragraph)?.inlines ?: return null
    val lastTextIndex = inlines.indexOfLast { it is MarkdownInlineFfi.Text }
    val lastText = inlines.getOrNull(lastTextIndex) as? MarkdownInlineFfi.Text ?: return null
    val stripped = stripClosingDetailsTag(lastText.content)
    val rebuilt =
        if (stripped.isBlank()) {
            inlines.subList(0, lastTextIndex).dropLastWhile(::isMarkdownLineBreak)
        } else {
            inlines.toMutableList().also { it[lastTextIndex] = MarkdownInlineFfi.Text(stripped) }
        }
    return rebuilt.takeIf { it.isNotEmpty() }?.let { MarkdownBlockFfi.Paragraph(it) }
}

private fun stripClosingDetailsTag(content: String): String {
    val trimmedEnd = content.trimEnd()
    val idx = trimmedEnd.lowercase(Locale.ROOT).lastIndexOf(DETAILS_CLOSE_TAG)
    return if (idx >= 0 && idx + DETAILS_CLOSE_TAG.length == trimmedEnd.length) {
        trimmedEnd.substring(0, idx).trimEnd()
    } else {
        content
    }
}
