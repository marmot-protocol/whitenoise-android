package dev.ipf.whitenoise.android.core.agent

/**
 * [text] addressed to an agent: its mention first, as the mention picker writes it, so the agent hears the message in a
 * group. A blank line parts the mention from a leading Markdown block. Unchanged when there is no agent, the
 * text is blank, it already names the agent as a whole npub, or it is an agent command, which already names its agent.
 */
internal fun addressedToAgent(
    text: String,
    agentNpub: String?,
): String {
    val named = agentNpub.isNullOrBlank() || namesNpub(text, agentNpub)
    val separator = if (BlockStart.containsMatchIn(text)) "\n\n" else " "
    return if (named || text.isBlank() || isCommand(text)) text else "@$agentNpub$separator$text"
}

/** Whether [text] holds [npub] as a whole word, not inside a longer token. */
private fun namesNpub(
    text: String,
    npub: String,
): Boolean = Regex("(?<![0-9a-z])${Regex.escape(npub)}(?![0-9a-z])", RegexOption.IGNORE_CASE).containsMatchIn(text)

/** A `/command` draft, after any mentions the command picker put in front of it; a path like `/tmp/x` is not one. */
private fun isCommand(text: String): Boolean = CommandStart.containsMatchIn(text.replaceFirst(LeadingMentions, ""))

private val LeadingMentions = Regex("""^(\s*(@|nostr:)npub1[0-9a-z]+)*\s*""", RegexOption.IGNORE_CASE)

private val CommandStart = Regex("""^/[^\s/]+(\s|$)""")

/**
 * A code fence, quote, list item, heading, thematic break or indented code: Markdown blocks that open only at the start
 * of a line, and some only after a blank line.
 */
private val BlockStart =
    Regex("""^( {4}|\t| {0,3}(```|~~~|>|[-*+]\s|\d{1,9}[.)]\s|#{1,6}\s|([-*_])([ \t]*\3){2,}[ \t]*(\n|$)))""")
