package dev.ipf.whitenoise.android.ui.common

import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.ui.settings.peopleConditionRows
import dev.ipf.whitenoise.android.ui.settings.withSavedPeople
import dev.ipf.whitenoise.android.ui.share.ShareAccountAliases
import dev.ipf.whitenoise.android.ui.share.chatRow
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.share.member
import dev.ipf.whitenoise.android.ui.share.shareProfileIds
import dev.ipf.whitenoise.android.ui.share.shareTargetPresentation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PickerSearchTest {
    private val hex = "a".repeat(64)
    private val npub = "npub1424242424242424242424242424242424242424242424242424qamrcaj"
    private val alice = WhiteNoisePickerItem.person(hex, "Alice", searchNpub = npub)
    private val other = WhiteNoisePickerItem.person("b".repeat(64), "Alice")

    /** Lowercasing İ adds a combining dot, which must not break prefix or exact matches. */
    @Test fun dottedCapitalIMatchesTitlesAcrossPickers() {
        val chat =
            ChatListItem(
                group = group(hex).copy(name = "İpek"),
                latest = null,
                otherMemberAccount = null,
                memberCount = 3,
                memberSnapshot = null,
            )
        val share = shareTargetPresentation(chat, emptyMap(), GroupTitleCopy.Default)
        val row = WhiteNoisePickerItem(hex, share.title, chat = chat)
        val person = alice.copy(title = "İpek")
        for (text in listOf(" İpek ", " ip ")) {
            val query = PickerQuery(text)
            assertTrue(share.matches(query))
            assertTrue(query.matchesChatTitle(chat, share.title))
            assertEquals(listOf(row, person), entityPickerRows(listOf(row, person, other), query))
        }
    }

    /** Share, Forward and folder pickers find a name typed with or without its accent (#6200). */
    @Test fun accentsDoNotHideNamesAcrossPickers() {
        for ((name, text) in listOf("José" to "jose", "Jose" to "José")) {
            val chat =
                ChatListItem(
                    group = group(hex).copy(name = name),
                    latest = null,
                    otherMemberAccount = null,
                    memberCount = 3,
                    memberSnapshot = null,
                )
            val share = shareTargetPresentation(chat, emptyMap(), GroupTitleCopy.Default)
            val person = alice.copy(title = name)
            val query = PickerQuery(text)
            assertTrue(share.matches(query))
            assertTrue(query.matchesChatTitle(chat, share.title))
            assertEquals(listOf(person), entityPickerRows(listOf(person, other), query))
        }
    }

    /** A shared display name or avatar seed cannot identify a person. */
    @Test fun keyMatchesOnlyItsPersonEvenWithDuplicateNamesAndAnIdenticalFolderSeed() {
        val rows = listOf(alice, other, WhiteNoisePickerItem(hex, "Family"))
        assertEquals(listOf(alice, other), entityPickerRows(rows, PickerQuery(" aLiC ")))
        assertEquals(listOf(alice), entityPickerRows(rows, PickerQuery(hex.uppercase())))
        assertEquals(listOf(alice), entityPickerRows(rows, PickerQuery(npub.take(8))))
        assertTrue(entityPickerRows(rows, PickerQuery("npub1")).isEmpty())
        assertTrue(entityPickerRows(rows, PickerQuery("aaaaaaa")).isEmpty())
        assertEquals(listOf(other), entityPickerRows(rows, PickerQuery("alice"), setOf(other.id)))
    }

    /** A missing profile leaves only the selection ID and its abbreviated label. */
    @Test fun savedPeopleStayRemovableByFullKeyWithoutACachedProfile() {
        val condition = peopleConditionRows(listOf(other), listOf(other.id, hex))
        val notification = withSavedPeople(listOf(other), setOf(other.id, hex)) { "Unavailable" }
        for (rows in listOf(condition, notification)) {
            assertEquals(listOf(other.id, hex), rows.map { it.id })
            assertEquals(hex, entityPickerRows(rows, PickerQuery(hex)).single().id)
            assertEquals(hex, entityPickerRows(rows, PickerQuery(npub)).single().id)
            assertEquals(hex, rows.last().officialAccount)
        }
    }

    /** A sheet without app state has only the displayed title and the row's own keys. */
    @Test fun npubPrefixAloneDoesNotTurnPeopleNamesIntoKeys() {
        val named = alice.copy(title = "npub1 club")
        val compact = other.copy(title = "npub1cafe")
        val rows = listOf(named, compact)
        assertEquals(listOf(named), entityPickerRows(rows, PickerQuery("club")))
        assertEquals(listOf(compact), entityPickerRows(rows, PickerQuery("cafe")))
        assertEquals(rows, entityPickerRows(rows, PickerQuery("npub1")))
        assertTrue(entityPickerRows(listOf(alice.copy(title = npub)), PickerQuery("npub1")).isEmpty())
        assertTrue(entityPickerRows(listOf(alice.copy(title = hex)), PickerQuery("aaa")).isEmpty())
    }

    /** Abbreviated identities are visible labels, but short fragments must not match them as names. */
    @Test fun abbreviatedKeyLabelsRespectTheSameThresholdAsHiddenKeys() {
        val saved = peopleConditionRows(emptyList(), listOf(hex))
        val fallback = listOf(alice.copy(title = "npub142424...4qamrcaj"))
        assertTrue(entityPickerRows(saved, PickerQuery("aaa")).isEmpty())
        assertTrue(entityPickerRows(fallback, PickerQuery("npub1")).isEmpty())
        assertEquals(saved, entityPickerRows(saved, PickerQuery("")))
        assertEquals(saved, entityPickerRows(saved, PickerQuery("aaaaaaaa")))
        assertEquals(fallback, entityPickerRows(fallback, PickerQuery(npub.take(8))))
    }

    /** Share initially has the peer ID alone while the display key loads off the main thread. */
    @Test fun pastedNpubMatchesAnUncachedPeerButNeverAnIdenticalGroupId() {
        val id = "d".repeat(64)
        val dm =
            ChatListItem(
                group = group(id),
                latest = null,
                otherMemberAccount = hex,
                memberCount = 2,
                memberSnapshot = null,
                projection = chatRow(id),
            )
        val aliases = mapOf(hex to ShareAccountAliases("Maya", listOf("Maya"), listOf(hex)))
        val query = PickerQuery(npub)
        assertTrue(shareTargetPresentation(dm, aliases, GroupTitleCopy.Default).matches(query))

        val room =
            dm.copy(
                group = group(hex),
                projection = chatRow(hex).copy(conversationKind = ChatConversationKindFfi.GROUP),
            )
        val target = shareTargetPresentation(room, aliases, GroupTitleCopy.Default)
        assertFalse(target.matches(query))
        assertTrue(target.matches(PickerQuery(hex)))
    }

    /** A two-person group can retain a peer presentation without becoming a searchable DM. */
    @Test fun projectedGroupDoesNotIndexItsMembersOrAStaleDirectChatPeer() {
        val owner = "c".repeat(64)
        val id = "d".repeat(64)
        val dm =
            ChatListItem(
                group = group(id),
                latest = null,
                otherMemberAccount = hex,
                memberCount = 2,
                memberSnapshot = GroupMemberSnapshot(listOf(member(owner, true), member(hex, false))),
                projection = chatRow(id),
                ownerAccountIdHex = owner,
            )
        val group = dm.copy(projection = chatRow(id).copy(conversationKind = ChatConversationKindFfi.GROUP))
        assertEquals(listOf(hex), pickerPeerIds(dm, owner))
        assertTrue(pickerPeerIds(group, owner).isEmpty())
        val alias = ShareAccountAliases("Maya", listOf("Maya", "İpek"), listOf(hex, npub))
        val aliases = mapOf(hex to alias)
        val before = shareTargetPresentation(dm, aliases, GroupTitleCopy.Default)
        val after = shareTargetPresentation(group, aliases, GroupTitleCopy.Default)
        assertEquals(listOf(hex), shareProfileIds(group, owner))
        assertEquals("Maya", after.title)
        assertTrue(before.matches(PickerQuery("ip")))
        assertFalse(after.matches(PickerQuery("ip")))
        assertFalse(after.matches(PickerQuery(hex)))
        assertFalse(after.matches(PickerQuery(npub)))
        assertTrue(after.matches(PickerQuery("maya")))
        assertTrue(after.matches(PickerQuery(id)))
        val named = group.copy(group = group.group.copy(name = "Team"))
        assertTrue(shareProfileIds(named, owner).isEmpty())
        assertFalse(PickerQuery("npub1").matchesChatTitle(dm, "npub142424...4qamrcaj"))
        assertTrue(PickerQuery("npub1").matchesChatTitle(group, "npub1 club"))
    }

    /** Key-shaped words are still valid names. */
    @Test fun shortHexWordsMatchNamesAndNeverSearchHiddenIdentifiers() {
        val query = PickerQuery(" Cafe ")
        assertTrue(query.matchesName("cafe society"))
        assertFalse(query.matchesKey("cafebabecafebabe"))
        assertTrue(PickerQuery("CAFEbabe").matchesKey("cafebabecafebabe"))
        assertFalse(PickerQuery(npub).matchesKey(hex))
    }
}
