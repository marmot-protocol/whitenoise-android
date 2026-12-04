package dev.ipf.whitenoise.android.ui.group

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.GroupProjector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** One member's public profile row: the kind 0 `name` and `display_name`, and the npub. */
internal data class GroupMemberCsvRow(
    val name: String?,
    val displayName: String?,
    val npub: String,
)

/** The column header of the member export, below the group title row. */
internal const val GROUP_MEMBERS_CSV_HEADER = "name,display_name,npub"

/**
 * The developer member export: a `group` row with the chat title, then a header and one row per member.
 * Fields follow RFC 4180 quoting. Profile names come from other people, so a value a spreadsheet would read
 * as a formula gets a leading apostrophe.
 */
internal fun groupMembersCsv(
    groupTitle: String,
    members: List<GroupMemberCsvRow>,
): String =
    buildString {
        append("group,").append(csvField(groupTitle)).append('\n')
        append(GROUP_MEMBERS_CSV_HEADER).append('\n')
        members.forEach { member ->
            append(csvField(member.name.orEmpty())).append(',')
            append(csvField(member.displayName.orEmpty())).append(',')
            append(csvField(member.npub)).append('\n')
        }
    }

/**
 * Builds the export for [members] off the main thread: one row per distinct member, read from the stored kind 0
 * profile through [loadProfile] and encoded with [npubOf]. Private nicknames are not included.
 */
internal suspend fun groupMembersCsv(
    groupTitle: String,
    members: List<AppGroupMemberRecordFfi>,
    loadProfile: suspend (String) -> UserProfileMetadataFfi?,
    npubOf: (String) -> String,
): String =
    withContext(Dispatchers.IO) {
        val rows =
            GroupProjector.identityDistinctMembers(members).map { member ->
                val profile = loadProfile(member.memberIdHex)
                GroupMemberCsvRow(
                    name = profile?.name?.trim(),
                    displayName = profile?.displayName?.trim(),
                    npub = npubOf(member.memberIdHex),
                )
            }
        groupMembersCsv(groupTitle, rows)
    }

private val csvFormulaPrefixes = charArrayOf('=', '+', '-', '@', '\t', '\r')

private fun csvField(value: String): String {
    val first = value.firstOrNull()
    val safe = if (first != null && first in csvFormulaPrefixes) "'$value" else value
    val needsQuotes = safe.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
    return if (needsQuotes) "\"" + safe.replace("\"", "\"\"") + "\"" else safe
}
