package dev.ipf.whitenoise.android.ui.group

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.saveable.Saver
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.core.nameSearchNeedle
import dev.ipf.whitenoise.android.core.withoutAccents
import java.text.CollationKey
import java.text.Collator
import java.util.Locale

/** Member order on the full Members page. [Default] keeps the #612 roster order. */
internal enum class GroupMemberSort { Default, NameAscending, NameDescending }

/** Which confirmed members the full Members page lists. Pending invitations are never part of the roster. */
internal enum class GroupMemberRoleFilter { All, Admins, Members }

/** Which members an admin lists by linked-device readiness. */
internal enum class GroupMemberDeviceFilter { AnyStatus, Ready, NeedsUpdate }

/** The Members page's transient sort and filters. The group info preview always uses [DEFAULT]. */
@Immutable
internal data class GroupMemberListView(
    val sort: GroupMemberSort = GroupMemberSort.Default,
    val role: GroupMemberRoleFilter = GroupMemberRoleFilter.All,
    val devices: GroupMemberDeviceFilter = GroupMemberDeviceFilter.AnyStatus,
) {
    val isDefault: Boolean get() = this == DEFAULT

    /** Active choices, counted for the filter button's description. */
    val activeCount: Int
        get() =
            (if (sort != GroupMemberSort.Default) 1 else 0) +
                (if (role != GroupMemberRoleFilter.All) 1 else 0) +
                (if (devices != GroupMemberDeviceFilter.AnyStatus) 1 else 0)

    companion object {
        val DEFAULT = GroupMemberListView()

        /** Saved by enum name; an unknown name from an older build restores the default. */
        val Saver: Saver<GroupMemberListView, String> =
            Saver(
                save = { "${it.sort.name}|${it.role.name}|${it.devices.name}" },
                restore = { saved ->
                    val choices = saved.split('|')
                    GroupMemberListView(
                        GroupMemberSort.entries.firstOrNull { it.name == choices.getOrNull(0) }
                            ?: GroupMemberSort.Default,
                        GroupMemberRoleFilter.entries.firstOrNull { it.name == choices.getOrNull(1) }
                            ?: GroupMemberRoleFilter.All,
                        GroupMemberDeviceFilter.entries.firstOrNull { it.name == choices.getOrNull(2) }
                            ?: GroupMemberDeviceFilter.AnyStatus,
                    )
                },
            )
    }
}

/** A member's place in the roster's role order, read during arrangement. */
internal class GroupMemberRoles(
    val isSelf: (AppGroupMemberRecordFfi) -> Boolean,
    val isAdmin: (AppGroupMemberRecordFfi) -> Boolean,
)

/**
 * Member names as the roster shows them, which members have a real name rather than a key fallback, and the
 * [locale] name sorts collate in. Compared by value, so a profile revision that changes no name skips the re-sort.
 */
internal data class GroupMemberNames(
    val shownByHex: Map<String, String?>,
    val namedHexes: Set<String>,
    val locale: Locale,
) {
    /** The shown names as search compares them, worked out once for all key presses. */
    val plainByHex: Map<String, String> by lazy {
        shownByHex.mapValues { (_, shown) -> withoutAccents(shown?.trim().orEmpty()) }
    }
}

/** The trimmed search text and, for an identity query, the member key MDK resolved it to. */
internal data class GroupMemberQuery(
    val text: String,
    val resolvedHex: String? = null,
)

/** How a member matched the query: lower ranks list first. An identity query never matches a name. */
private const val RANK_EXACT = 0
private const val RANK_PREFIX = 1
private const val RANK_SUBSTRING = 2
private const val RANK_KEY = 3
private const val NO_MATCH = -1

/**
 * The full Members page list: [ordered] (already in #612 order) narrowed by the filters and the search [query],
 * then put in the [view]'s order. A name query lists exact names, then name prefixes, then other substrings; within a
 * rank the view's order holds. An identity query matches only the member whose key MDK resolved, never by name.
 * Name sorts keep you first, list members without a name last, collate names in the user's locale and break ties by
 * member id, so the order is stable across recompositions. Each member's collation key is built once per arrangement.
 */
