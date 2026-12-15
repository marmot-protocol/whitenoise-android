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
    val resolvedByKey = group.associate { it.pubkeyHex to (twoWordByKey[it.pubkeyHex] ?: baseInitial) }
    val byResolvedMonogram = group.groupBy { resolvedByKey.getValue(it.pubkeyHex) }
    val paletteSize = AvatarPalette.colors.size
    val takenMarks =
        byResolvedMonogram.values
            .filter { it.size == 1 }
            .mapTo(mutableSetOf()) { singleton ->
                val entry = singleton.single()
                val preferred = avatarPaletteIndex(entry.pubkeyHex.hashCode(), paletteSize)
                resolvedByKey.getValue(entry.pubkeyHex) to preferred
            }
    val resolvedMarks = mutableMapOf<String, AgentFallbackMark>()
    for ((monogram, subgroup) in byResolvedMonogram.entries.sortedBy { it.key }) {
        if (subgroup.size > 1) {
            assignDistinctSubgroupMarks(baseInitial, monogram, subgroup, takenMarks, resolvedMarks)
        }
    }
    for (entry in group) {
        val mark =
            resolvedMarks[entry.pubkeyHex]
                ?: twoWordByKey[entry.pubkeyHex]?.let { AgentFallbackMark(monogram = it) }
        if (mark != null) out[entry.pubkeyHex] = mark
    }
}

private fun assignDistinctSubgroupMarks(
    baseInitial: String,
    subgroupMonogram: String,
    subgroup: List<AgentSelectorEntry>,
    takenMarks: MutableSet<Pair<String, Int>>,
    out: MutableMap<String, AgentFallbackMark>,
) {
    val paletteSize = AvatarPalette.colors.size
    val usedCount = IntArray(paletteSize)
    for (entry in subgroup.sortedBy { it.pubkeyHex }) {
        val preferred = avatarPaletteIndex(entry.pubkeyHex.hashCode(), paletteSize)
        val minCount = usedCount.min()
        val chosen =
            (0 until paletteSize)
                .map { (preferred + it) % paletteSize }
                .first { usedCount[it] == minCount }
        val reuseTier = usedCount[chosen]
        usedCount[chosen] = reuseTier + 1
        val finalMonogram =
            if (reuseTier == 0 && (subgroupMonogram to chosen) !in takenMarks) {
                subgroupMonogram
            } else {
                nextOverflowMonogram(baseInitial, reuseTier + 1, chosen, takenMarks)
            }
        takenMarks.add(finalMonogram to chosen)
        out[entry.pubkeyHex] = AgentFallbackMark(monogram = finalMonogram, paletteIndex = chosen)
    }
}

private fun nextOverflowMonogram(
    baseInitial: String,
    startNumber: Int,
    paletteIndex: Int,
    takenMarks: Set<Pair<String, Int>>,
): String {
    var number = startNumber.coerceAtLeast(2)
    while (("$baseInitial$number" to paletteIndex) in takenMarks) {
        number += 1
    }
    return "$baseInitial$number"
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
