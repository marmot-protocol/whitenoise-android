package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.AccountSwitchProfileSeed
import dev.ipf.whitenoise.android.state.KnownAgentAccounts
import dev.ipf.whitenoise.android.state.presentedRow
import dev.ipf.whitenoise.android.ui.chats.newchat.ContactPickerScreen
import dev.ipf.whitenoise.android.ui.chats.newchat.LocalRecipientSearchSource
import dev.ipf.whitenoise.android.ui.chats.newchat.MemberReviewGroup
import dev.ipf.whitenoise.android.ui.chats.newchat.NewGroupCreationFlow
import dev.ipf.whitenoise.android.ui.chats.newchat.NewGroupRecipientPickerScreen
import dev.ipf.whitenoise.android.ui.chats.newchat.NewMessageScreen
import dev.ipf.whitenoise.android.ui.chats.newchat.RecordingRecipientSearchSource
import dev.ipf.whitenoise.android.ui.chats.newchat.resolvedRecipient
import dev.ipf.whitenoise.android.ui.chats.newchat.searchRow
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.GROUP
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.KNOWN
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.NAME
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.OLDER
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.STRANGER
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.WARNING
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.directRow
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.roster
import dev.ipf.whitenoise.android.ui.conversation.ConversationInviteActions
import dev.ipf.whitenoise.android.ui.conversation.ConversationInvitePreview
import dev.ipf.whitenoise.android.ui.conversation.ConversationScope
import dev.ipf.whitenoise.android.ui.group.GroupDetailsScreen
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import dev.ipf.whitenoise.android.ui.profile.ProfileSheet
import dev.ipf.whitenoise.android.ui.settings.AiAgentsDetailRoute
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.profile
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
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
    private var fixture = DirectChatPeersFixture()
    private val selected = mutableStateListOf<RecipientSearch.Candidate>()
    private var older = directRow(OLDER, KNOWN)

    @After
    fun close() = fixture.close()

    /** Group details warn about the stranger among the members only. */
    @Test
    fun theMemberListKnowsAnOlderDirectChat() {
        showMemberList()
        assertOnlyTheStrangerKeepsTheWarning(MEMBER)
    }

    /** They do so as well when the list does not say that the older chat is a direct one. */
    @Test
    fun theMemberListKnowsAnOlderChatOfUnknownKind() {
        fixture.rosters[OLDER] = roster(KNOWN)
        older = directRow(OLDER) { copy(conversationKind = ChatConversationKindFfi.UNKNOWN) }
        theMemberListKnowsAnOlderDirectChat()
    }

    /** And when that chat gets loaded while the list is open, where the hidden chat list does not read its members. */
    @Test
    fun theMemberListReadsAChatLoadedBehindIt() {
        fixture.rosters[OLDER] = roster(KNOWN)
        older = directRow(OLDER) { copy(conversationKind = ChatConversationKindFfi.UNKNOWN) }
        fixture.chats.setChatListVisible(false)
        showMemberList()
        awaitCount(warningOf(MEMBER, KNOWN), 1)
        composeRule.runOnIdle { fixture.chats.applyChatListRow(older.row) }
        arrival.complete(Unit)
        awaitCount(warningOf(MEMBER, KNOWN), 0)
        awaitCount(warningOf(MEMBER, STRANGER), 1)
    }

    /** An open profile stops warning about a copied name once the only chat with its owner was left elsewhere. */
    @Test
    fun anOpenProfileForgetsAnOlderChatLeftElsewhere() {
        startCold(KNOWN, STRANGER)
        show { ProfileSheet(fixture.state, STRANGER, { _, _ -> }, {}, {}) }
        arrival.complete(Unit)
        awaitCount(banner, 1)
        assertListRead(times = 1)
        composeRule.runOnIdle { fixture.leaveElsewhere(OLDER) }
        awaitCount(banner, 0)
        assertListRead(times = 2)
    }

    /** A profile that is opened again reads a contact's name that could not be read the first time. */
    @Test
    fun aReopenedProfileReadsANameThatFailed() {
        startCold(STRANGER)
        fixture.names[KNOWN] = NAME
        fixture.duringNameRead = { error("name failed") }
        var open by mutableStateOf(true)
        show { if (open) ProfileSheet(fixture.state, STRANGER, { _, _ -> }, {}, {}) }
        arrival.complete(Unit)
        composeRule.waitUntil(WAIT_MS) { KNOWN in fixture.nameReads }
        assertListRead(times = 1)
        awaitCount(banner, 0)
        fixture.duringNameRead = {}
        composeRule.runOnIdle { open = false }
        composeRule.runOnIdle { open = true }
        awaitCount(banner, 1)
    }

    /** A foreground read that failed leaves the contact's name available to retry on a new screen. */
    @Test
    fun aProfileReadsAContactNameAfterAnEarlierForegroundReadFailed() {
        startCold(STRANGER)
        fixture.duringNameRead = { error("name failed") }
        val warmed = CompletableDeferred<Unit>()
        var open by mutableStateOf(false)
        show {
            LaunchedEffect(Unit) {
                fixture.state.profiles.warmProfilePresentationsBlocking(listOf(KNOWN))
                warmed.complete(Unit)
            }
            if (open) ProfileSheet(fixture.state, STRANGER, { _, _ -> }, {}, {})
        }
        composeRule.waitUntil(WAIT_MS) { warmed.isCompleted }
        fixture.names[KNOWN] = NAME
        fixture.duringNameRead = {}
        composeRule.runOnIdle { open = true }
        arrival.complete(Unit)
        awaitCount(banner, 1)
    }

    /** So does New chat among its suggestions. */
    @Test
    fun newChatKnowsAnOlderDirectChat() {
        show { NewMessageScreen(fixture.state, {}, {}, { _, _ -> }) }
        assertOnlyTheStrangerKeepsTheWarning("creation.person.")
    }

    /** After a cold start it warns about a copied name that only its own suggestions have read. */
    @Test
    fun newChatWarnsAboutACopyAfterAColdStart() {
        startCold(KNOWN, STRANGER)
        show { NewMessageScreen(fixture.state, {}, {}, { _, _ -> }) }
        assertOnlyTheStrangerGetsAWarning("creation.person.")
    }

    /** So does the picker for a new group. */
    @Test
    fun theNewGroupPickerKnowsAnOlderDirectChat() {
        show { NewGroupRecipientPickerScreen(fixture.state, selected, {}, {}) }
        assertOnlyTheStrangerKeepsTheWarning("new_group.person.")
    }

    /** It warns about such a copy as well. */
    @Test
    fun theNewGroupPickerWarnsAboutACopyAfterAColdStart() {
        startCold(KNOWN, STRANGER)
        show { NewGroupRecipientPickerScreen(fixture.state, selected, {}, {}) }
        assertOnlyTheStrangerGetsAWarning("new_group.person.")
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
        assertListRead(times = 1)
    }

    /** That picker warns about such a copy too. */
    @Test
    fun theContactPickerWarnsAboutACopyAfterAColdStart() {
        startCold(KNOWN, STRANGER)
        show { ContactPickerScreen(fixture.state, "Add", selected, {}, {}) }
        arrival.complete(Unit)
        awaitCount(hasText(WARNING), 1)
    }

    /** A generated label from a pasted key makes no name claim in New message. */
    @Test
    fun newMessageDoesNotWarnAboutAGeneratedLabel() {
        assertOnlyAnAuthoredNameWarns { NewMessageScreen(fixture.state, {}, {}, { _, _ -> }) }
    }

    /** The group recipient picker also distinguishes generated labels from claimed names. */
    @Test
    fun newGroupDoesNotWarnAboutAGeneratedLabel() {
        assertOnlyAnAuthoredNameWarns { NewGroupRecipientPickerScreen(fixture.state, selected, {}, {}) }
    }

    /** The contact picker uses the same rule for pasted keys. */
    @Test
    fun contactPickerDoesNotWarnAboutAGeneratedLabel() {
        assertOnlyAnAuthoredNameWarns { ContactPickerScreen(fixture.state, "Add", selected, {}, {}) }
    }

    /** A selected row can retain a removed private nickname. Only the published claim warns. */
    @Test
    fun aClearedNicknameInShareIsNotABrandClaim() {
        startCold()
        val state = fixture.state
        val nickname = "White Noise"
        state.setContactNickname(STRANGER, nickname)
        val picked = state.resolvedRecipient(STRANGER)
        assertEquals(nickname, picked.displayName)
        assertTrue(picked.hasNickname)
        selected.add(picked)
        show { ContactPickerScreen(state, "Share user", selected, {}, {}) }
        arrival.complete(Unit)
        awaitCount(hasText(nickname), 1)

        composeRule.runOnIdle {
            state.setContactNickname(STRANGER, "")
            selected.add(
                RecipientSearch.Candidate(
                    "47".repeat(32),
                    "Public profile",
                    "",
                    searchProfile = profile("Public profile", name = "whitenoiseapp"),
                ),
            )
        }
        awaitCount(hasText("Unofficial account"), 1)
        assertListRead(times = 1)
        awaitCount(hasText("Unofficial account"), 1)
    }

    @Test
    fun aClearedPublicNameInShareStopsWarning() {
        assertOnlyTheCurrentPublicNameWarns { ContactPickerScreen(fixture.state, "Share user", selected, {}, {}) }
    }

    @Test
    fun aClearedPublicNameInNewGroupStopsWarning() {
        assertOnlyTheCurrentPublicNameWarns { NewGroupRecipientPickerScreen(fixture.state, selected, {}, {}) }
    }

    /** A retained directory name warns until a refreshed profile removes the name. */
    @Test
    fun aClearedDirectoryNameInShareStopsWarning() {
        assertOnlyTheCurrentPublicNameWarns(searchProfile = profile("White Noise")) {
            ContactPickerScreen(fixture.state, "Share user", selected, {}, {})
        }
    }

    /** A retained directory address warns until a refreshed profile removes it. */
    @Test
    fun aClearedDirectoryAddressInNewGroupStopsWarning() {
        val searchProfile = profile("Public profile").copy(nip05 = "support@whitenoise.chat")
        assertOnlyTheCurrentPublicNameWarns(searchProfile = searchProfile) {
            NewGroupRecipientPickerScreen(fixture.state, selected, {}, {})
        }
    }

    /** A notification that still supplies the displayed name keeps its warning after selection in Share. */
    @Test
    fun shareKeepsTheWarningForASelectedNotificationName() {
        assertSelectedNotificationNameWarns { ContactPickerScreen(fixture.state, "Share user", selected, {}, {}) }
    }

    /** New group keeps the same warning when a pasted key is selected. */
    @Test
    fun newGroupKeepsTheWarningForASelectedNotificationName() {
        assertSelectedNotificationNameWarns { NewGroupRecipientPickerScreen(fixture.state, selected, {}, {}) }
    }

    /** Selecting a directory name in Share keeps the warning while the local profile is still unnamed. */
    @Test
    fun shareKeepsTheWarningForASelectedDirectoryName() {
        assertSelectedDirectoryProfileWarns(profile("White Noise")) {
            ContactPickerScreen(fixture.state, "Share user", selected, {}, {})
        }
    }

    /** Selecting a directory name in New group keeps the warning while the local profile is still unnamed. */
    @Test
    fun newGroupKeepsTheWarningForASelectedDirectoryName() {
        assertSelectedDirectoryProfileWarns(profile("White Noise")) {
            NewGroupRecipientPickerScreen(fixture.state, selected, {}, {})
        }
    }

    /** Selecting a directory name in Add members keeps the warning while the local profile is still unnamed. */
    @Test
    fun addMembersKeepsTheWarningForASelectedDirectoryName() {
        val group = MemberReviewGroup(GROUP, "Active group", colorSeed = GROUP)
        assertSelectedDirectoryProfileWarns(profile("White Noise").copy(name = null)) {
            ContactPickerScreen(fixture.state, "Add members", selected, {}, {}, reviewGroup = group)
        }
    }

    /** A directory address still warns after selection even when the visible name is ordinary. */
    @Test
    fun newGroupKeepsTheWarningForASelectedDirectoryAddress() {
        val directory = profile("Public profile").copy(nip05 = "support@whitenoise.chat")
        assertSelectedDirectoryProfileWarns(directory) {
            NewGroupRecipientPickerScreen(fixture.state, selected, {}, {})
        }
    }

    private fun assertSelectedDirectoryProfileWarns(
        directory: UserProfileMetadataFfi,
        content: @Composable () -> Unit,
    ) {
        startCold()
        val state = fixture.state
        val name = checkNotNull(directory.displayName)
        val warning = hasText("Unofficial account")
        val unnamed = directory.copy(name = null, displayName = null, nip05 = null)
        state.profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(STRANGER, unnamed, null, null))
        val result = searchRow(STRANGER, name, followed = false).copy(profile = directory)
        val source = RecordingRecipientSearchSource { listOf(result) }
        show { CompositionLocalProvider(LocalRecipientSearchSource provides source) { content() } }
        arrival.complete(Unit)
        val query = name.substringBefore(' ')
        composeRule.onNode(hasSetTextAction()).performTextReplacement(query)
        composeRule.waitUntil("the on-device search for $query starts", WAIT_MS) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            query in source.deviceQueries
        }
        val row = hasText(name) and hasClickAction()
        awaitCount(hasText(name), 1)
        awaitCount(warning, 1)

        composeRule.onNode(row).performClick()
        composeRule.runOnIdle { assertEquals(STRANGER, selected.single().accountIdHex) }
        awaitCount(hasText(name), 1)
        awaitCount(warning, 1)

        composeRule.runOnIdle {
            val updated = unnamed.copy(about = "Updated public profile")
            state.profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(STRANGER, updated, null, null))
        }
        awaitCount(warning, 0)
        awaitCount(hasText(name), 0)
    }

    private fun assertSelectedNotificationNameWarns(content: @Composable () -> Unit) {
        startCold()
        val state = fixture.state
        val senderName = "White Noise"
        val warning = hasText("Unofficial account")
        val unnamed = profile(senderName).copy(name = null, displayName = null)
        state.profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(STRANGER, unnamed, null, null))
        state.profiles.recordNotificationDisplayNameHint(STRANGER, senderName)
        show(content)
        arrival.complete(Unit)
        composeRule.onNode(hasSetTextAction()).performTextReplacement(STRANGER)
        awaitCount(hasText(senderName), 1)
        awaitCount(warning, 1)

        composeRule.onNode(hasClickAction() and hasText(senderName)).performClick()
        composeRule.runOnIdle { assertEquals(STRANGER, selected.single().accountIdHex) }
        awaitCount(hasText(senderName), 1)
        awaitCount(warning, 1)

        composeRule.runOnIdle { state.profiles.recordNotificationDisplayNameHint(STRANGER, "Another sender") }
        awaitCount(hasText("Another sender"), 1)
        awaitCount(warning, 0)
    }

    private fun assertOnlyTheCurrentPublicNameWarns(
        searchProfile: UserProfileMetadataFfi? = null,
        content: @Composable () -> Unit,
    ) {
        startCold()
        val state = fixture.state
        val brandedProfile = searchProfile ?: profile("White Noise")
        val name = checkNotNull(brandedProfile.displayName)
        val warning = hasText("Unofficial account")
        val picked =
            if (searchProfile == null) {
                state.profiles.applyAccountSwitchProfileSeed(
                    AccountSwitchProfileSeed(STRANGER, brandedProfile, name, null),
                )
                state.resolvedRecipient(STRANGER)
            } else {
                RecipientSearch.Candidate(
                    STRANGER,
                    name,
                    "",
                    searchProfile = searchProfile,
                    cachedProfileAtSelection = brandedProfile,
                    displayNameIsRealName = true,
                )
            }
        assertEquals(name, picked.displayName)
        selected.add(picked)
        show(content)
        arrival.complete(Unit)
        awaitCount(warning, 1)

        composeRule.runOnIdle {
            val cleared = brandedProfile.copy(displayName = null, name = null, nip05 = null)
            state.profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(STRANGER, cleared, null, null))
        }
        awaitCount(warning, 0)
        awaitCount(hasText(name), 0)

        composeRule.runOnIdle {
            state.profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(STRANGER, brandedProfile, name, null))
        }
        awaitCount(warning, 1)
        awaitCount(hasText(name), 1)
    }

    /** AI Agents needs the list for its agents and to warn about one that copies an older contact's stored name. */
    @Test
    fun aiAgentsReadsTheListOnce() {
        startCold(KNOWN, STRANGER)
        show {
            CompositionLocalProvider(LocalKnownAgentAccounts provides KnownAgentAccounts.of(listOf(STRANGER))) {
                AiAgentsDetailRoute(fixture.state, SettingsDetail.AiAgents, null, {}, {}, { _, _ -> }, {})
            }
        }
        composeRule.waitUntil(WAIT_MS) { fixture.reads.get() > 0 }
        arrival.complete(Unit)
        awaitCount(warningOf("ai_agents.agent.", STRANGER), 1)
        assertListRead(times = 1)
    }

    /** An invitation needs it for its card, which counts shared groups, and for the warning above its answers. */
    @Test
    fun anInvitationReadsTheListOnce() {
        val controller = fixture.conversation(pending = true, KNOWN)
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
        assertListRead(times = 1)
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

    /** Opens the pasted key's row and checks it before and after the same label becomes a published name. */
    private fun assertOnlyAnAuthoredNameWarns(content: @Composable () -> Unit) {
        startCold()
        val state = fixture.state
        state.setContactNickname(KNOWN, NAME)
        state.profiles.defaultPseudonyms.putIfCurrent(STRANGER, NAME) { true }
        show(content)
        arrival.complete(Unit)
        composeRule.onNode(hasSetTextAction()).performTextReplacement(STRANGER)
        awaitCount(hasText(NAME, substring = true), 1)
        assertListRead(times = 1)
        awaitCount(hasText(WARNING, substring = true), 0)
        composeRule.runOnIdle {
            state.profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(STRANGER, null, NAME, null))
        }
        awaitCount(hasText(WARNING, substring = true), 1)
    }

    /** Starts over after a cold start, with stored profiles of [people] under the same name and of nobody else. */
    private fun startCold(vararg people: String) {
        fixture.close()
        fixture = DirectChatPeersFixture(stored = people.associateWith { NAME }, cold = true)
    }

    /** Opens the members of the loaded group. */
    private fun showMemberList() {
        val controller = fixture.conversation(pending = false)
        show {
            LaunchedEffect(controller) { controller.retryMembers() }
            GroupDetailsScreen(fixture.state, controller, onBack = {}, onLeft = {}, autoOpenMembers = true)
        }
    }

    private fun showInvitationFrom(person: String) {
        val controller = fixture.conversation(pending = true, person)
        show { ConversationInviteActions(fixture.state, controller, onAccept = {}, onBack = {}) }
    }

    /** Checks the rows tagged [prefix] and the person's ID before and after the complete list arrives. */
    private fun assertOnlyTheStrangerKeepsTheWarning(prefix: String) {
        awaitCount(warningOf(prefix, KNOWN), 1)
        awaitCount(warningOf(prefix, STRANGER), 1)
        arrival.complete(Unit)
        awaitCount(warningOf(prefix, KNOWN), 0)
        awaitCount(warningOf(prefix, STRANGER), 1)
        assertListRead(times = 1)
    }

    /** Checks the rows tagged [prefix] and the person's ID once the complete list has arrived. */
    private fun assertOnlyTheStrangerGetsAWarning(prefix: String) {
        arrival.complete(Unit)
        awaitCount(warningOf(prefix, STRANGER), 1)
        awaitCount(warningOf(prefix, KNOWN), 0)
    }

    /** Checks that the complete list was read [times] in all once nothing is left to do. */
    private fun assertListRead(times: Int) {
        Thread.sleep(SETTLE_MS)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        composeRule.waitForIdle()
        assertEquals(times, fixture.reads.get())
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
        const val MEMBER = "chat_info.member."
        val banner = hasTestTag(LOOKALIKE_WARNING_BANNER_TAG)
    }
}