internal fun arrangeGroupMembers(
    ordered: List<AppGroupMemberRecordFfi>,
    names: GroupMemberNames,
    roles: GroupMemberRoles,
    view: GroupMemberListView,
    query: GroupMemberQuery,
    deviceStatus: GroupMemberDeviceStatus = GroupMemberDeviceStatus.Hidden,
): List<AppGroupMemberRecordFfi> {
    val needle = query.text.trim()
    val nameNeedle = nameSearchNeedle(needle)
    val resolvedHex = query.resolvedHex
    if (view.isDefault && needle.isEmpty()) return ordered
    val identityQuery = needle.isNotEmpty() && GroupMemberIdentitySearch.isIdentityQuery(needle)
    // Case-insensitive collation; equal names fall through to the member id.
    val collator =
        if (view.sort == GroupMemberSort.Default) {
            null
        } else {
            Collator.getInstance(names.locale).apply { strength = Collator.SECONDARY }
        }
    val candidates = ArrayList<ArrangedMember>(ordered.size)
    ordered.forEachIndexed { position, member ->
        if (!view.role.admits(roles.isAdmin(member))) return@forEachIndexed
        if (!deviceStatus.admits(view.devices, member.memberIdHex, roles.isSelf(member))) return@forEachIndexed
        val shown = names.shownByHex[member.memberIdHex]?.trim().orEmpty()
        val rank =
            when {
                needle.isEmpty() -> RANK_EXACT
                identityQuery ->
                    if (member.memberIdHex.equals(resolvedHex, ignoreCase = true)) {
                        RANK_KEY
                    } else {
                        NO_MATCH
                    }
                else -> nameRank(names.plainByHex[member.memberIdHex].orEmpty(), nameNeedle)
            }
        if (rank != NO_MATCH) {
            val named = shown.isNotEmpty() && member.memberIdHex in names.namedHexes
            val title = collator?.getCollationKey(shown)
            val id = member.memberIdHex.lowercase(Locale.ROOT)
            candidates += ArrangedMember(member, rank, position, roles.isSelf(member), named, title, id)
        }
    }
    return candidates.sortedWith(arrangedOrder(view.sort)).map { it.member }
}

private fun GroupMemberRoleFilter.admits(admin: Boolean): Boolean =
    when (this) {
        GroupMemberRoleFilter.All -> true
        GroupMemberRoleFilter.Admins -> admin
        GroupMemberRoleFilter.Members -> !admin
    }

/**
 * How well [title] matches [needle], both without accents. Char-wise case-insensitive like the roster search always
 * was, so a Turkish İ still matches i in any locale.
 */
private fun nameRank(
    title: String,
    needle: String,
): Int =
    when {
        title.equals(needle, ignoreCase = true) -> RANK_EXACT
        title.startsWith(needle, ignoreCase = true) -> RANK_PREFIX
        title.contains(needle, ignoreCase = true) -> RANK_SUBSTRING
        else -> NO_MATCH
    }

private class ArrangedMember(
    val member: AppGroupMemberRecordFfi,
    val rank: Int,
    val position: Int,
    val self: Boolean,
    val named: Boolean,
    val title: CollationKey?,
    val id: String,
)

private fun arrangedOrder(sort: GroupMemberSort): Comparator<ArrangedMember> {
    val byRank = compareBy<ArrangedMember> { it.rank }
    return when (sort) {
        GroupMemberSort.Default -> byRank.thenBy { it.position }
        GroupMemberSort.NameAscending ->
            byRank
                .thenBy { !it.self }
                .thenBy { !it.named }
                .thenBy { it.title }
                .thenBy { it.id }
        GroupMemberSort.NameDescending ->
            byRank
                .thenBy { !it.self }
                .thenBy { !it.named }
                .thenByDescending { it.title }
                .thenBy { it.id }
    }
}
