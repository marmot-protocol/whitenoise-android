package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.core.LookalikeCandidate
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.KNOWN
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.NAME
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.OLDER
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.OTHER_REF
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.PEOPLE
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.STRANGER
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.WARNING
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.directRow
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.roster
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

    /** So does a chat whose kind the list leaves open, once its members show that it is a direct one. */
    @Test
    fun anOlderChatOfUnknownKindCountsOnceItsMembersAreRead() {
        fixture.rosters[OLDER] = roster(KNOWN)
        fixture.complete = { listOf(directRow(OLDER) { copy(conversationKind = ChatConversationKindFfi.UNKNOWN) }) }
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

    /** An account with very many direct chats has a limited number of names read, the first of the list, each once. */
    @Test
    fun onlyTheFirstNamesOfAVeryLongListAreRead() {
        startCold(stored = emptyMap())
        val people = List(NAMES_READ + 1) { "%064x".format(it + 1) }
        fixture.complete = { people.map { directRow(id = it.reversed(), person = it) } }
        showRows()
        composeRule.waitUntil(WAIT_MS) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            fixture.nameReads.count { it in people } >= NAMES_READ
        }
        settle()
        assertEquals(people.dropLast(1), fixture.nameReads.filter { it in people }.sorted())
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

    /** Blocking someone while the list is open brings the warning back. */
    @Test
    fun blockingAKnownPersonBringsTheWarningBack() {
        fixture.complete = { listOf(directRow(OLDER, KNOWN)) }
        showRows()
        awaitWarned(STRANGER)
        composeRule.runOnIdle { fixture.block(KNOWN) }
        awaitWarned(KNOWN, STRANGER)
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
        val message = "warned about $expected"
        composeRule.waitUntil(message, WAIT_MS) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            warned() == expected
        }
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
        val SOMEONE = "d4".repeat(32)
    }
}
