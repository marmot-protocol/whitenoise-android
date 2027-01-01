package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.core.LookalikeCandidate
import dev.ipf.whitenoise.android.state.currentProjectedItems
import dev.ipf.whitenoise.android.state.isDmPeerKnownBlocked
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.KNOWN
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.NAME
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.OLDER
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.OTHER_REF
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.PEOPLE
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.STRANGER
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.WARNING
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.directRow
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.roster
import dev.ipf.whitenoise.android.ui.profile.rememberAccountWideChats
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentLinkedQueue

/** Who counts as known through a direct chat, whether or not the chat list has loaded that chat. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class DirectChatPeersTest {
    @get:Rule val composeRule = createComposeRule()
    private var fixture = DirectChatPeersFixture()

    @After
    fun close() = fixture.close()

    /** The older chat takes the warning from its person only, with one read for the whole list. */
    @Test
    fun anOlderDirectChatMakesOnlyItsPersonKnown() {
        fixture.complete = { listOf(directRow(OLDER, KNOWN)) }
        showRows()
        awaitWarned(STRANGER)
        settle()
        assertEquals(setOf(STRANGER), warned())
        assertEquals(1, fixture.reads.get())
    }

    /** A direct chat that does not name its person yet has its members read. */
    @Test
    fun anOlderDirectChatWithoutANamedPersonCountsOnceItsMembersAreRead() {
        fixture.rosters[OLDER] = roster(KNOWN)
        fixture.complete = { listOf(directRow(OLDER)) }
        showRows()
        awaitWarned(STRANGER)
    }

    /** Once a self-only roster is confirmed, the name in the row cannot keep its former peer trusted. */
    @Test
    fun aConfirmedSelfOnlyDirectChatForgetsItsFormerPeer() = assertRosterOverridesDirectRow(roster())

    /** An old direct row cannot keep trust when its confirmed roster has more than two people. */
    @Test
    fun aConfirmedGroupRosterOverridesAnOlderDirectRow() = assertRosterOverridesDirectRow(roster(KNOWN, STRANGER))

    /** Opens the warning rows, then reads the actual roster under an older row still marked direct. */
    private fun assertRosterOverridesDirectRow(members: List<AppGroupMemberRecordFfi>) {
        val readRoster = CompletableDeferred<Unit>()
        val confirmed = CompletableDeferred<Unit>()
        fixture.rosters[OLDER] = members
        fixture.complete = { listOf(directRow(OLDER, KNOWN)) }
        fixture.show(composeRule) {
            val holder = rememberAccountWideChats(fixture.state, fixture.state.activeAccountRef)
            val snapshot = holder.current().snapshot
            LaunchedEffect(snapshot) {
                if (snapshot != null) {
                    readRoster.await()
                    check(snapshot.readMembersLocally(setOf(OLDER)).isEmpty())
                    confirmed.complete(Unit)
                }
            }
            ProvideLookalikeRows(fixture.state, accountWide = holder) {
                Column { PEOPLE.forEach { Row(it) } }
            }
        }
        awaitWarned(STRANGER)
        readRoster.complete(Unit)
        awaitIdling("the confirmed roster") { confirmed.isCompleted }
        awaitWarned(KNOWN, STRANGER)
    }

    /** When the list leaves the kind open, the chat counts once its members show that it is a direct one. */
    @Test
    fun anOlderChatOfUnknownKindCountsOnceItsMembersAreRead() {
        fixture.rosters[OLDER] = roster(KNOWN)
        val older = directRow(OLDER) { copy(conversationKind = ChatConversationKindFfi.UNKNOWN) }
        val staleTitle = older.presentation.copy(title = PresentationTextFfi.UnnamedGroup(3uL))
        fixture.complete = { listOf(older.copy(presentation = staleTitle)) }
        showRows()
        awaitWarned(STRANGER)
    }

    /** A loaded one does not wait for the complete list, not even when reading that list fails. */
    @Test
    fun aLoadedChatOfUnknownKindCountsOnceItsMembersAreRead() {
        fixture.rosters[OLDER] = roster(KNOWN)
        fixture.complete = { error("read failed") }
        fixture.chats.setChatListVisible(false)
        val openKind = directRow(OLDER) { copy(conversationKind = ChatConversationKindFfi.UNKNOWN) }
        fixture.chats.applyChatListRow(openKind.row)
        showRows()
        awaitWarned(STRANGER)
    }

    /** With a third member it is a group, which makes nobody known. */
    @Test
    fun anOlderChatOfUnknownKindWithMoreMembersDoesNotCount() {
        fixture.rosters[OLDER] = roster(KNOWN, SOMEONE)
        assertDoesNotCount { copy(conversationKind = ChatConversationKindFfi.UNKNOWN) }
        assertTrue(OLDER in fixture.rosterReads)
    }

    /**
     * After a cold start nothing has read the older person's stored name, and nobody else has that name. A stranger who
     * copies it is warned about all the same, and no relay is asked.
     */
    @Test
    fun aCopyOfAnOlderPersonIsWarnedAboutAfterAColdStart() {
        startCold(stored = mapOf(KNOWN to NAME))
        fixture.complete = { listOf(directRow(OLDER, KNOWN)) }
        showRows()
        awaitWarned(STRANGER)
        assertEquals(emptyList<String>(), fixture.profileRequests.toList())
    }

    /** A cold direct-chat name still protects against copies when the block list has not loaded. */
    @Test
    fun aCopyOfAnOlderPersonIsWarnedAboutWithoutABlockList() {
        startCold(stored = mapOf(KNOWN to NAME))
        val blocks = fixture.state.runtimeMirrors.blocks
        blocks.stop()
        fixture.complete = { listOf(directRow(OLDER, KNOWN)) }
        showRows()
        awaitWarned(STRANGER)
    }

    /** An account with very many direct chats has a limited number of names read, the first of the list, each once. */
    @Test
    fun onlyTheFirstNamesOfAVeryLongListAreRead() {
        startCold(stored = emptyMap())
        fixture.complete = { MANY.map { person -> directRow(person.reversed(), person) { ranked(person) } } }
        assertNamesRead(MANY.dropLast(1), among = MANY)
    }

    /** A draft promotes an old chat into the same bounded name read as the top of the chat list. */
    @Test
    fun aDraftMovesAnOlderChatIntoTheNameRead() {
        startCold(stored = emptyMap())
        fixture.complete = { MANY.map { person -> directRow(person.reversed(), person) { ranked(person) } } }
        fixture.state.draftStore.set(ACCOUNT_REF, MANY.last().reversed(), TextFieldValue("Draft"))
        assertNamesRead(MANY.dropLast(2) + MANY.last(), among = MANY)
    }

    /** A loaded chat from the end of the list, as a folder can show, takes no earlier person's place. */
    @Test
    fun aLoadedChatFromTheEndOfAVeryLongListTakesNobodysPlace() {
        startCold(stored = emptyMap())
        fixture.complete = { MANY.map { person -> directRow(person.reversed(), person) { ranked(person) } } }
        fixture.load(id = MANY.last().reversed(), person = MANY.last()) { ranked(MANY.last()) }
        // The loaded row can have its own person's name read, so only the others say who was chosen.
        assertNamesRead(MANY.dropLast(1), among = MANY.dropLast(1))
    }

    /** Resolving a newer chat can move a known person into the range the app reads. */
    @Test
    fun aNewerChatMovesItsAlreadyKnownPeerIntoTheNameRead() {
        val duplicate = "e1".repeat(32)
        val rosterReady = CompletableDeferred<Unit>()
        startColdWithManyChats {}
        fixture.rosters[duplicate] = roster(MANY.last())
        fixture.duringRosterRead = { if (it == duplicate) rosterReady.await() }
        fixture.complete = {
            MANY.map { person -> directRow(person.reversed(), person) { ranked(person) } } +
                directRow(duplicate) { copy(activitySortAt = (MANY.size + 1).toULong()) }
        }
        showRows()
        awaitIdling("the first names") { namesShown() == NAMES_READ }
        assertTrue(MANY.last() !in fixture.nameReads)
        rosterReady.complete(Unit)
        awaitIdling("the known peer's name") { MANY.last() in fixture.nameReads }
    }

    /** The names are read for the screen, so closing it ends the work. */
    @Test
    fun leavingTheScreenStopsReadingNames() {
        val left = CompletableDeferred<Unit>()
        var shown by mutableStateOf(true)
        startColdWithManyChats { if (fixture.nameReads.size > SOME) left.await() }
        fixture.show(composeRule) { if (shown) ProvideLookalikeRows(fixture.state) {} }
        awaitIdling("more than $SOME names read") { fixture.nameReads.size > SOME }
        composeRule.runOnIdle { shown = false }
        composeRule.waitForIdle()
        left.complete(Unit)
        settle()
        assertEquals(SOME + 1, fixture.nameReads.size)
    }

    /** Somebody who comes on screen meanwhile gets a name at once. */
    @Test
    fun aNameOnScreenDoesNotWaitForTheOthers() {
        val finished = CompletableDeferred<Unit>()
        startColdWithManyChats { person -> if (person != SOMEONE) finished.await() }
        showRows()
        awaitIdling("names being read") { fixture.nameReads.isNotEmpty() }
        settle()
        val profiles = fixture.state.profiles
        composeRule.runOnIdle { profiles.profilePresentation(SOMEONE) }
        awaitIdling("the name on screen") { profiles.cachedPresentation(SOMEONE) != null }
        finished.complete(Unit)
    }

    /** Every published name builds the comparison again, so the names of a group come together. */
    @Test
    fun namesArriveInGroups() {
        val finished = CompletableDeferred<Unit>()
        startColdWithManyChats { if (fixture.nameReads.size > SOME) finished.await() }
        showRows()
        awaitIdling("more than $SOME names read") { fixture.nameReads.size > SOME }
        settle()
        assertEquals(0, namesShown())
        finished.complete(Unit)
        awaitIdling("all names shown") { namesShown() == NAMES_READ }
    }

    /** The complete list can be long, so an older chat's row is made once and a group's not at all. */
    @Test
    fun anOlderRowIsMadeOnce() {
        val rows = ConcurrentLinkedQueue<String>()
        val members = fixture.chats.memberCacheByGroup
        fixture.chats.memberCacheByGroup =
            object : Map<String, List<AppGroupMemberRecordFfi>> by members {
                override fun get(key: String) = members[key].also { rows.add(key) }
            }
        val team = "c3".repeat(32)
        fixture.complete = {
            listOf(directRow(OLDER, KNOWN), directRow(team) { copy(conversationKind = ChatConversationKindFfi.GROUP) })
        }
        showRows()
        awaitWarned(STRANGER)
        settle()
        assertEquals(listOf(OLDER), rows.filter { it == OLDER || it == team })
    }

    /** Until the read is done both people carry the warning. */
    @Test
    fun theWarningStaysWhileTheListIsRead() {
        val arrival = CompletableDeferred<Unit>()
        fixture.complete = {
            arrival.await()
            listOf(directRow(OLDER, KNOWN))
        }
        showRows()
        awaitWarned(KNOWN, STRANGER)
        settle()
        assertEquals(setOf(KNOWN, STRANGER), warned())

        arrival.complete(Unit)
        awaitWarned(STRANGER)
    }

    /** A read that fails takes no warning away. */
    @Test
    fun aFailedReadKeepsTheWarning() {
        fixture.complete = { error("read failed") }
        assertKnownStaysWarned()
    }

    /** An invitation that waits for an answer is not a direct chat the user accepted. */
    @Test
    fun aPendingRequestDoesNotCount() = assertDoesNotCount { copy(pendingConfirmation = true) }

    /** Neither does a chat the user left. */
    @Test
    fun aChatTheUserLeftDoesNotCount() = assertDoesNotCount { copy(selfMembership = SelfMembershipFfi.LEFT) }

    /** Being in an older group together does not make anyone known. */
    @Test
    fun anOlderGroupDoesNotCount() {
        fixture.rosters[OLDER] = roster(KNOWN)
        assertDoesNotCount { copy(groupName = "Team", conversationKind = ChatConversationKindFfi.GROUP) }
    }

    /** A blocked person is not known through an older direct chat. */
    @Test
    fun anOlderDirectChatWithABlockedPersonDoesNotCount() {
        fixture.block(KNOWN)
        assertDoesNotCount { this }
    }

    /** Nor through a loaded one. */
    @Test
    fun aLoadedDirectChatWithABlockedPersonDoesNotCount() {
        fixture.block(KNOWN)
        fixture.load(OLDER, KNOWN)
        assertKnownStaysWarned()
    }

    /** Loaded and older accepted chats still count if their account's block list cannot be read. */
    @Test
    fun directChatsStayKnownWithoutABlockList() {
        val blocks = fixture.state.runtimeMirrors.blocks
        blocks.stop()
        fixture.load(OLDER, KNOWN)
        val loadOlderChat = CompletableDeferred<Unit>()
        fixture.complete = {
            loadOlderChat.await()
            listOf(directRow("c3".repeat(32), STRANGER))
        }
        showRows()
        awaitWarned(STRANGER)
        loadOlderChat.complete(Unit)
        awaitWarned()

        composeRule.runOnIdle { blocks.install(BlockListSnapshotFfi(0uL, emptyList()), ACCOUNT_REF) }
        awaitWarned()
        composeRule.runOnIdle { blocks.markUnavailable() }
        settle()
        assertEquals(emptySet<String>(), warned())
    }

    /** If the list fails after a block, that block still excludes the peer from direct-chat trust. */
    @Test
    fun aKnownBlockStillCountsWhenTheBlockListBecomesUnavailable() {
        val blocks = fixture.state.runtimeMirrors.blocks
        fixture.block(KNOWN)
        fixture.complete = { listOf(directRow(OLDER, KNOWN)) }
        assertKnownStaysWarned()

        composeRule.runOnIdle { blocks.markUnavailable() }
        settle()
        assertEquals(setOf(KNOWN, STRANGER), warned())
    }

    /** Blocking someone while the list is open brings the warning back. */
    @Test
    fun blockingAKnownPersonBringsTheWarningBack() {
        fixture.complete = { listOf(directRow(OLDER, KNOWN)) }
        showRows()
        awaitWarned(STRANGER)
        composeRule.runOnIdle { fixture.block(KNOWN) }
        awaitWarned(KNOWN, STRANGER)
    }

    /** A stale title count must not put a blocked direct peer in the agent directory. */
    @Test
    fun agentDirectoryChecksTheSameRosterAsDirectChatTrust() {
        fixture.block(KNOWN)
        fixture.load(OLDER, KNOWN) { copy(conversationKind = ChatConversationKindFfi.UNKNOWN) }
        val row = fixture.chats.currentProjectedItems().single { it.group.groupIdHex == OLDER }
        val staleTitle = row.copy(presentationMemberCount = 3)
        assertTrue(fixture.state.isDmPeerKnownBlocked(staleTitle, ACCOUNT_REF))
    }

    /** A newly pending request overrides an accepted chat still present in the complete list. */
    @Test
    fun aLoadedRequestCannotInheritTrustFromAnOlderAcceptedRow() {
        fixture.complete = { listOf(directRow(OLDER, KNOWN)) }
        showRows()
        awaitWarned(STRANGER)
        composeRule.runOnIdle {
            fixture.chats.applyChatListRow(directRow(OLDER, KNOWN) { copy(pendingConfirmation = true) }.row)
        }
        awaitWarned(KNOWN, STRANGER)
        settle()
        assertEquals(setOf(KNOWN, STRANGER), warned())
    }

    /** A chat that gets loaded behind a conversation is in neither the visible chat list nor the rest of the list. */
    @Test
    fun aChatLoadedBehindAConversationStillCounts() {
        fixture.complete = { listOf(directRow(OLDER, KNOWN)) }
        fixture.chats.setChatListVisible(false)
        showRows()
        awaitWarned(STRANGER)
        composeRule.runOnIdle { fixture.load(OLDER, KNOWN) }
        settle()
        awaitWarned(STRANGER)
    }

    /** One account's direct chats make nobody known to another one. */
    @Test
    fun aSwitchToAnotherAccountDropsTheResult() {
        fixture.complete = { listOf(directRow(OLDER, KNOWN)) }
        showRows()
        awaitWarned(STRANGER)
        composeRule.runOnIdle { fixture.activate(OTHER_REF) }
        awaitWarned(KNOWN, STRANGER)
    }

    /** A read that ends after the switch is dropped as well. */
    @Test
    fun aReadThatEndsAfterASwitchIsDropped() {
        val arrival = CompletableDeferred<Unit>()
        fixture.complete = {
            arrival.await()
            listOf(directRow(OLDER, KNOWN))
        }
        showRows()
        awaitWarned(KNOWN, STRANGER)
        composeRule.waitUntil(WAIT_MS) { fixture.reads.get() == 1 }
        composeRule.runOnIdle { fixture.activate(OTHER_REF) }
        arrival.complete(Unit)
        settle()
        awaitWarned(KNOWN, STRANGER)
    }

    /** Checks that an older direct chat with [KNOWN], turned into another one by [change], leaves the warning on. */
    private fun assertDoesNotCount(change: ChatListRowFfi.() -> ChatListRowFfi) {
        fixture.complete = { listOf(directRow(OLDER, KNOWN, change)) }
        assertKnownStaysWarned()
    }

    /** Checks that [KNOWN] is still warned about once the complete list was read. */
    private fun assertKnownStaysWarned() {
        showRows()
        awaitWarned(KNOWN, STRANGER)
        composeRule.waitUntil(WAIT_MS) { fixture.reads.get() > 0 }
        settle()
        assertEquals(setOf(KNOWN, STRANGER), warned())
    }

    /** Checks that of [among] exactly the [expected] people have their stored names read, each once. */
    private fun assertNamesRead(
        expected: List<String>,
        among: List<String>,
    ) {
        showRows()
        val people = among.toSet()
        awaitIdling("$NAMES_READ names read") { fixture.nameReads.count { it in people } >= NAMES_READ }
        settle()
        assertEquals(expected, fixture.nameReads.filter { it in people }.sorted())
    }

    /** This row at the place in the chat list that [person] has among [MANY]. */
    private fun ChatListRowFfi.ranked(person: String): ChatListRowFfi {
        val fromTheEnd = MANY.size - MANY.indexOf(person)
        return copy(activitySortAt = fromTheEnd.toULong())
    }

    /** Starts over with a direct chat with each of [MANY] and no names, and runs [duringNameRead] in every lookup. */
    private fun startColdWithManyChats(duringNameRead: suspend (String) -> Unit) {
        startCold(stored = emptyMap())
        fixture.duringNameRead = duringNameRead
        fixture.complete = { MANY.map { person -> directRow(person.reversed(), person) } }
    }

    /** How many of [MANY] the app has the result of a lookup for. */
    private fun namesShown(): Int = MANY.count { fixture.state.profiles.cachedPresentation(it) != null }

    /** Waits for [condition] while the main thread keeps working. */
    private fun awaitIdling(
        message: String,
        condition: () -> Boolean,
    ) = composeRule.waitUntil(message, WAIT_MS) {
        shadowOf(android.os.Looper.getMainLooper()).idle()
        condition()
    }

    /** Starts over with a store that holds the names in [stored], none of them read yet. */
    private fun startCold(stored: Map<String, String>) {
        fixture.close()
        fixture = DirectChatPeersFixture(stored, cold = true)
    }

    /** Lists the three people with their warnings, as the pickers and the member list do. */
    private fun showRows() {
        fixture.show(composeRule) {
            ProvideLookalikeRows(fixture.state) {
                Column { PEOPLE.forEach { Row(it) } }
            }
        }
    }

    /** The warning line of [person]. */
    @Composable
    private fun Row(person: String) =
        Column(Modifier.testTag(person)) {
            lookalikeSecondaryContent(LookalikeCandidate(person, listOf(NAME)), existing = null)?.invoke()
        }

    /** The people whose row carries the warning. */
    private fun warned(): Set<String> =
        PEOPLE.filterTo(hashSetOf()) { person ->
            val line = hasText(WARNING) and hasAnyAncestor(hasTestTag(person))
            composeRule.onAllNodes(line, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }

    /** Waits until exactly [people] carry the warning. */
    private fun awaitWarned(vararg people: String) {
        val expected = people.toSet()
        awaitIdling("warned about $expected") { warned() == expected }
    }

    /** Lets work outside the main thread that already started show its result. */
    private fun settle() {
        Thread.sleep(SETTLE_MS)
        composeRule.waitForIdle()
    }

    private companion object {
        const val WAIT_MS = 10_000L
        const val SETTLE_MS = 500L
        const val NAMES_READ = 1_000

        /** Fewer names than are published together. */
        const val SOME = 20
        val SOMEONE = "d4".repeat(32)

        /** One person more than have their names read. */
        val MANY = List(NAMES_READ + 1) { "%064x".format(it + 1) }
    }
}
