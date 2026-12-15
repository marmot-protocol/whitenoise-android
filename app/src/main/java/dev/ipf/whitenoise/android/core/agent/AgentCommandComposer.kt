package dev.ipf.whitenoise.android.core.agent

import androidx.compose.runtime.Immutable
import dev.ipf.whitenoise.android.core.MentionComposer
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import java.util.Locale

internal const val MAX_AGENT_SESSION_COMMANDS = 256
internal const val MAX_AGENT_COMMAND_HINT_LENGTH = 120
internal const val MAX_AGENT_COMMAND_DESCRIPTION_LENGTH = 240
private val AGENT_COMMAND_NAME_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._:-]{0,63}$")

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
    /** True when [name] is a safe single-token command identifier without whitespace, slashes, or control chars. */
    fun isValidCommandName(name: String): Boolean = AGENT_COMMAND_NAME_REGEX.matches(name)

    /** Sanitizes a peer-supplied hint by stripping unsafe controls, collapsing whitespace, and capping length. */
    fun sanitizeHint(raw: String?): String = sanitizeMetadata(raw, MAX_AGENT_COMMAND_HINT_LENGTH).orEmpty()

    /** Sanitizes a peer-supplied command description, returning null when blank after cleaning. */
    fun sanitizeDescription(raw: String?): String? = sanitizeMetadata(raw, MAX_AGENT_COMMAND_DESCRIPTION_LENGTH)

    /** Returns a sanitized copy of [command], or null when its command token is invalid. */
    fun sanitizeCommand(command: AgentSessionCommand): AgentSessionCommand? =
        command.name.takeIf(::isValidCommandName)?.let { validName ->
            AgentSessionCommand(
                name = validName,
                hint = sanitizeHint(command.hint),
                description = sanitizeDescription(command.description),
            )
        }

    /** Drops invalid commands, sanitizes metadata, caps commands per agent, and omits empty sets. */
    fun sanitizeSets(sets: List<AgentCommandSet>): List<AgentCommandSet> =
        sets.mapNotNull { set ->
            set.commands
                .asSequence()
                .mapNotNull(::sanitizeCommand)
                .take(MAX_AGENT_SESSION_COMMANDS)
                .toList()
                .takeIf(List<AgentSessionCommand>::isNotEmpty)
                ?.let { validCommands -> set.copy(commands = validCommands) }
        }

    /**
     * The text typed after a leading `/` (or a leading `@npub1... /` mention prefix) while the caret is still inside
     * that command word, or null when the draft does not start a command there.
     */
    fun activeQuery(
        text: String,
        caret: Int,
    ): String? {
        val slashIndex = leadingAgentSlashIndex(text)
        if (slashIndex < 0 || caret < slashIndex + 1 || caret > text.length) return null
        return text.substring(slashIndex + 1, caret).takeIf { query -> query.none(Char::isWhitespace) }
    }

    /**
     * Each agent's commands whose name matches [query], case-insensitively: names that start with it first, then
     * names that contain it, each in the agent's order. Agents without a match are left out.
     */
    fun filter(
        query: String,
        sets: List<AgentCommandSet>,
    ): List<AgentCommandSet> = filterSanitized(query, sanitizeSets(sets))

    /** Filters already-sanitized [sets] for [query] without repeating command validation or metadata sanitization. */
    fun filterSanitized(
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
     * Puts `/name ` at the start of [text] (or directly after a leading `@npub1... ` mention), replacing the typed
     * `/prefix` word when [replaceTyped] is set, and leaves the caret after the space for the command's arguments.
     * A [mention] is inserted before the command the way the mention picker inserts one, unless the text already
     * mentions that member; the agent removes its own mention before reading the command. Invalid command tokens leave
     * [text] unchanged.
     */
    fun insert(
        text: String,
        replaceTyped: Boolean,
        command: AgentSessionCommand,
        mention: MentionComposer.Candidate? = null,
    ): MentionComposer.Insertion {
        if (!isValidCommandName(command.name)) return MentionComposer.Insertion(text, text.length)
        val leadingMention = leadingAgentMentionPrefix(text, mention)
        val body = text.substring(leadingMention.length)
        val rest =
            if (replaceTyped && body.startsWith('/')) {
                body.substring(body.indexOfFirst(Char::isWhitespace).takeIf { it >= 0 } ?: body.length)
            } else {
                body
            }
        val head = "/${command.name}"
        val withCommand = head + (if (rest.firstOrNull()?.isWhitespace() == true) "" else " ") + rest
        val caret = head.length + 1
        return finishAgentCommandInsertion(leadingMention, rest, withCommand, caret, mention)
    }

    /** Strips unsafe controls, collapses whitespace into single spaces, and caps [raw] to [maxLength] chars. */
    private fun sanitizeMetadata(
        raw: String?,
        maxLength: Int,
    ): String? {
        if (raw.isNullOrEmpty()) return null
        val cleaned =
            buildString(minOf(raw.length, maxLength)) {
                var pendingSpace = false
                for (ch in ProfileSanitizer.stripUnsafe(raw)) {
                    if (ch.isWhitespace() || ch.isISOControl()) {
                        pendingSpace = isNotEmpty()
                    } else {
                        if (pendingSpace) {
                            append(' ')
                            pendingSpace = false
                        }
                        append(ch)
                    }
                }
            }
        return cleaned.takeIf(String::isNotEmpty)?.let { ProfileSanitizer.safeTake(it, maxLength) }
    }
}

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
