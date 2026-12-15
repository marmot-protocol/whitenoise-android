package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Immutable
import dev.ipf.whitenoise.android.core.formatIdentityMonogram
import dev.ipf.whitenoise.android.ui.common.allowedAvatarSource
import dev.ipf.whitenoise.android.ui.common.avatarPaletteIndex
import dev.ipf.whitenoise.android.ui.theme.AvatarPalette

private val WORD_WHITESPACE = Regex("\\s+")

/**
 * Fallback mark overrides for a shared-lab agent whose default one-letter contact avatar would collide with another
 * agent from the same lab: a two-word monogram (such as "CC" / "CR") when first initials match, and a distinct
 * [AvatarPalette] index when two-word monograms also match.
 */
@Immutable
internal data class AgentFallbackMark(
    val monogram: String? = null,
    val paletteIndex: Int? = null,
)

/**
 * Computes deterministic fallback marks for monogram-only agents in [sharedLabs] whose default initials collide.
 * Agents with an allowed profile picture are unaffected.
 */
internal fun sharedLabFallbackMarks(
    entries: List<AgentSelectorEntry>,
    sharedLabs: Set<AgentLab>,
): Map<String, AgentFallbackMark> {
    if (sharedLabs.isEmpty()) return emptyMap()
    val result = mutableMapOf<String, AgentFallbackMark>()
    for (lab in sharedLabs) {
        val monogramOnly =
            entries.filter { entry ->
                entry.lab == lab && allowedAvatarSource(entry.pictureUrl, entry.allowRemoteAvatarFetch) == null
            }
        val byFirstInitial = monogramOnly.groupBy { formatIdentityMonogram(it.name) }
        for ((baseInitial, group) in byFirstInitial) {
            if (group.size <= 1) continue
            disambiguateInitialGroup(baseInitial, group, result)
        }
    }
    return result
}

private fun disambiguateInitialGroup(
    baseInitial: String,
    group: List<AgentSelectorEntry>,
    out: MutableMap<String, AgentFallbackMark>,
) {
    val twoWordByKey = group.associate { it.pubkeyHex to twoWordMonogram(it.name) }
    val byResolvedMonogram = group.groupBy { twoWordByKey[it.pubkeyHex] ?: baseInitial }
    val paletteByKey = mutableMapOf<String, Int>()
    for (subgroup in byResolvedMonogram.values) {
        if (subgroup.size > 1) {
            assignDistinctPaletteIndices(subgroup, paletteByKey)
        }
    }
    for (entry in group) {
        val monogram = twoWordByKey[entry.pubkeyHex]
        val paletteIndex = paletteByKey[entry.pubkeyHex]
        if (monogram != null || paletteIndex != null) {
            out[entry.pubkeyHex] = AgentFallbackMark(monogram = monogram, paletteIndex = paletteIndex)
        }
    }
}

private fun assignDistinctPaletteIndices(
    subgroup: List<AgentSelectorEntry>,
    out: MutableMap<String, Int>,
) {
    val paletteSize = AvatarPalette.colors.size
    val used = mutableSetOf<Int>()
    for (entry in subgroup.sortedBy { it.pubkeyHex }) {
        val preferred = avatarPaletteIndex(entry.pubkeyHex.hashCode(), paletteSize)
        val chosen =
            (0 until paletteSize).map { (preferred + it) % paletteSize }.firstOrNull { it !in used }
                ?: preferred
        used.add(chosen)
        out[entry.pubkeyHex] = chosen
    }
}

/**
 * Two-letter monogram built from the first two words of [name] (such as "Claude Code" -> "CC" and
 * "Claude Reviewer" -> "CR"), or null when [name] has fewer than two words.
 */
internal fun twoWordMonogram(name: String): String? {
    val words = name.trim().split(WORD_WHITESPACE).filter { it.isNotBlank() }
    if (words.size < 2) return null
    val first = formatIdentityMonogram(words[0])
    val second = formatIdentityMonogram(words[1])
    return "$first$second"
}
