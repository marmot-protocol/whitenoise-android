package dev.ipf.whitenoise.android.ui.group

import dev.ipf.marmotkit.RelayProbeFfi
import dev.ipf.marmotkit.RelayProbeStatusFfi
import dev.ipf.whitenoise.android.state.RelayAddressAttention
import dev.ipf.whitenoise.android.state.canonicalRelayUrl
import dev.ipf.whitenoise.android.state.relayAddressAttention

/**
 * An admin's unsaved edit of a chat's routing relays (mdk#1369). Pure editing state: MDK validates the final list
 * and commits it, so these rules only give immediate feedback and keep obviously bad lists from being proposed.
 */
internal data class GroupRelayDraft(
    val relays: List<String>,
)

/** What one attempt to add an address to the draft did. */
internal sealed interface GroupRelayAddResult {
    data class Added(
        val draft: GroupRelayDraft,
    ) : GroupRelayAddResult

    /** Not a secure relay address the editor accepts (MDK would refuse it). */
    data object Invalid : GroupRelayAddResult

    /** The draft already names this relay, possibly spelled differently. */
    data object Duplicate : GroupRelayAddResult

    /** The draft already holds the routing component's maximum. */
    data object Full : GroupRelayAddResult
}

/** The relays a save would add and remove, compared by canonical address. */
internal data class GroupRelayDiff(
    val added: List<String>,
    val removed: List<String>,
) {
    val isEmpty: Boolean get() = added.isEmpty() && removed.isEmpty()
}

/** The routing component's relay limit (`NOSTR_ROUTING_MAX_RELAYS` in MDK). */
internal const val GROUP_RELAYS_MAX = 16

/** Starts a draft from the committed list, dropping blanks and repeated spellings of one relay. */
internal fun groupRelayDraftOf(committed: List<String>): GroupRelayDraft = GroupRelayDraft(groupRelayDisplayList(committed))

/** Adds [input] in canonical form, or says why it cannot be added. */
internal fun GroupRelayDraft.add(input: String): GroupRelayAddResult {
    val trimmed = input.trim()
    if (relayAddressAttention(trimmed) != RelayAddressAttention.None) return GroupRelayAddResult.Invalid
    val canonical = canonicalRelayUrl(trimmed) ?: return GroupRelayAddResult.Invalid
    if (relays.any { relayKey(it) == relayKey(canonical) }) return GroupRelayAddResult.Duplicate
    if (relays.size >= GROUP_RELAYS_MAX) return GroupRelayAddResult.Full
    return GroupRelayAddResult.Added(copy(relays = relays + canonical))
}

/** Removes [relay]; the last relay can never be removed, since a chat needs at least one. */
internal fun GroupRelayDraft.remove(relay: String): GroupRelayDraft = if (!canRemove()) this else copy(relays = relays.filterNot { it == relay })

/** Whether any relay may be removed without leaving the chat with none. */
internal fun GroupRelayDraft.canRemove(): Boolean = relays.size > 1

/** What saving this draft would change relative to [committed]. */
internal fun GroupRelayDraft.diffFrom(committed: List<String>): GroupRelayDiff {
    val before = committed.map(::relayKey).toSet()
    val after = relays.map(::relayKey).toSet()
    return GroupRelayDiff(
        added = relays.filter { relayKey(it) !in before },
        removed = groupRelayDisplayList(committed).filter { relayKey(it) !in after },
    )
}

/** A draft can be proposed when it changes something and still names at least one relay. */
internal fun GroupRelayDraft.canSave(committed: List<String>): Boolean = relays.isNotEmpty() && relays.size <= GROUP_RELAYS_MAX && !diffFrom(committed).isEmpty

/**
 * Added relays a save must not go ahead with: refused by MDK's safety policy, or never answered. A restricted relay
 * answered, so it is shown as a caution instead of a blocker.
 */
internal fun blockingProbes(
    diff: GroupRelayDiff,
    probes: List<RelayProbeFfi>,
): List<RelayProbeFfi> {
    val added = diff.added.map(::relayKey).toSet()
    return probes.filter {
        relayKey(it.relay) in added &&
            (it.status == RelayProbeStatusFfi.REFUSED || it.status == RelayProbeStatusFfi.UNREACHABLE)
    }
}

/** Comparison key: the screen's display key, which folds case, a default port and a trailing slash. */
private fun relayKey(url: String): String = groupRelayDisplayKey(url.trim())
