package dev.ipf.whitenoise.android.core.agent

/**
 * [text] addressed to an agent: its mention first, as the mention picker writes it, so the agent hears the message in a
 * group. A blank line parts the mention from a leading Markdown block. Unchanged when there is no agent, the
 * text is blank, it already names the agent as a whole npub, or it is a command the picker wrote after another agent's
 * mention. A `/command` typed without a mention gets the agent's mention, so an agent hears it.
 */
internal fun addressedToAgent(
    text: String,
    agentNpub: String?,
): String {
    if (agentNpub.isNullOrBlank() || text.isBlank() || isPickedCommand(text)) return text
    return if (namesNpub(text, agentNpub)) text else prependAgentMention(text, agentNpub)
}

/** Place a missing recipient before the draft, keeping line-sensitive Markdown on its own line. */
internal fun prependAgentMention(
    text: String,
    agentNpub: String,
): String {
    val separator = if (BlockStart.containsMatchIn(text)) "\n\n" else " "
    return "@$agentNpub$separator$text"
}

/** Whether [text] holds [npub] as a whole word, not inside a longer token. */
private fun namesNpub(
    text: String,
    npub: String,
): Boolean = Regex("(?<![0-9a-z])${Regex.escape(npub)}(?![0-9a-z])", RegexOption.IGNORE_CASE).containsMatchIn(text)

/** A `/command` after the mentions the command picker puts in front of it; that mention already names its agent. */
private fun isPickedCommand(text: String): Boolean = PickedCommand.containsMatchIn(text)

private val PickedCommand = Regex("""^\s*((@|nostr:)npub1[0-9a-z]+\s+)+/[^\s/]+(\s|$)""", RegexOption.IGNORE_CASE)

/**
 * Keep fences, quotes, tables, disclosures, lists, headings, thematic breaks and indented code at the start
 * of a line. Some blocks also need a blank line before them.
 */
private val BlockStart =
    Regex(
        """^( {4}|\t| {0,3}(```|~~~|(?i:<details>)|>|\||[-*+]\s|\d{1,9}[.)]\s|#{1,6}\s|""" +
            """([-*_])([ \t]*\3){2,}[ \t]*(\n|$)))""",
    )
