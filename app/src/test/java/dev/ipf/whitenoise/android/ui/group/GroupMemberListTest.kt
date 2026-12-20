package dev.ipf.whitenoise.android.ui.group

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/** The copied member list CSV: a fixed header, then one npub,name,display_name,admin row per member. */
class GroupMemberListTest {
    @Test fun headerThenOneRowPerMember() {
        val csv =
            groupMemberListCsv(
                listOf(
                    GroupMemberListEntry("npub1alice", name = "alice", displayName = "Alice Liddell", admin = true),
                    GroupMemberListEntry("npub1bob", name = "bob", displayName = "Bob", admin = false),
                    GroupMemberListEntry("npub1carol", name = "carol", displayName = null, admin = false),
                    GroupMemberListEntry("npub1dave", name = null, displayName = " ", admin = false),
                ),
            )
        assertEquals(
            "npub,name,display_name,admin\n" +
                "npub1alice,alice,Alice Liddell,true\n" +
                "npub1bob,bob,Bob,false\n" +
                "npub1carol,carol,,false\n" +
                "npub1dave,,,false\n",
            csv,
        )
    }

    @Test fun emptyGroupIsOnlyTheHeader() {
        assertEquals("npub,name,display_name,admin\n", groupMemberListCsv(emptyList()))
    }

    @Test fun commasAndQuotesAreQuoted() {
        val csv =
            groupMemberListCsv(
                listOf(
                    GroupMemberListEntry("npub1x", name = "Smith, Jo", displayName = "Jo \"JJ\" Smith", admin = false),
                ),
            )
        assertEquals("npub,name,display_name,admin\nnpub1x,\"Smith, Jo\",\"Jo \"\"JJ\"\" Smith\",false\n", csv)
    }

    @Test fun spreadsheetFormulasAreNeutralized() {
        val csv =
            groupMemberListCsv(
                listOf(
                    GroupMemberListEntry("npub1a", name = "=HYPERLINK(\"x\")", displayName = "+1", admin = false),
                    GroupMemberListEntry("npub1b", name = "-dash", displayName = "\u202E@at", admin = false),
                ),
            )
        assertEquals(
            "npub,name,display_name,admin\n" +
                "npub1a,\"'=HYPERLINK(\"\"x\"\")\",'+1,false\n" +
                "npub1b,'-dash,'@at,false\n",
            csv,
        )
    }

    @Test fun namesStayOnOneLineWithoutDirectionOverrides() {
        val csv =
            groupMemberListCsv(
                listOf(
                    GroupMemberListEntry("npub1x", name = null, displayName = "two\nlines\tand  tabs", admin = false),
                    GroupMemberListEntry("npub1y", name = null, displayName = "\u202Eevil\u202C name", admin = false),
                    GroupMemberListEntry("npub1z", name = null, displayName = "\u061Cعلي\u2029حسن", admin = false),
                    GroupMemberListEntry("npub1w", name = "\u061C", displayName = "a\r\nb", admin = false),
                ),
            )
        assertEquals(
            "npub,name,display_name,admin\n" +
                "npub1x,,two lines and tabs,false\n" +
                "npub1y,,evil name,false\n" +
                "npub1z,,علي حسن,false\n" +
                "npub1w,,a b,false\n",
            csv,
        )
    }

    @Test fun readsKindZeroNamesOncePerDistinctMember() =
        runTest {
            val loaded = Collections.synchronizedList(mutableListOf<String>())
            val profiles =
                mapOf(
                    "aa" to profile(name = " alice ", displayName = "Alice"),
                    "bb" to profile(name = null, displayName = "Bob"),
                )
            val members = listOf(member("aa"), member("bb"), member("AA"), member("cc"))
            val csv =
                groupMemberListCsv(
                    members = members,
                    loadProfile = { id -> profiles[id].also { loaded += id } },
                    npubOf = { id -> "npub1$id" },
                    isAdmin = { member -> member.memberIdHex == "bb" },
                )
            assertEquals(
                "npub,name,display_name,admin\nnpub1aa,alice,Alice,false\nnpub1bb,,Bob,true\nnpub1cc,,,false\n",
                csv,
            )
            assertEquals(setOf("aa", "bb", "cc"), loaded.toSet())
            assertEquals(3, loaded.size)
        }

    /** Cached profiles skip FFI fetches while cache misses fan out concurrently with bounded parallelism. */
    @Test fun usesCachedProfilesAndFetchesMissesConcurrently() =
        runTest {
            val cached = mapOf("aa" to profile(name = "alice", displayName = "Alice"))
            val fetched = Collections.synchronizedList(mutableListOf<String>())
            val active = AtomicInteger(0)
            val peak = AtomicInteger(0)
            val secondStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val members = listOf(member("aa"), member("bb"), member("cc"))
            val csv =
                groupMemberListCsv(
                    members = members,
                    cachedProfile = { cached[it] },
                    loadProfile = { id ->
                        val concurrent = active.incrementAndGet()
                        peak.accumulateAndGet(concurrent, ::maxOf)
                        try {
                            fetched += id
                            if (id == "bb") {
                                secondStarted.await()
                                releaseFirst.complete(Unit)
                            } else if (id == "cc") {
                                secondStarted.complete(Unit)
                                releaseFirst.await()
                            }
                            profile(name = id, displayName = id.uppercase())
                        } finally {
                            active.decrementAndGet()
                        }
                    },
                    npubOf = { id -> "npub1$id" },
                    isAdmin = { false },
                )
            assertEquals(
                "npub,name,display_name,admin\nnpub1aa,alice,Alice,false\nnpub1bb,bb,BB,false\nnpub1cc,cc,CC,false\n",
                csv,
            )
            assertEquals(setOf("bb", "cc"), fetched.toSet())
            assertTrue("expected concurrent miss fetches, peak=${peak.get()}", peak.get() >= 2)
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
