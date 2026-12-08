package dev.ipf.whitenoise.android.core.agent

/**
 * [text] addressed to an agent: its mention first, as the mention picker writes it, so the agent hears the message in a
 * group. Unchanged when there is no agent, the text is blank, or it already names the agent anywhere.
 */
internal fun addressedToAgent(
    text: String,
    agentNpub: String?,
): String {
    if (agentNpub.isNullOrBlank() || text.isBlank()) return text
    if (text.contains(agentNpub, ignoreCase = true)) return text
    return "@$agentNpub $text"
}
