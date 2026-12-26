package dev.ipf.whitenoise.android.core.agent

/** Place a missing recipient before the draft, keeping line-sensitive Markdown on its own line. */
internal fun prependAgentMention(
    text: String,
    agentNpub: String,
): String {
    if (text.isBlank()) return "@$agentNpub"
    val separator = if (BlockStart.containsMatchIn(text)) "\n\n" else " "
    return "@$agentNpub$separator$text"
}

/**
 * Keep fences, quotes, tables, disclosures, lists, headings, thematic breaks and indented code at the start
 * of a line. Some blocks also need a blank line before them.
 */
private val BlockStart =
    Regex(
        """^( {4}|\t| {0,3}(```|~~~|(?i:<details>)|>|\||[-*+]\s|\d{1,9}[.)]\s|#{1,6}\s|""" +
            """([-*_])([ \t]*\3){2,}[ \t]*(\n|$)))""",
    )
