package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.state.BulkLeavePreparation
import dev.ipf.whitenoise.android.state.ChatsController
import kotlinx.coroutines.CompletableDeferred

/** A group stream can deliver an older role change after a native read has already seen newer roles. */
internal class DepartureRoster(
    val chats: ChatsController,
    private val groupId: String,
    private val readPreparation: (suspend () -> BulkLeavePreparation)? = null,
) {
    private var initialGroup = chats.groupRecordsById[groupId]
    private var initialRoster = chats.memberCacheByGroup[groupId]
    private var lastEvicted: List<AppGroupMemberRecordFfi>? = null

    /** Keep updates that arrived and were evicted entirely between two frames. */
    fun onEviction(
        id: String,
        members: List<AppGroupMemberRecordFfi>,
    ) {
        if (id == groupId && members !== initialRoster) lastEvicted = members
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
    suspend fun refresh(): Pair<DepartureRoster, BulkLeavePreparation>? {
        val read = readPreparation ?: return null
        val fresh = DepartureRoster(chats, groupId, readPreparation)
        return fresh to fresh.readStable(read)
    }

    /** Check changes to roles while browsing, including an old admin list repeated by a rename. */
    fun conflictingRoles(prepared: List<AppGroupMemberRecordFfi>): AppGroupRecordFfi? {
        val group = chats.groupRecordsById[groupId]?.takeUnless { it === initialGroup }
        val actor = chats.boundAccountIdHex()
        if (group == null || readPreparation == null || actor == null) return null
        val lostCandidate = prepared.any { !GroupProjector.canTransferAdminTo(group, it, actor) }
        val formerAdmin = initialGroup?.admins?.any { !GroupProjector.isAdminRef(group, it) } == true
        // A delayed admin record can also hide someone who joined after the native read.
        val promoted =
            published()?.any {
                !GroupProjector.isActiveAccountMember(it, actor) && GroupProjector.isAdmin(group, it)
            } == true
        return group.takeIf { lostCandidate || formerAdmin || promoted }
    }

    /** Off-window groups may never reload after a rename. Retain even an explicitly empty roster. */
    private fun published(): List<AppGroupMemberRecordFfi>? {
        chats.memberSnapshotsRevision
        return chats.memberCacheByGroup[groupId]?.takeUnless { it === initialRoster } ?: lastEvicted
    }

    /** A sole admin can offer any other member until a newer role projection says otherwise. */
    fun candidates(prepared: List<AppGroupMemberRecordFfi>): List<AppGroupMemberRecordFfi> {
        val actor = chats.boundAccountIdHex() ?: return emptyList()
        val group = chats.groupRecordsById[groupId]
        val published = published()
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

/** A dismissed picker returns null. Only a fresh preflight may waive the handover. */
internal sealed interface DepartureChoice {
    data class Selected(
        val member: AppGroupMemberRecordFfi,
    ) : DepartureChoice

    data class Refreshed(
        val preparation: BulkLeavePreparation,
    ) : DepartureChoice
}

/** Leave and delete only lists candidates when a transfer is required. */
internal fun List<AppGroupMemberRecordFfi>.departurePreparation(): BulkLeavePreparation =
    if (isEmpty()) BulkLeavePreparation.Ready else BulkLeavePreparation.NeedsSuccessor(this)

internal class ChatDepartureDecision(
    val target: ChatDepartureTarget,
    members: List<AppGroupMemberRecordFfi>,
    roster: DepartureRoster? = null,
) {
    var members by mutableStateOf(members)
        private set
    var roster by mutableStateOf(roster)
        private set
    var confirmationRequested by mutableStateOf(false)
    val answer = CompletableDeferred<DepartureChoice?>()

    /** Dismissal can start between the native read and the chooser resuming. */
    private fun completeIfCurrent(
        choice: DepartureChoice?,
        canChoose: () -> Boolean,
    ): Boolean = canChoose() && answer.complete(choice)

    /** Return true when the read installs a new roster or completes the decision. */
    suspend fun refreshCandidates(canChoose: () -> Boolean): Boolean {
        val previous = roster
        val result =
            departureStep({ false }) {
                val (fresh, preparation) = previous?.refresh() ?: return@departureStep null
                if (!canChoose() || roster !== previous) return@departureStep null
                if (preparation is BulkLeavePreparation.NeedsSuccessor) {
                    // Route evictions to the new snapshot before this child returns to the chooser.
                    roster = fresh
                    members = preparation.candidates
                }
                preparation
            }.getOrNull() ?: return false
        return result is BulkLeavePreparation.NeedsSuccessor ||
            completeIfCurrent(DepartureChoice.Refreshed(result), canChoose)
    }

    /** Compare against the actual read even if another group event arrives as the coroutine resumes. */
    private suspend fun excluded(
        member: AppGroupMemberRecordFfi,
        canChoose: () -> Boolean,
    ): Boolean {
        if (roster == null) return true
        return refreshCandidates(canChoose) &&
            members.none { it.memberIdHex.equals(member.memberIdHex, ignoreCase = true) }
    }

    /** Keep the confirmation open through a delayed role update, including the dialog's last exit frame. */
    suspend fun settle(
        member: AppGroupMemberRecordFfi,
        canChoose: () -> Boolean,
    ) {
        if (!canChoose()) return
        val removed = current(member) == null && excluded(member, canChoose)
        if (removed) {
            completeIfCurrent(null, canChoose)
        } else if (confirmationRequested) {
            // An inconclusive read cannot turn a tap into a skip. Execution rechecks under the commit lock.
            completeIfCurrent(DepartureChoice.Selected(current(member) ?: member), canChoose)
        }
    }

    /** Execution rechecks the chosen identity under the commit lock. */
    fun candidates(): List<AppGroupMemberRecordFfi> = roster?.candidates(members) ?: members

    /** A roster refresh may replace a detailed member record with its identifier-only projection. */
    fun current(member: AppGroupMemberRecordFfi): AppGroupMemberRecordFfi? =
        candidates().firstOrNull { it.memberIdHex.equals(member.memberIdHex, ignoreCase = true) }
}

/** Waits for the choice belonging to this group and releases only its own pending decision. */
internal suspend fun chooseDepartureSuccessor(
    ui: ChatDepartureUi,
    target: ChatDepartureTarget,
    members: List<AppGroupMemberRecordFfi>,
): DepartureChoice? {
    val decision = ChatDepartureDecision(target, members, ui.roster)
    return try {
        if (!ui.active) return null
        ui.selected = decision.candidates().singleOrNull()?.takeIf { ui.roster?.conflictingRoles(members) == null }
        ui.decision = decision
        decision.answer.await()
    } finally {
        ui.releaseRoster()
        if (ui.decision === decision) ui.decision = null
    }
}
