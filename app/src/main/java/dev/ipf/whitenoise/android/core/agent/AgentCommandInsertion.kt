package dev.ipf.whitenoise.android.core.agent

import dev.ipf.whitenoise.android.core.MentionComposer

private const val MIN_NPUB_PREFIX_LENGTH = 6

/** Reads the leading mention token, including when a pasted mention is the whole draft. */
internal fun leadingAgentMentionNpub(text: String): String? {
    if (!text.startsWith("@npub1")) return null
    val end = text.indexOfFirst(Char::isWhitespace).takeIf { it >= 0 } ?: text.length
    val npub = text.substring(1, end)
    return npub.takeIf { end > MIN_NPUB_PREFIX_LENGTH && it.all { ch -> ch in 'a'..'z' || ch in '0'..'9' } }
}

/** Index of a command-starting `/` at position 0 or immediately after a leading `@npub1... ` mention, or -1. */
internal fun leadingAgentSlashIndex(text: String): Int {
    if (text.startsWith('/')) return 0
    val slash = leadingAgentMentionNpub(text)?.let { it.length + 2 }
    return slash?.takeIf { text.getOrNull(it) == '/' } ?: -1
}

/** Resolves any leading `@npub1... ` mention prefix ahead of a command or matching agent mention. */
internal fun leadingAgentMentionPrefix(
    text: String,
    mention: MentionComposer.Candidate?,
): String {
    val slashIndex = leadingAgentSlashIndex(text)
    val npub = leadingAgentMentionNpub(text)
    return when {
        slashIndex > 0 -> text.substring(0, slashIndex)
        npub != null && npub == mention?.npub -> text.substring(0, minOf(npub.length + 2, text.length))
        else -> ""
    }
}

/** Completes slash-command insertion with a single D-031 leading mention prefix when targeting a group agent. */
internal fun finishAgentCommandInsertion(
    leadingMention: String,
    rest: String,
    withCommand: String,
    caret: Int,
    mention: MentionComposer.Candidate?,
): MentionComposer.Insertion =
    when {
        leadingMention.isNotEmpty() -> {
            val prefix =
                when {
                    mention == null -> leadingMention
                    leadingMention.trimEnd() != "@${mention.npub}" && "@${mention.npub}" in rest -> ""
                    else -> "@${mention.npub} "
                }
            MentionComposer.Insertion(prefix + withCommand, prefix.length + caret)
        }
        mention == null || "@${mention.npub}" in rest -> MentionComposer.Insertion(withCommand, caret)
        else -> {
            val mentioned =
                MentionComposer.insertMention(
                    "@$withCommand",
                    MentionComposer.ActiveQuery(start = 0, query = ""),
                    mention,
                )
            MentionComposer.Insertion(mentioned.text, mentioned.selection + caret)
        }
    }
