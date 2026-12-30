package dev.ipf.whitenoise.android.ui.group

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupRosterLoadState
import dev.ipf.whitenoise.android.state.canAdministerMembersFromAuthoritativeRoster
import dev.ipf.whitenoise.android.state.ownsMember
import dev.ipf.whitenoise.android.state.queuedRosterChanges
import java.util.Locale

/** Member ids are compared without case, in every device language. */
internal fun String.memberKey(): String = lowercase(Locale.ROOT)

/**
 * The people an admin has ticked on the Members page. Ids live apart from the rows, so searching, sorting, filtering
 * and scrolling never change them.
 */
@Stable
internal class GroupMemberTicks(
    active: Boolean = false,
    ticked: Set<String> = emptySet(),
) {
    /** Whether the page is in selection, which can also be with nobody ticked yet. */
    var active by mutableStateOf(active)
        private set

    /** Lowercase ids in the order they were ticked. */
    var ticked by mutableStateOf(ticked)
        private set

    /** The people the open confirmation covers, or null while none is open. It is not kept across recreation. */
    var review by mutableStateOf<List<String>?>(null)
        private set

    /** Enters selection, with [memberIdHex] ticked when the admin held a row. */
    fun start(memberIdHex: String? = null) {
        active = true
        ticked = setOfNotNull(memberIdHex?.memberKey())
        review = null
    }

    /** Ticks or unticks [memberIdHex] while selection is open. */
    fun toggle(memberIdHex: String) {
        val id = memberIdHex.memberKey()
        if (active) ticked = if (id in ticked) ticked - id else ticked + id
    }

    /** Ends selection and any open confirmation. */
    fun close() {
        active = false
        ticked = emptySet()
        review = null
    }

    /**
     * Forgets people who are no longer in [roster], so someone who leaves and returns is neither ticked again nor
     * back in an open confirmation.
     */
    fun keepOnly(roster: Set<String>) {
        if (!roster.containsAll(ticked)) ticked = ticked.filterTo(LinkedHashSet()) { it in roster }
        val open = review ?: return
        if (!roster.containsAll(open)) review = open.filter { it in roster }.takeIf { it.isNotEmpty() }
    }

    /** Opens the confirmation for [memberIds]. It can lose people while it is open, and never gains any. */
    fun openReview(memberIds: List<String>) {
        if (active && memberIds.isNotEmpty()) review = memberIds.map(String::memberKey).distinct()
    }

    /** Closes the confirmation and keeps the ticks. */
    fun dismissReview() {
        review = null
    }

    companion object {
        /** Saves the ticks for [owner]'s account and group. Another owner restores nothing. */
        fun saver(owner: String): Saver<GroupMemberTicks, Any> =
            listSaver(
                save = { if (it.active) listOf(owner) + it.ticked else emptyList() },
                restore = { saved ->
                    if (saved.firstOrNull() == owner) GroupMemberTicks(true, LinkedHashSet(saved.drop(1))) else null
                },
            )
    }
}

/** How one member row takes part in selection. [ticked] is null on a row that shows no check mark. */
internal data class GroupMemberRowSelection(
    val selecting: Boolean,
    val ticked: Boolean?,
    val onSelect: (() -> Unit)?,
)

/** Selection on the full Members page: the admin's ticks limited to the people who can be removed right now. */
@Stable
internal class GroupMemberSelection(
    val ticks: GroupMemberTicks,
    selectable: State<Set<String>>,
    administers: State<Boolean>,
) {
    /** Lowercase ids of everyone who can be ticked. */
    val selectable by selectable
    private val administers by administers

    /** True while the page shows check marks. Losing admin rights ends it in the same frame. */
    val selecting: Boolean get() = ticks.active && administers

    /** The ticked people who can still be removed. Someone who has left is not among them. */
    val selected: Set<String> get() = ticks.ticked.filterTo(LinkedHashSet()) { it in selectable }

    /** Offers Select to an admin of a group with someone to remove. */
    val canStart: Boolean get() = !selecting && administers && selectable.isNotEmpty()

    /** The people the open confirmation still covers, or null when it has none left or selection has ended. */
    val reviewed: List<String>?
        get() = ticks.review?.filter { it in selectable }?.takeIf { selecting && it.isNotEmpty() }

    /** Opens the confirmation for everyone selected, in the order of [displayed], which holds the whole roster. */
    fun openReview(displayed: List<AppGroupMemberRecordFfi>) {
        val people = selected
        ticks.openReview(displayed.map { it.memberIdHex.memberKey() }.filter { it in people })
    }

    /** The selection behaviour of [memberIdHex]'s row, or null for an ordinary row. */
    fun row(memberIdHex: String): GroupMemberRowSelection? {
        val id = memberIdHex.memberKey()
        val offered = id in selectable
        return when {
            selecting ->
                GroupMemberRowSelection(
                    selecting = true,
                    ticked = (id in ticks.ticked).takeIf { offered },
                    onSelect = if (offered) ({ ticks.toggle(id) }) else null,
                )
            offered -> GroupMemberRowSelection(selecting = false, ticked = null, onSelect = { ticks.start(id) })
            else -> null
        }
    }
}

/**
 * Lowercase ids of everyone this admin can remove: current members other than the admin, with no change of their own
 * waiting. Invitations still being sent are not members yet. Empty for anyone who is not an admin.
 */
internal fun ConversationController.selectableMemberIds(activeAccountIdHex: String?): Set<String> {
    if (!canAdministerMembersFromAuthoritativeRoster()) return emptySet()
    val waiting = queuedRosterChanges
    return presentedMembers
        .filter { member ->
            canRemoveRosterMember(member, GroupProjector.isActiveAccountMember(member, activeAccountIdHex)) &&
                waiting.none { it.ownsMember(member.memberIdHex) }
        }.mapTo(HashSet()) { it.memberIdHex.memberKey() }
}

/**
 * Keeps the Members page selection for one group and account across recreation. It ends when the page closes, the
 * account changes or a verified member list says the account is no longer an admin. A list that is still loading,
 * as after recreation, only hides it.
 */
@Composable
internal fun rememberGroupMemberSelection(
    controller: ConversationController,
    activeAccountIdHex: String?,
    membersExpanded: Boolean,
): GroupMemberSelection {
    val owner = "${controller.appState.activeAccountRef}|${controller.group.groupIdHex}"
    val ticks = rememberSaveable(owner, saver = GroupMemberTicks.saver(owner)) { GroupMemberTicks() }
    val administers =
        remember(controller) { derivedStateOf { controller.canAdministerMembersFromAuthoritativeRoster() } }
    val selectable =
        remember(controller, activeAccountIdHex) {
            derivedStateOf { controller.selectableMemberIds(activeAccountIdHex) }
        }
    val rosterReady = controller.memberRosterState == GroupRosterLoadState.READY
    val ended = !membersExpanded || (rosterReady && !administers.value)
    LaunchedEffect(ticks, ended) { if (ended) ticks.close() }
    val members = controller.members
    LaunchedEffect(ticks, rosterReady, members) {
        if (rosterReady) ticks.keepOnly(members.mapTo(HashSet()) { it.memberIdHex.memberKey() })
    }
    return remember(ticks, selectable, administers) { GroupMemberSelection(ticks, selectable, administers) }
}
