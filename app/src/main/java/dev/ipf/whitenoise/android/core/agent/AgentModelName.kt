package dev.ipf.whitenoise.android.core.agent

import java.util.Locale

/** The session setting that carries an agent's model. */
internal const val AGENT_MODEL_SETTING_ID = "model"

private const val CLAUDE_FAMILY = 1
private const val CLAUDE_MAJOR = 2
private const val CLAUDE_MINOR = 3

/**
 * `claude-opus-4-6`, `claude-sonnet-4-5-20250929`: family, version and an optional release date. Some agents put the
 * maker first (`anthropic/…`); any other provider before the slash makes the id unknown, so that provider stays
 * visible.
 */
private val claudeModelId = Regex("(?:anthropic/)?claude-([a-z]+)-(\\d{1,2})(?:-(\\d{1,2}))?(?:-\\d{8})?")

/** `gpt-5.1-codex` or `openai/gpt-5.1-codex`: a version and optional plain words. */
private val gptModelId = Regex("(?:openai/)?gpt-(\\d{1,2}(?:\\.\\d{1,2})?)((?:-[a-z]+)*)")

/**
 * A short name with its version for a model id of a known shape, or null for any other id. Presentation only: the
 * exact id is what the agent sent and what goes back to it.
 */
internal fun shortAgentModelName(id: String): String? =
    claudeModelId.matchEntire(id)?.groupValues?.let { parts ->
        val version = listOf(parts[CLAUDE_MAJOR], parts[CLAUDE_MINOR]).filter(String::isNotEmpty).joinToString(".")
        "${parts[CLAUDE_FAMILY].capitalized()} $version"
    } ?: gptModelId.matchEntire(id)?.groupValues?.let { (_, version, words) ->
        (listOf("GPT-$version") + words.split('-').filter(String::isNotEmpty).map { it.capitalized() })
            .joinToString(" ")
    }

/**
 * Names for the models of one list, keyed by exact id: the agent's own label, else [shortAgentModelName], else the id.
 * Two different ids never share a name; the ones that would are shown by their exact ids, and an id that then reads
 * like another model's name sends that model to its exact id too. Names that never clash stay. Ids that differ only in
 * characters the app does not show are told apart as [shownModelIds] says.
 */
internal fun agentModelNames(
    ids: List<String>,
    labels: Map<String, String>,
): Map<String, String> {
    val exact = shownModelIds(ids)
    val names = exact.mapValuesTo(LinkedHashMap()) { (id, plain) -> labels[id] ?: shortAgentModelName(id) ?: plain }
    // Every pass turns at least one more name into its id, so this ends.
    while (true) {
        val clashing =
            names.keys
                .groupBy { names.getValue(it).lowercase() }
                .values
                .filter { it.size > 1 }
                .flatten()
                .filter { names[it] != exact[it] }
        if (clashing.isEmpty()) return names
        clashing.forEach { names[it] = exact.getValue(it) }
    }
}

/**
 * What the app shows for each of [ids]: its sanitized text. An id that reads as it is always has its own text. Another
 * with that text shows the codes of the spaces around it, or a number when that does not tell it apart either.
 */
private fun shownModelIds(ids: List<String>): Map<String, String> {
    val plain = ids.distinct().associateWith { AgentItemSanitizer.singleLine(it, MAX_AGENT_PATH_LENGTH) }
    val taken = plain.keys.filterTo(HashSet()) { plain[it] == it }
    return plain.mapValues { (id, text) ->
        if (text == id) return@mapValues text
        val numbered = generateSequence(2) { it + 1 }.map { "$text ($it)" }
        (sequenceOf(text, exactAgentModelId(id)) + numbered).first(taken::add)
    }
}

/** [model] for display, with spaces around it, which would not show, written as their codes. */
internal fun exactAgentModelId(model: String): String {
    fun codes(spaces: String) = spaces.map { "\\u%04x".format(Locale.ROOT, it.code) }.joinToString("")
    val name = AgentItemSanitizer.singleLine(model, MAX_AGENT_PATH_LENGTH)
    return codes(model.takeWhile(Char::isWhitespace)) + name + codes(model.takeLastWhile(Char::isWhitespace))
}

/**
 * [exactAgentModelId] of two different models, or what the picker shows for them when one spells out the codes that
 * stand for the spaces of the other.
 */
internal fun exactAgentModelIds(
    first: String,
    second: String,
): Pair<String, String> {
    val exact = exactAgentModelId(first) to exactAgentModelId(second)
    if (exact.first != exact.second) return exact
    val shown = shownModelIds(listOf(first, second))
    return shown.getValue(first) to shown.getValue(second)
}

/** Upper-cases the first letter only, so "mini" reads "Mini". */
private fun String.capitalized(): String = replaceFirstChar(Char::uppercaseChar)
