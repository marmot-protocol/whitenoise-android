package dev.ipf.whitenoise.android.ui.group

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.GroupProjector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** One member's row: the npub, the kind 0 `name` and `display_name`, and whether they are a group admin. */
internal data class GroupMemberListEntry(
    val npub: String,
    val name: String?,
    val displayName: String?,
    val admin: Boolean,
)

/** Header of the member list CSV shared by every White Noise client. */
internal const val GROUP_MEMBER_LIST_CSV_HEADER = "npub,name,display_name,admin"

/**
 * The member list a developer copies from a chat, as CSV: the [GROUP_MEMBER_LIST_CSV_HEADER] line, then one
 * `\n`-terminated row per member with `true` or `false` in the admin column. A missing name is an empty field.
 * Names come from other people, so control and bidirectional formatting characters are removed, runs of whitespace
 * collapse to one space, and a name a spreadsheet would read as a formula gets a leading apostrophe. Fields
 * containing a comma or quote are quoted as in RFC 4180.
 */
internal fun groupMemberListCsv(members: List<GroupMemberListEntry>): String =
    buildString {
        append(GROUP_MEMBER_LIST_CSV_HEADER).append('\n')
        members.forEach { member ->
            append(csvField(member.npub)).append(',')
            append(csvField(nameField(member.name))).append(',')
            append(csvField(nameField(member.displayName))).append(',')
            append(member.admin).append('\n')
        }
    }

private const val MEMBER_CSV_PROFILE_CONCURRENCY = 8

/**
 * Builds the member list CSV for [members] off the main thread: one row per distinct member, checking
 * [cachedProfile] first and fetching only cache misses concurrently through [loadProfile] with bounded
 * fan-out, encoded with [npubOf] and marked with [isAdmin]. Private nicknames are not included.
 */
internal suspend fun groupMemberListCsv(
    members: List<AppGroupMemberRecordFfi>,
    loadProfile: suspend (String) -> UserProfileMetadataFfi?,
    npubOf: (String) -> String,
    isAdmin: (AppGroupMemberRecordFfi) -> Boolean,
    cachedProfile: (String) -> UserProfileMetadataFfi? = { null },
): String =
    withContext(Dispatchers.IO) {
        val distinctMembers = GroupProjector.identityDistinctMembers(members)
        val profilesById = HashMap<String, UserProfileMetadataFfi?>(distinctMembers.size)
        val misses = ArrayList<AppGroupMemberRecordFfi>()
        distinctMembers.forEach { member ->
            val cached = cachedProfile(member.memberIdHex)
            if (cached != null) {
                profilesById[member.memberIdHex] = cached
            } else {
                misses += member
            }
        }
        if (misses.size == 1) {
            val single = misses.single()
            profilesById[single.memberIdHex] = loadProfile(single.memberIdHex)
        } else if (misses.size > 1) {
            val semaphore = Semaphore(MEMBER_CSV_PROFILE_CONCURRENCY)
            val fetched =
                coroutineScope {
                    misses
                        .map { member ->
                            async {
                                semaphore.withPermit {
                                    member.memberIdHex to loadProfile(member.memberIdHex)
                                }
                            }
                        }.awaitAll()
                }
            fetched.forEach { (id, profile) -> profilesById[id] = profile }
        }
        val entries =
            distinctMembers.map { member ->
                val profile = profilesById[member.memberIdHex]
                GroupMemberListEntry(
                    npub = npubOf(member.memberIdHex),
                    name = profile?.name,
                    displayName = profile?.displayName,
                    admin = isAdmin(member),
                )
            }
        groupMemberListCsv(entries)
    }

private val formulaPrefixes = charArrayOf('=', '+', '-', '@')

private fun nameField(value: String?): String {
    val plain = value?.let(::plainLine).orEmpty()
    return if (plain.isNotEmpty() && plain[0] in formulaPrefixes) "'$plain" else plain
}

private fun csvField(value: String): String {
    if (value.none { it == ',' || it == '"' }) return value
    return "\"" + value.replace("\"", "\"\"") + "\""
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
