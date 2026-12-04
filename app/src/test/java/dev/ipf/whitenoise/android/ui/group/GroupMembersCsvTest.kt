package dev.ipf.whitenoise.android.ui.group

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** The developer member export: title row, header, kind 0 names and npubs with safe CSV quoting. */
class GroupMembersCsvTest {
    @Test
    fun titleRowHeaderAndOneRowPerMember() {
        val csv =
            groupMembersCsv(
                "Weekend crew",
                listOf(
                    GroupMemberCsvRow("alice", "Alice", "npub1alice"),
                    GroupMemberCsvRow(null, null, "npub1bob"),
                ),
            )

        assertEquals(
            "group,Weekend crew\nname,display_name,npub\nalice,Alice,npub1alice\n,,npub1bob\n",
            csv,
        )
    }

    @Test
    fun quotesCommasQuotesAndLineBreaks() {
        val csv =
            groupMembersCsv(
                "Team, \"core\"",
                listOf(GroupMemberCsvRow("a,b", "say \"hi\"", "npub1x"), GroupMemberCsvRow("two\nlines", "", "npub1y")),
            )

        assertEquals(
            "group,\"Team, \"\"core\"\"\"\nname,display_name,npub\n" +
                "\"a,b\",\"say \"\"hi\"\"\",npub1x\n\"two\nlines\",,npub1y\n",
            csv,
        )
    }

    @Test
    fun neutralizesSpreadsheetFormulas() {
        val csv =
            groupMembersCsv(
                "=HYPERLINK(\"x\")",
                listOf(GroupMemberCsvRow("+1", "@me", "npub1z"), GroupMemberCsvRow("-x", "\tTab", "npub1w")),
            )

        assertEquals(
            "group,\"'=HYPERLINK(\"\"x\"\")\"\nname,display_name,npub\n'+1,'@me,npub1z\n'-x,'\tTab,npub1w\n",
            csv,
        )
    }

    @Test
    fun readsKindZeroNamesOncePerDistinctMember() {
        val loaded = mutableListOf<String>()
        val profiles =
            mapOf(
                "aa" to profile(name = " alice ", displayName = "Alice"),
                "bb" to profile(name = null, displayName = "Bob"),
            )
        val members = listOf(member("aa"), member("bb"), member("AA"), member("cc"))

        val csv =
            runBlocking {
                groupMembersCsv(
                    groupTitle = "Crew",
                    members = members,
                    loadProfile = { id -> profiles[id].also { loaded += id } },
                    npubOf = { id -> "npub1$id" },
                )
            }

        assertEquals(
            "group,Crew\nname,display_name,npub\nalice,Alice,npub1aa\n,Bob,npub1bb\n,,npub1cc\n",
            csv,
        )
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
