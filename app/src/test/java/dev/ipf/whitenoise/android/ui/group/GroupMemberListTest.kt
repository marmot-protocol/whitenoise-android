package dev.ipf.whitenoise.android.ui.group

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** The copied member list: chat title, then each member's kind 0 name over their npub. */
class GroupMemberListTest {
    @Test
    fun titleThenNameOverNpubForEachMember() {
        val text =
            groupMemberListText(
                "Weekend crew",
                listOf(
                    GroupMemberListEntry(name = "alice", displayName = "Alice Liddell", npub = "npub1alice"),
                    GroupMemberListEntry(name = "bob", displayName = "Bob", npub = "npub1bob"),
                    GroupMemberListEntry(name = "carol", displayName = null, npub = "npub1carol"),
                    GroupMemberListEntry(name = null, displayName = " ", npub = "npub1dave"),
                ),
            )

        assertEquals(
            "Weekend crew\n\n" +
                "Alice Liddell (alice)\nnpub1alice\n\n" +
                "Bob\nnpub1bob\n\n" +
                "carol\nnpub1carol\n\n" +
                "npub1dave\n",
            text,
        )
    }

    @Test
    fun namesStayOnOneLineWithoutDirectionOverrides() {
        val text =
            groupMemberListText(
                "Team\u2028second line",
                listOf(
                    GroupMemberListEntry(name = null, displayName = "two\nlines\tand  tabs", npub = "npub1x"),
                    GroupMemberListEntry(name = null, displayName = "\u202Eevil\u202C name", npub = "npub1y"),
                    GroupMemberListEntry(name = null, displayName = "\u061Cعلي\u2029حسن", npub = "npub1z"),
                    GroupMemberListEntry(name = "\u061C", displayName = null, npub = "npub1w"),
                ),
            )

        assertEquals(
            "Team second line\n\ntwo lines and tabs\nnpub1x\n\nevil name\nnpub1y\n\nعلي حسن\nnpub1z\n\nnpub1w\n",
            text,
        )
    }

    @Test
    fun readsKindZeroNamesOncePerDistinctMember() =
        runTest {
            val loaded = mutableListOf<String>()
            val profiles =
                mapOf(
                    "aa" to profile(name = " alice ", displayName = "Alice"),
                    "bb" to profile(name = null, displayName = "Bob"),
                )
            val members = listOf(member("aa"), member("bb"), member("AA"), member("cc"))

            val text =
                groupMemberListText(
                    groupTitle = "Crew",
                    members = members,
                    loadProfile = { id -> profiles[id].also { loaded += id } },
                    npubOf = { id -> "npub1$id" },
                )

            assertEquals("Crew\n\nAlice\nnpub1aa\n\nBob\nnpub1bb\n\nnpub1cc\n", text)
            assertEquals(listOf("aa", "bb", "cc"), loaded)
        }

    private fun member(id: String) = AppGroupMemberRecordFfi(memberIdHex = id, account = id, local = false)

    private fun profile(
        name: String?,
        displayName: String?,
    ) = UserProfileMetadataFfi(
        name = name,
        displayName = displayName,
        about = null,
        picture = null,
        nip05 = null,
        lud16 = null,
    )
}
