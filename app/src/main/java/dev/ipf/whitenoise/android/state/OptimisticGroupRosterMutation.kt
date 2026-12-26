package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import java.util.UUID

/**
 * Short-lived presentation intent for a roster mutation that MDK has not
 * reconciled yet. The authoritative [ConversationController.members] and
 * [ConversationController.group] values are never changed by this overlay.
 */
internal sealed interface OptimisticGroupRosterMutation {
    data class Invite(
        val memberRefs: List<String>,
        val memberLabels: Map<String, SubmittedMemberLabel> = emptyMap(),
    ) : OptimisticGroupRosterMutation

    /** Takes [memberIds] off the roster. */
    sealed interface Removal : OptimisticGroupRosterMutation {
        val memberIds: List<String>
    }

    /** One person removed from their profile. Waiting ones may share a native call. */
    data class Remove(
        val memberIdHex: String,
    ) : Removal {
        override val memberIds: List<String> get() = listOf(memberIdHex)
    }

    /** The people one confirmation covers on the Members page. They share one native call, with nobody else in it. */
    data class RemoveSelected(
        override val memberIds: List<String>,
    ) : Removal

    data class SetAdmin(
        val memberIdHex: String,
        val admin: Boolean,
    ) : OptimisticGroupRosterMutation
}

/**
 * Resolves [memberRefs] to account ids one after another, in their given order and each person once.
 * The first ref that fails ends the lookups and decides the error.
 */
internal suspend fun canonicalGroupInviteRefs(
    memberRefs: List<String>,
    resolveAccountIdHex: suspend (String) -> String?,
): List<String> {
    val canonicalRefs = mutableListOf<String>()
    val seenInputs = mutableSetOf<String>()
    val seenAccountIds = mutableSetOf<String>()
    memberRefs.forEach { rawRef ->
        val memberRef = rawRef.trim()
        if (memberRef.isEmpty() || !seenInputs.add(memberRef)) return@forEach
        val accountIdHex =
            resolveAccountIdHex(memberRef)
                ?: throw IllegalArgumentException("Invalid member reference")
        if (seenAccountIds.add(accountIdHex.lowercase())) canonicalRefs += accountIdHex
    }
    return canonicalRefs
}

/** Hides locally confirmed removals while every other row uses the current roster. */
internal fun projectedGroupMembers(
    authoritativeMembers: List<AppGroupMemberRecordFfi>,
    mutations: List<OptimisticGroupRosterMutation>,
): List<AppGroupMemberRecordFfi> {
    val removedIds =
        mutations
            .filterIsInstance<OptimisticGroupRosterMutation.Removal>()
            .flatMapTo(HashSet()) { removal -> removal.memberIds.map(String::lowercase) }
    return if (removedIds.isEmpty()) {
        authoritativeMembers
    } else {
        authoritativeMembers.filterNot { it.memberIdHex.lowercase() in removedIds }
    }
}

/** Exposes local pending peers until confirmed native membership covers them. */
internal fun pendingGroupInviteRefs(
    authoritativeMembers: List<AppGroupMemberRecordFfi>,
    mutations: List<OptimisticGroupRosterMutation>,
): List<String> {
    if (mutations.none { it is OptimisticGroupRosterMutation.Invite }) return emptyList()
    val memberIds = authoritativeMembers.mapTo(HashSet()) { it.memberIdHex.lowercase() }
    val pending = linkedMapOf<String, String>()
    for (mutation in mutations) {
        when (mutation) {
            is OptimisticGroupRosterMutation.Invite ->
                mutation.memberRefs.forEach { ref ->
                    val id = ref.lowercase()
                    if (id !in memberIds) pending.putIfAbsent(id, ref)
                }
            is OptimisticGroupRosterMutation.Removal ->
                mutation.memberIds.forEach { ref ->
                    val id = ref.lowercase()
                    memberIds.remove(id)
                    pending.remove(id)
                }
            is OptimisticGroupRosterMutation.SetAdmin -> Unit
        }
    }
    return pending.values.toList()
}

/** Uses the latest admitted role change for display while native settles the role. */
internal fun projectedGroupAdmin(
    authoritativeAdmin: Boolean,
    memberIdHex: String,
    mutations: List<OptimisticGroupRosterMutation>,
): Boolean =
    mutations.asReversed().firstNotNullOfOrNull { mutation ->
        (mutation as? OptimisticGroupRosterMutation.SetAdmin)
            ?.takeIf { it.memberIdHex.equals(memberIdHex, ignoreCase = true) }
            ?.admin
    } ?: authoritativeAdmin

/** Immutable local action identity; never an authoritative timeline row or permission grant. */
internal data class PendingGroupMembershipActivity(
    val id: String,
    val mutation: OptimisticGroupRosterMutation,
)

/** Projects Main-confined local actions against the latest authoritative roster. Each completion owns one action. */
internal class OptimisticGroupRosterMutationTracker(
    private val onMembershipStarted: (String) -> Unit = {},
    private val onMembershipSettled: (String) -> Unit = {},
) {
    private class Entry(
        val mutation: OptimisticGroupRosterMutation,
    )

    private val entries = mutableStateListOf<Entry>()
    val pending by derivedStateOf { entries.map(Entry::mutation) }

    var pendingMembershipActivity by mutableStateOf<PendingGroupMembershipActivity?>(null)
        private set

    /** Retires only this invitation/removal presentation; late results cannot retire a newer attempt. */
    fun settleMembershipActivity(id: String?) {
        if (id != null && pendingMembershipActivity?.id == id) {
            pendingMembershipActivity = null
            onMembershipSettled(id)
        }
    }

    /** Projects [mutation] until its own completion. The transcript still displays one membership activity. */
    suspend fun <T> track(
        mutation: OptimisticGroupRosterMutation,
        block: suspend () -> T,
    ): T {
        val entry = Entry(mutation)
        val activity =
            if (mutation is OptimisticGroupRosterMutation.SetAdmin) {
                null
            } else {
                PendingGroupMembershipActivity(UUID.randomUUID().toString(), mutation)
            }
        entries.add(entry)
        return try {
            if (activity != null) {
                pendingMembershipActivity = activity
                onMembershipStarted(activity.id)
            }
            block()
        } finally {
            entries.remove(entry)
            settleMembershipActivity(activity?.id)
        }
    }
}
