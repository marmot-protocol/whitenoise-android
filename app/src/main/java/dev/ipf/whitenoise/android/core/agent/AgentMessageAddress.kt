package dev.ipf.whitenoise.android.core.agent

/**
 * [text] addressed to an agent: its mention first, as the mention picker writes it, so the agent hears the message in a
 * group. The mention takes a line of its own before a leading Markdown block. Unchanged when there is no agent, the
 * text is blank, it already names the agent anywhere, or it is an agent command, which already names its agent.
 */
internal fun addressedToAgent(
    text: String,
    agentNpub: String?,
): String {
    val named = agentNpub.isNullOrBlank() || text.contains(agentNpub, ignoreCase = true)
    val separator = if (BlockStart.containsMatchIn(text)) "\n" else " "
    return if (named || text.isBlank() || isCommand(text)) text else "@$agentNpub$separator$text"
}

/** A `/command` draft, after any mentions the command picker put in front of it. */
private fun isCommand(text: String): Boolean = text.replaceFirst(LeadingMentions, "").startsWith('/')

private val LeadingMentions = Regex("""^(\s*(@|nostr:)npub1[0-9a-z]+)*\s*""", RegexOption.IGNORE_CASE)

/** A code fence, quote, list item, heading or indented code: Markdown blocks that only open at the start of a line. */
private val BlockStart = Regex("""^( {4}|\t| {0,3}(```|~~~|>|[-*+]\s|\d{1,9}[.)]\s|#{1,6}\s))""")
