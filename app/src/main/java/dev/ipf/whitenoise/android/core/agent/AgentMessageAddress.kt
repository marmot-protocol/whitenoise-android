package dev.ipf.whitenoise.android.core.agent

/**
 * [text] addressed to an agent: its mention first, as the mention picker writes it, so the agent hears the message in a
 * group. Unchanged when there is no agent, the text is blank, it already names the agent anywhere, or it is an agent
 * command, which already names the agent it was picked for.
 */
internal fun addressedToAgent(
    text: String,
    agentNpub: String?,
): String {
    val named = agentNpub.isNullOrBlank() || text.contains(agentNpub, ignoreCase = true)
    return if (named || text.isBlank() || isCommand(text)) text else "@$agentNpub $text"
}

/** A `/command` draft, after any mentions the command picker put in front of it. */
private fun isCommand(text: String): Boolean = text.replaceFirst(LeadingMentions, "").startsWith('/')

private val LeadingMentions = Regex("""^(\s*(@|nostr:)npub1[0-9a-z]+)*\s*""", RegexOption.IGNORE_CASE)
