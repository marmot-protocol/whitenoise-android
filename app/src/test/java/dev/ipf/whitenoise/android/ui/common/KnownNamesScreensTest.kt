package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.presentedRow
import dev.ipf.whitenoise.android.ui.chats.newchat.ContactPickerScreen
import dev.ipf.whitenoise.android.ui.chats.newchat.NewGroupCreationFlow
import dev.ipf.whitenoise.android.ui.chats.newchat.NewGroupRecipientPickerScreen
import dev.ipf.whitenoise.android.ui.chats.newchat.NewMessageScreen
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.GROUP
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.KNOWN
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.OLDER
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.PEOPLE
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.STRANGER
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.WARNING
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.directRow
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.roster
import dev.ipf.whitenoise.android.ui.conversation.ConversationInviteActions
import dev.ipf.whitenoise.android.ui.conversation.ConversationInvitePreview
import dev.ipf.whitenoise.android.ui.conversation.ConversationScope
import dev.ipf.whitenoise.android.ui.group.GroupDetailsScreen
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import dev.ipf.whitenoise.android.ui.settings.AiAgentsDetailRoute
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The screens that warn about similar names, each with a namesake whose accepted direct chat only the complete chat
 * list holds. Every test starts with that list unread, so the warning is there first and leaves with the read. A screen
 * reads the list once, also when it needs it for more than its warnings.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1000dp-mdpi")
class KnownNamesScreensTest {
    @get:Rule val composeRule = createComposeRule()
    private val arrival = CompletableDeferred<Unit>()
    private val fixture = DirectChatPeersFixture()
    private val selected = mutableStateListOf<RecipientSearch.Candidate>()
    private var conversation: ConversationController? = null
    private var older = directRow(OLDER, KNOWN)

    @After
    fun close() {
        conversation?.onCleared()
        fixture.close()
    }

    /** Group details warn about the stranger among the members only. */
    @Test
    fun theMemberListKnowsAnOlderDirectChat() {
        val controller = conversation(pending = false)
        show {
            LaunchedEffect(controller) { controller.retryMembers() }
            GroupDetailsScreen(fixture.state, controller, onBack = {}, onLeft = {}, autoOpenMembers = true)
        }
        assertOnlyTheStrangerKeepsTheWarning("chat_info.member.")
    }

    /** They do so as well when the list does not say that the older chat is a direct one. */
    @Test
    fun theMemberListKnowsAnOlderChatOfUnknownKind() {
        fixture.rosters[OLDER] = roster(KNOWN)
        older = directRow(OLDER) { copy(conversationKind = ChatConversationKindFfi.UNKNOWN) }
        theMemberListKnowsAnOlderDirectChat()
    }

    /** So does New chat among its suggestions. */
    @Test
    fun newChatKnowsAnOlderDirectChat() {
        show { NewMessageScreen(fixture.state, {}, {}, { _, _ -> }) }
        assertOnlyTheStrangerKeepsTheWarning("creation.person.")
    }

    /** So does the picker for a new group. */
    @Test
    fun theNewGroupPickerKnowsAnOlderDirectChat() {
        show { NewGroupRecipientPickerScreen(fixture.state, selected, {}, {}) }
        assertOnlyTheStrangerKeepsTheWarning("new_group.person.")
    }

    /** And the same picker inside the flow that creates the group. */
    @Test
    fun creatingAGroupKnowsAnOlderDirectChat() {
        show { NewGroupCreationFlow(fixture.state, { _, _ -> }, {}, { 0L }, {}, emptyList(), {}) }
        assertOnlyTheStrangerKeepsTheWarning("new_group.person.")
    }

    /** And the picker that adds members, whose rows have no tag to tell them apart. */
    @Test
    fun theContactPickerKnowsAnOlderDirectChat() {
        show { ContactPickerScreen(fixture.state, "Add", selected, {}, {}) }
        awaitCount(hasText(WARNING), 2)
        arrival.complete(Unit)
        awaitCount(hasText(WARNING), 1)
        assertListReadOnce()
    }

    /** AI Agents needs the list for the agents in it and for its warnings. */
    @Test
    fun aiAgentsReadsTheListOnce() {
        show { AiAgentsDetailRoute(fixture.state, SettingsDetail.AiAgents, null, {}, {}, { _, _ -> }, {}) }
        arrival.complete(Unit)
        composeRule.waitUntil(WAIT_MS) { fixture.reads.get() > 0 }
        assertListReadOnce()
    }

