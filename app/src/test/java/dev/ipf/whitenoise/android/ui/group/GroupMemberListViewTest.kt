package dev.ipf.whitenoise.android.ui.group

import androidx.compose.runtime.saveable.SaverScope
import dev.ipf.marmotkit.AccountDevicesActivationFfi
import dev.ipf.marmotkit.AccountDevicesBlockFfi
import dev.ipf.marmotkit.AccountDevicesBlockerFfi
import dev.ipf.marmotkit.AccountDevicesReadinessFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.state.AccountDevicesAnswer
import dev.ipf.whitenoise.android.state.AccountDevicesReadOwner
import dev.ipf.whitenoise.android.state.AccountDevicesReadRevision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class GroupMemberListViewTest {
    private val self = member(1)
    private val adminAda = member(2)
    private val adminZed = member(3)
    private val bob = member(4)
    private val bobby = member(5)
    private val alice = member(6)
    private val bobAgain = member(7)
    private val unnamed = member(8)
    private val keyOnly = member(9)
    private val titles =
        mapOf(
            self.memberIdHex to "Mia",
            adminAda.memberIdHex to "Ada",
            adminZed.memberIdHex to "zed",
            bob.memberIdHex to "Bob",
            bobby.memberIdHex to "bobby",
            alice.memberIdHex to "Alice Bobson",
            bobAgain.memberIdHex to "BOB",
            unnamed.memberIdHex to null,
            // The roster shows a key fallback for a member without a profile name.
            keyOnly.memberIdHex to "npub1abc…xyz",
        )
    private val names = memberNames(titles, Locale.ENGLISH, unnamed = setOf(keyOnly.memberIdHex))
    private val admins = setOf(self, adminAda, adminZed)
    private val roles = GroupMemberRoles({ it == self }, { it in admins })
    private val adminsOnly = GroupMemberListView(role = GroupMemberRoleFilter.Admins)
    private val none = emptyList<AppGroupMemberRecordFfi>()

    /** The #612 order the page receives: you, admins, then members, each by name. */
    private val ordered = listOf(self, adminAda, adminZed, unnamed, alice, bob, bobAgain, bobby, keyOnly)

    private fun arrange(
        view: GroupMemberListView = GroupMemberListView.DEFAULT,
        query: String = "",
        resolvedHex: String? = null,
        source: List<AppGroupMemberRecordFfi> = ordered,
        deviceStatus: GroupMemberDeviceStatus = GroupMemberDeviceStatus.Hidden,
    ) = arrangeGroupMembers(source, names, roles, view, GroupMemberQuery(query, resolvedHex), deviceStatus)

    @Test
    fun defaultViewWithoutQueryKeepsTheRosterUnchanged() {
        assertSame(ordered, arrange())
    }

    @Test
    fun roleFiltersKeepTheDefaultOrderAndCountYouByYourRole() {
        assertEquals(listOf(self, adminAda, adminZed), arrange(adminsOnly))
        assertEquals(
            listOf(unnamed, alice, bob, bobAgain, bobby, keyOnly),
            arrange(GroupMemberListView(role = GroupMemberRoleFilter.Members)),
        )
    }

    @Test
    fun nameSortsKeepYouFirstUnnamedLastAndBreakDuplicateNamesById() {
        // A key fallback is not a name: it lists after every named member, ahead of an empty title by id.
        assertEquals(
            listOf(self, adminAda, alice, bob, bobAgain, bobby, adminZed, unnamed, keyOnly),
            arrange(GroupMemberListView(sort = GroupMemberSort.NameAscending)),
        )
        assertEquals(
            listOf(self, adminZed, bobby, bob, bobAgain, alice, adminAda, keyOnly, unnamed),
            arrange(GroupMemberListView(sort = GroupMemberSort.NameDescending)),
        )
    }

    @Test
    fun sortAndRoleCombine() {
        assertEquals(
            listOf(bobby, bob, bobAgain, alice, keyOnly, unnamed),
            arrange(GroupMemberListView(GroupMemberSort.NameDescending, GroupMemberRoleFilter.Members)),
        )
    }

    /** Applies device readiness alongside the existing name query, role filter and sort. */
    @Test
    fun deviceFiltersUseTheNamedReasonsAndComposeWithSearchRoleAndSort() {
        val answer =
            AccountDevicesReadinessFfi(
                AccountDevicesActivationFfi.MEMBERS_NEED_UPDATE,
                null,
                listOf(
                    AccountDevicesBlockerFfi(adminAda.memberIdHex, AccountDevicesBlockFfi.NEEDS_UPDATE),
                    AccountDevicesBlockerFfi(bob.memberIdHex, AccountDevicesBlockFfi.NEEDS_UPDATE),
                    AccountDevicesBlockerFfi(bobby.memberIdHex, AccountDevicesBlockFfi.NEEDS_REPLACEMENT),
                    AccountDevicesBlockerFfi(alice.memberIdHex, AccountDevicesBlockFfi.DEVICE_LIMIT_EXCEEDED),
                ),
            )
        val devices = deviceStatus(answer)
        val ready = GroupMemberListView(devices = GroupMemberDeviceFilter.Ready)
        val update = GroupMemberListView(devices = GroupMemberDeviceFilter.NeedsUpdate)
        assertEquals(listOf(adminZed, unnamed, bobAgain, keyOnly), arrange(ready, deviceStatus = devices))
        assertEquals(listOf(adminAda, bob), arrange(update, deviceStatus = devices))
        assertEquals(
            listOf(bob),
            arrange(
                update.copy(sort = GroupMemberSort.NameDescending, role = GroupMemberRoleFilter.Members),
                query = "bob",
                deviceStatus = devices,
            ),
        )
    }

    /** Someone the answer did not cover, you, and everyone while MDK has no usable answer stay out of both choices. */
    @Test
    fun deviceFiltersListOnlyMembersTheAnswerCovers() {
        val eligible = AccountDevicesReadinessFfi(AccountDevicesActivationFfi.ELIGIBLE, null, emptyList())
        val specific = GroupMemberDeviceFilter.entries - GroupMemberDeviceFilter.AnyStatus
        val covered = deviceStatus(eligible, members = listOf(self, bob))
        val ready = GroupMemberListView(devices = GroupMemberDeviceFilter.Ready)
        assertEquals(listOf(bob), arrange(ready, deviceStatus = covered))
        assertEquals(ordered, arrange(deviceStatus = covered))

        // Each of these reasons names the members it is about, so MDK naming nobody is an incomplete answer.
        val unnamedReason = eligible.copy(activation = AccountDevicesActivationFfi.MEMBERS_NEED_UPDATE)
        val noAnswer =
            listOf(deviceStatus(null), deviceStatus(eligible, verified = false), deviceStatus(unnamedReason))
        for (status in noAnswer + deviceStatus(eligible, isAdmin = false)) {
            assertFalse(status.hasAnswer)
            specific.forEach { assertEquals(none, arrange(GroupMemberListView(devices = it), deviceStatus = status)) }
        }
        noAnswer.forEach { assertTrue(it.canSeePeerStatus) }
        assertFalse(deviceStatus(eligible, isAdmin = false).canSeePeerStatus)
    }

    /**
     * What an admin's Members menu shows for every activation MDK can report. Showing a settled group as unavailable
     * tells the admin to wait for an answer that never comes. A value MDK adds fails here until someone decides.
     */
    @Test
    fun everyActivationIsPresentedAsWhatItMeans() {
        val expected =
            mapOf(
                AccountDevicesActivationFfi.ELIGIBLE to DeviceSection.Choices,
                AccountDevicesActivationFfi.MEMBERS_NEED_UPDATE to DeviceSection.Choices,
                AccountDevicesActivationFfi.DEVICES_NEED_REPLACEMENT to DeviceSection.Choices,
                AccountDevicesActivationFfi.DEVICE_LIMIT_EXCEEDED to DeviceSection.Choices,
                // Contradicts the viewer's admin role, so it is out of date and a newer answer is on its way.
                AccountDevicesActivationFfi.NOT_ADMIN to DeviceSection.Unavailable,
                // Settled for good: nobody waits on a device.
                AccountDevicesActivationFfi.ALREADY_ENABLED to DeviceSection.Hidden,
                AccountDevicesActivationFfi.LEGACY_GROUP to DeviceSection.Hidden,
            )
        assertEquals(
            "Decide how Members presents each value",
            AccountDevicesActivationFfi.entries.toSet(),
            expected.keys,
        )
        val shown =
            expected.mapValues { (activation, _) ->
                val status = deviceStatus(AccountDevicesReadinessFfi(activation, null, blockersFor(activation)))
                when {
                    !status.canSeePeerStatus -> DeviceSection.Hidden
                    status.hasAnswer -> DeviceSection.Choices
                    else -> DeviceSection.Unavailable
                }
            }
        assertEquals(expected, shown)
    }

    private enum class DeviceSection { Choices, Unavailable, Hidden }

    /** The blockers MDK sends an admin with [activation]: one account for a reason about members, otherwise none. */
    private fun blockersFor(activation: AccountDevicesActivationFfi): List<AccountDevicesBlockerFfi> {
        val block =
            when (activation) {
                AccountDevicesActivationFfi.MEMBERS_NEED_UPDATE -> AccountDevicesBlockFfi.NEEDS_UPDATE
                AccountDevicesActivationFfi.DEVICES_NEED_REPLACEMENT -> AccountDevicesBlockFfi.NEEDS_REPLACEMENT
                AccountDevicesActivationFfi.DEVICE_LIMIT_EXCEEDED -> AccountDevicesBlockFfi.DEVICE_LIMIT_EXCEEDED
                else -> null
            }
        return listOfNotNull(block?.let { AccountDevicesBlockerFfi(bob.memberIdHex, it) })
    }

    @Test
    fun nameQueryRanksExactThenPrefixThenSubstringCaseInsensitively() {
        // Exact (two "bob"s, default order between them), prefix, then a substring inside another name.
        assertEquals(listOf(bob, bobAgain, bobby, alice), arrange(query = "  bOb "))
        assertEquals(
            listOf(bob, bobAgain, bobby, alice),
            arrange(GroupMemberListView(sort = GroupMemberSort.NameAscending), query = "bob"),
        )
        assertEquals(listOf(alice), arrange(GroupMemberListView(role = GroupMemberRoleFilter.Members), query = "son"))
        assertEquals(none, arrange(adminsOnly, query = "bob"))
    }

    /** Accents matter neither in the query nor in the name, and an exact name still leads (#6200). */
    @Test
    fun nameQueryIgnoresAccents() {
        val jose = member(20)
        val josefa = member(21)
        val accented = memberNames(mapOf(jose.memberIdHex to "José", josefa.memberIdHex to "Josefa"), Locale.ENGLISH)
        for (text in listOf("jose", "JOSÉ")) {
            val found =
                arrangeGroupMembers(
                    listOf(josefa, jose, bob),
                    accented,
                    roles,
                    GroupMemberListView.DEFAULT,
                    GroupMemberQuery(text, null),
                    GroupMemberDeviceStatus.Hidden,
                )
            assertEquals(listOf(jose, josefa), found)
        }
    }

    @Test
    fun nameSortOrdersEachRankByName() {
        val rankedDescending = arrange(GroupMemberListView(sort = GroupMemberSort.NameDescending), query = "b")
        // Every match is a prefix except Alice Bobson and the key fallback; the ranks stay ahead of the name order.
        assertEquals(listOf(bobby, bob, bobAgain, alice, keyOnly), rankedDescending)
    }

    @Test
    fun identityQueryMatchesOnlyTheResolvedMemberAndNeverNames() {
        val npub = "npub1" + "q".repeat(58)
        assertEquals(listOf(bob), arrange(query = npub, resolvedHex = bob.memberIdHex.uppercase(Locale.ROOT)))
        assertEquals(emptyList<AppGroupMemberRecordFfi>(), arrange(query = npub))
        val hex = bobby.memberIdHex
        assertEquals(none, arrange(adminsOnly, hex, hex))
    }

    @Test
    fun nameSortsCollateAccentedNamesInTheUsersLocale() {
        val elodie = member(30)
        val omer = member(31)
        val cagla = member(32)
        val titles =
            mapOf(adminAda.memberIdHex to "Ada", elodie.memberIdHex to "Élodie", adminZed.memberIdHex to "Zed")
        val source = listOf(adminZed, elodie, adminAda)
        val noRoles = GroupMemberRoles({ false }, { false })
        val ascending = GroupMemberListView(sort = GroupMemberSort.NameAscending)
        val english =
            arrangeGroupMembers(source, memberNames(titles, Locale.ENGLISH), noRoles, ascending, GroupMemberQuery(""))
        assertEquals(listOf(adminAda, elodie, adminZed), english)
        // Turkish orders Ç after C and Ö after O, both before later letters.
        val turkishTitles =
            mapOf(cagla.memberIdHex to "Çağla", omer.memberIdHex to "Ömer", adminZed.memberIdHex to "Zeynep")
        val turkish =
            arrangeGroupMembers(
                listOf(adminZed, omer, cagla),
                memberNames(turkishTitles, Locale.forLanguageTag("tr")),
                noRoles,
                ascending,
                GroupMemberQuery(""),
            )
        assertEquals(listOf(cagla, omer, adminZed), turkish)
    }

    @Test
    fun turkishDottedCapitalStillMatchesAndSortsTheSameInEveryLocale() {
        val previous = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("tr-TR"))
        try {
            val ilker = member(20)
            val ivy = member(21)
            val titles = mapOf(ilker.memberIdHex to "İlker", ivy.memberIdHex to "ivy")
            val result =
                arrangeGroupMembers(
                    listOf(ivy, ilker),
                    memberNames(titles, Locale.forLanguageTag("tr-TR")),
                    GroupMemberRoles({ false }, { false }),
                    GroupMemberListView.DEFAULT,
                    GroupMemberQuery("ilk"),
                )
            assertEquals(listOf(ilker), result)
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun fiveHundredMembersArrangeStablyAndQuickly() {
        val members = (1..500).map { member(100 + it) }
        val titles = members.mapIndexed { index, member -> member.memberIdHex to "Member ${index % 37}" }.toMap()
        val manyRoles = GroupMemberRoles({ it == members[0] }, { members.indexOf(it) % 9 == 0 })
        val view = GroupMemberListView(GroupMemberSort.NameDescending, GroupMemberRoleFilter.Members)
        val names = memberNames(titles, Locale.ENGLISH)
        val first = arrangeGroupMembers(members, names, manyRoles, view, GroupMemberQuery("member 1"))
        val started = System.nanoTime()
        repeat(20) {
            assertEquals(first, arrangeGroupMembers(members, names, manyRoles, view, GroupMemberQuery("member 1")))
        }
        val perPassMs = (System.nanoTime() - started) / 20 / 1_000_000.0
        assertTrue("one 500-member arrangement took $perPassMs ms", perPassMs < 100.0)
        // Exact "Member 1" rows lead, then the "Member 1x" prefixes; no admin is listed.
        assertEquals("member 1", titles.getValue(first.first().memberIdHex)?.lowercase(Locale.ROOT))
        assertTrue(first.none { members.indexOf(it) % 9 == 0 })
    }

    @Test
    fun savedViewRestoresAndUnknownNamesFallBackToDefault() {
        val scope = SaverScope { true }
        val view =
            GroupMemberListView(
                GroupMemberSort.NameDescending,
                GroupMemberRoleFilter.Admins,
                GroupMemberDeviceFilter.Ready,
            )
        val saved = with(GroupMemberListView.Saver) { scope.save(view) }!!
        assertEquals(view, GroupMemberListView.Saver.restore(saved))
        assertEquals(
            view.copy(devices = GroupMemberDeviceFilter.AnyStatus),
            GroupMemberListView.Saver.restore("NameDescending|Admins"),
        )
        assertEquals(GroupMemberListView.DEFAULT, GroupMemberListView.Saver.restore("Newest|Guests"))
        assertEquals(3, view.activeCount)
    }

    /** The status after MDK gave [readiness] for a group with these [members]. */
    private fun deviceStatus(
        readiness: AccountDevicesReadinessFfi?,
        members: List<AppGroupMemberRecordFfi> = ordered,
        verified: Boolean = true,
        isAdmin: Boolean = true,
    ): GroupMemberDeviceStatus {
        val owner = AccountDevicesReadOwner("account", "group", 0, isAdmin)
        val revision = AccountDevicesReadRevision(owner, 0, null, members, verified, mutation = Unit)
        return GroupMemberDeviceStatus.of(readiness?.let { AccountDevicesAnswer(it, revision) }, isAdmin)
    }

    private fun memberNames(
        shown: Map<String, String?>,
        locale: Locale,
        unnamed: Set<String> = emptySet(),
    ) = GroupMemberNames(shown, shown.filterValues { it != null }.keys - unnamed, locale)

    private fun member(n: Int) = AppGroupMemberRecordFfi("%064x".format(n), null, false)
}
