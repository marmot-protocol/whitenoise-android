package dev.ipf.whitenoise.android.core.agent

import dev.ipf.whitenoise.android.core.MentionComposer

private const val MIN_NPUB_PREFIX_LENGTH = 6

/** Index of a command-starting `/` at position 0 or immediately after a leading `@npub1... ` mention, or -1. */
internal fun leadingAgentSlashIndex(text: String): Int =
    when {
        text.startsWith('/') -> 0
        !text.startsWith("@npub1") -> -1
        else -> {
            val space = text.indexOf(' ')
            val valid =
                space > MIN_NPUB_PREFIX_LENGTH &&
                    space + 1 < text.length &&
                    text[space + 1] == '/' &&
                    text.substring(1, space).all { it in 'a'..'z' || it in '0'..'9' }
            if (valid) space + 1 else -1
        }
    }

/** The npub of a leading `@npub1... ` mention directly followed by a command `/`, or null. */
internal fun leadingAgentMentionNpub(text: String): String? {
    val slash = leadingAgentSlashIndex(text)
    return if (slash > 0) text.substring(1, slash - 1) else null
}

/** Resolves any leading `@npub1... ` mention prefix ahead of a command or matching agent mention. */
internal fun leadingAgentMentionPrefix(
    text: String,
    mention: MentionComposer.Candidate?,
): String {
    val slashIndex = leadingAgentSlashIndex(text)
    return when {
        slashIndex > 0 -> text.substring(0, slashIndex)
        mention != null && text.startsWith("@${mention.npub} ") -> "@${mention.npub} "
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
                    "@${mention.npub}" in leadingMention -> leadingMention
                    "@${mention.npub}" in rest -> ""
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