    /** An invitation needs it for its card, which counts shared groups, and for the warning above its answers. */
    @Test
    fun anInvitationReadsTheListOnce() {
        val controller = conversation(pending = true, KNOWN)
        show {
            ConversationScope(controller, ACCOUNT_REF, GROUP) {
                Column {
                    Box(Modifier.weight(1f)) { ConversationInvitePreview(fixture.state, controller) }
                    ConversationInviteActions(fixture.state, controller, onAccept = {}, onBack = {})
                }
            }
        }
        awaitCount(banner, 1)
        arrival.complete(Unit)
        awaitCount(banner, 0)
        assertListReadOnce()
    }

    /** An invitation from someone with an older direct chat loses its warning. */
    @Test
    fun theInvitePreviewKnowsAnOlderDirectChat() {
        showInvitationFrom(KNOWN)
        awaitCount(banner, 1)
        arrival.complete(Unit)
        awaitCount(banner, 0)
    }

    /** One from someone without a direct chat keeps it. */
    @Test
    fun theInvitePreviewStillWarnsAboutAStranger() {
        showInvitationFrom(STRANGER)
        awaitCount(banner, 1)
        arrival.complete(Unit)
        Thread.sleep(SETTLE_MS)
        awaitCount(banner, 1)
    }

    private fun showInvitationFrom(person: String) {
        val controller = conversation(pending = true, person)
        show { ConversationInviteActions(fixture.state, controller, onAccept = {}, onBack = {}) }
    }

    /** Checks the rows tagged [prefix] and the person's ID before and after the complete list arrives. */
    private fun assertOnlyTheStrangerKeepsTheWarning(prefix: String) {
        awaitCount(warningOf(prefix, KNOWN), 1)
        awaitCount(warningOf(prefix, STRANGER), 1)
        arrival.complete(Unit)
        awaitCount(warningOf(prefix, KNOWN), 0)
        awaitCount(warningOf(prefix, STRANGER), 1)
        assertListReadOnce()
    }

    /** Checks that opening the screen read the complete list one time in all. */
    private fun assertListReadOnce() {
        Thread.sleep(SETTLE_MS)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        composeRule.waitForIdle()
        assertEquals(1, fixture.reads.get())
    }

    private fun warningOf(
        prefix: String,
        person: String,
    ): SemanticsMatcher {
        val row = hasTestTag("$prefix$person")
        return hasText(WARNING, substring = true) and (row or hasAnyAncestor(row))
    }

    private fun show(content: @Composable () -> Unit) {
        fixture.complete = {
            arrival.await()
            listOf(presentedRow(GROUP), older)
        }
        fixture.show(composeRule) { WhiteNoiseTheme { content() } }
    }

    /** The loaded group, or an invitation from [inviter] while [pending]. */
    private fun conversation(
        pending: Boolean,
        inviter: String? = null,
    ) = ConversationController(
        appState = fixture.state,
        initialGroup = group(GROUP).copy(pendingConfirmation = pending, welcomerAccountIdHex = inviter),
        initialMemberSnapshot = GroupMemberSnapshot(roster(*PEOPLE.toTypedArray())),
        accountRefOverride = ACCOUNT_REF,
        groupRosterReader = { _, id -> groupRoster(id) },
    ).also { conversation = it }

    /** The user and the three people as current members. */
    private fun groupRoster(id: String): GroupRosterFfi {
        val members =
            (PEOPLE + ACCOUNT_HEX).map { person ->
                val self = person == ACCOUNT_HEX
                GroupMemberDetailsFfi(
                    memberIdHex = person,
                    account = null,
                    local = self,
                    isAdmin = false,
                    isSelf = self,
                    npub = "npub-$person",
                    displayName = null,
                )
            }
        return GroupRosterFfi(
            id,
            members,
            1uL,
            1uL,
            SelfMembershipFfi.MEMBER,
            members.size.toUInt(),
            GroupLifecycleStateFfi.STABLE,
        )
    }

    /** Waits until [matcher] finds [count] nodes. */
    private fun awaitCount(
        matcher: SemanticsMatcher,
        count: Int,
    ) = composeRule.waitUntil("$count of ${matcher.description}", WAIT_MS) {
        shadowOf(android.os.Looper.getMainLooper()).idle()
        Snapshot.sendApplyNotifications()
        composeRule.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().size == count
    }

    private companion object {
        const val WAIT_MS = 10_000L
        const val SETTLE_MS = 500L
        val banner = hasTestTag(LOOKALIKE_WARNING_BANNER_TAG)
    }
}
