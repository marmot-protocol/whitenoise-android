package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.state.ChatsController
import kotlinx.coroutines.CompletableDeferred

/** A group stream can deliver an older role change after a native read has already seen newer roles. */
internal class DepartureRoster(
    val chats: ChatsController,
    private val groupId: String,
    private val readCandidates: (suspend () -> List<AppGroupMemberRecordFfi>)? = null,
) {
    private var initialGroup = chats.groupRecordsById[groupId]
    private var initialRoster = chats.memberCacheByGroup[groupId]
    private var lastEvicted: List<AppGroupMemberRecordFfi>? = null

    /** Keep updates that arrived and were evicted entirely between two frames. */
    fun onEviction(members: List<AppGroupMemberRecordFfi>) {
        if (members !== initialRoster) lastEvicted = members
    }

    /** Repeat only the read if a projection for this group arrived while native state was loading. */
    suspend fun <T> readStable(read: suspend () -> T): T {
        var result: T
        do {
            initialGroup = chats.groupRecordsById[groupId]
            initialRoster = chats.memberCacheByGroup[groupId]
            result = read()
        } while (
            chats.groupRecordsById[groupId] !== initialGroup ||
            chats.memberCacheByGroup[groupId] !== initialRoster
        )
        return result
    }

    /** Keep the existing decision intact until the same preflight resolves the conflicting projection. */
    suspend fun refresh(): Pair<DepartureRoster, List<AppGroupMemberRecordFfi>> {
        val fresh = DepartureRoster(chats, groupId, readCandidates)
        return fresh to fresh.readStable { readCandidates?.invoke().orEmpty() }
    }

    /** A sole admin can offer any other member until a newer role projection says otherwise. */
    fun candidates(prepared: List<AppGroupMemberRecordFfi>): List<AppGroupMemberRecordFfi> {
        chats.memberSnapshotsRevision
        val actor = chats.boundAccountIdHex() ?: return emptyList()
        val current = chats.memberCacheByGroup[groupId]
        // A live group update evicts the roster even on a rename. Off-window rows may never
        // reload it. Keep the last published membership, including an explicitly empty list.
        val group = chats.groupRecordsById[groupId]
        val published = current?.takeUnless { it === initialRoster } ?: lastEvicted
        val known = if (published == null) emptySet() else prepared.mapTo(hashSetOf()) { it.memberIdHex.lowercase() }
        val members = published?.withoutActor(actor, known) ?: prepared
        return when {
            group == null -> members
            group !== initialGroup -> members.filter { GroupProjector.canTransferAdminTo(group, it, actor) }
            published == null -> prepared
            // A roster refresh alone cannot supersede the roles checked by native preflight.
            // Consult the older group projection only for members outside that result.
            else ->
                members.filter {
                    it.memberIdHex.lowercase() in known || GroupProjector.canTransferAdminTo(group, it, actor)
                }
        }
    }

    /** An ID-only snapshot can lose the account mapping for the acting member's distinct MLS seat. */
    private fun List<AppGroupMemberRecordFfi>.withoutActor(
        actor: String,
        known: Set<String>,
    ): List<AppGroupMemberRecordFfi> {
        val others = filterNot { GroupProjector.isActiveAccountMember(it, actor) }
        if (others.size < size) return others
        // Without proof of which seat is ours, only retain members already cleared by native preparation.
        return filter { it.memberIdHex.lowercase() in known }
    }
}

internal class ChatDepartureDecision(
    val target: ChatDepartureTarget,
    members: List<AppGroupMemberRecordFfi>,
    roster: DepartureRoster? = null,
) {
    var members by mutableStateOf(members)
        private set
    private var roster by mutableStateOf(roster)
    var confirmationRequested by mutableStateOf(false)
    val answer = CompletableDeferred<AppGroupMemberRecordFfi?>()

    /** Observe only while the batch is waiting for this decision, including across a renewed preflight. */
    suspend fun awaitAnswer(): AppGroupMemberRecordFfi? {
        val observers = roster?.chats?.memberSnapshotEvictions ?: return answer.await()
        val onEviction: (String, List<AppGroupMemberRecordFfi>) -> Unit = { id, previous ->
            if (id == target.groupId) roster?.onEviction(previous)
        }
        observers.add(onEviction)
        return try {
            answer.await()
        } finally {
            observers.remove(onEviction)
        }
    }

    /** A timeout is inconclusive. Only an authoritative exclusion can cancel a pending choice. */
    private suspend fun excluded(member: AppGroupMemberRecordFfi): Boolean {
        val previous = roster ?: return true
        val fresh = departureStep({ false }) { previous.refresh() }.getOrNull()
        if (fresh != null) {
            roster = fresh.first
            members = fresh.second
        }
        return fresh != null && current(member) == null
    }

    /** Keep the confirmation open through a delayed role update, including the dialog's last exit frame. */
    suspend fun settle(
        member: AppGroupMemberRecordFfi,
        canChoose: () -> Boolean,
    ) {
        if (!canChoose()) return
        val removed = current(member) == null && excluded(member)
        if (!canChoose()) return
        if (removed) {
            answer.complete(null)
        } else if (confirmationRequested) {
            // An inconclusive read cannot turn a tap into a skip. Execution rechecks under the commit lock.
            answer.complete(current(member) ?: member)
        }
    }

    /** Execution rechecks the chosen identity under the commit lock. */
    fun candidates(): List<AppGroupMemberRecordFfi> = roster?.candidates(members) ?: members

    /** A roster refresh may replace a detailed member record with its identifier-only projection. */
    fun current(member: AppGroupMemberRecordFfi): AppGroupMemberRecordFfi? =
        candidates().firstOrNull { it.memberIdHex.equals(member.memberIdHex, ignoreCase = true) }
}
