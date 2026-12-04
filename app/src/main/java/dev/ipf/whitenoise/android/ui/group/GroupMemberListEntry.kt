package dev.ipf.whitenoise.android.ui.group

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.GroupProjector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** One member's public profile entry: the kind 0 `name` and `display_name`, and the npub. */
internal data class GroupMemberListEntry(
    val name: String?,
    val displayName: String?,
    val npub: String,
)

/**
 * The member list a developer copies from a chat: the chat title, a blank line, then each member's name over their
 * npub, with a blank line between members. The name line shows the display name and, when it differs, the profile
 * name in parentheses; a member without either shows only the npub. Names come from other people, so control and
 * bidirectional formatting characters are removed and runs of whitespace collapse to one space.
 */
internal fun groupMemberListText(
    groupTitle: String,
    members: List<GroupMemberListEntry>,
): String =
    buildString {
        append(plainLine(groupTitle)).append('\n')
        members.forEach { member ->
            append('\n')
            memberNameLine(member)?.let { append(it).append('\n') }
            append(member.npub).append('\n')
        }
    }

/**
 * Builds the member list for [members] off the main thread: one entry per distinct member, read from the stored
 * kind 0 profile through [loadProfile] and encoded with [npubOf]. Private nicknames are not included.
 */
internal suspend fun groupMemberListText(
    groupTitle: String,
    members: List<AppGroupMemberRecordFfi>,
    loadProfile: suspend (String) -> UserProfileMetadataFfi?,
    npubOf: (String) -> String,
): String =
    withContext(Dispatchers.IO) {
        val entries =
            GroupProjector.identityDistinctMembers(members).map { member ->
                val profile = loadProfile(member.memberIdHex)
                GroupMemberListEntry(
                    name = profile?.name,
                    displayName = profile?.displayName,
                    npub = npubOf(member.memberIdHex),
                )
            }
        groupMemberListText(groupTitle, entries)
    }

private fun memberNameLine(member: GroupMemberListEntry): String? {
    val displayName = member.displayName?.let(::plainLine)?.takeIf(String::isNotEmpty)
    val name = member.name?.let(::plainLine)?.takeIf(String::isNotEmpty)
    return when {
        displayName != null && name != null && !displayName.equals(name, ignoreCase = true) ->
            "$displayName ($name)"
        else -> displayName ?: name
    }
}

private val whitespaceRun = Regex("\\s+")

private fun plainLine(value: String): String =
    buildString(value.length) {
        value.forEach { char ->
            when {
                char.isISOControl() || char.isWhitespace() -> append(' ')
                !char.isBidiFormatting() -> append(char)
            }
        }
    }.replace(whitespaceRun, " ").trim()

private fun Char.isBidiFormatting(): Boolean =
    this == '\u061C' ||
        this in '\u200E'..'\u200F' ||
        this in '\u202A'..'\u202E' ||
        this in '\u2066'..'\u2069'
