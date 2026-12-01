package dev.ipf.whitenoise.android.core.agent

import androidx.compose.runtime.Immutable
import dev.ipf.whitenoise.android.core.MentionComposer
import java.util.Locale

/** One agent's slash commands, from its latest session item in the chat. */
@Immutable
data class AgentCommandSet(
    val agentPubkeyHex: String,
    val agentName: String,
    val commands: List<AgentSessionCommand>,
)

/**
 * Pure logic for the composer's slash-command list. A slash command is a plain message that starts with `/`
 * (marmot-agents D-031), so completing one only rewrites the draft text.
 */
internal object AgentCommandComposer {
    /**
     * The text typed after a leading `/` while the caret is still inside that first word, or null when the draft does
     * not start a command there.
     */
    fun activeQuery(
        text: String,
        caret: Int,
    ): String? {
        if (!text.startsWith('/') || caret < 1 || caret > text.length) return null
        return text.substring(1, caret).takeIf { query -> query.none(Char::isWhitespace) }
    }

    /**
     * Each agent's commands whose name matches [query], case-insensitively: names that start with it first, then
     * names that contain it, each in the agent's order. Agents without a match are left out.
     */
    fun filter(
        query: String,
        sets: List<AgentCommandSet>,
    ): List<AgentCommandSet> {
        val q = query.lowercase(Locale.ROOT)
        return sets.mapNotNull { set ->
            val names = set.commands.map { it.name.lowercase(Locale.ROOT) }
            val prefix = set.commands.filterIndexed { index, _ -> names[index].startsWith(q) }
            val contains = set.commands.filterIndexed { index, _ -> !names[index].startsWith(q) && q in names[index] }
            (prefix + contains).takeIf { it.isNotEmpty() }?.let { set.copy(commands = it) }
        }
    }

    /**
     * Puts `/name ` at the start of [text], replacing the typed `/prefix` word when [replaceTyped] is set, and leaves
     * the caret after the space for the command's arguments. A [mention] is inserted before the command the way the
     * mention picker inserts one, unless the text already mentions that member; the agent removes its own mention
     * before reading the command.
     */
    fun insert(
        text: String,
        replaceTyped: Boolean,
        command: AgentSessionCommand,
        mention: MentionComposer.Candidate? = null,
    ): MentionComposer.Insertion {
        val rest =
            if (replaceTyped && text.startsWith('/')) {
                text.substring(text.indexOfFirst(Char::isWhitespace).takeIf { it >= 0 } ?: text.length)
            } else {
                text
            }
        val head = "/${command.name}"
        val withCommand = head + (if (rest.firstOrNull()?.isWhitespace() == true) "" else " ") + rest
        val caret = head.length + 1
        if (mention == null || "@${mention.npub}" in rest) return MentionComposer.Insertion(withCommand, caret)
        val mentioned =
            MentionComposer.insertMention("@$withCommand", MentionComposer.ActiveQuery(start = 0, query = ""), mention)
        return MentionComposer.Insertion(mentioned.text, mentioned.selection + caret)
    }
}
