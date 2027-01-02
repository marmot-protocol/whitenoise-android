package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.foldGroupRecordForTest
import dev.ipf.whitenoise.android.state.noteOffWindowChange
import dev.ipf.whitenoise.android.state.presentedRow
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.GROUP
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.KNOWN
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.OLDER
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.roster
import dev.ipf.whitenoise.android.ui.common.LOOKALIKE_WARNING_BANNER_TAG
import dev.ipf.whitenoise.android.ui.group.GroupDetailsScreen
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The group lists of a profile and of a direct chat's details while a chat outside the loaded rows changes. The change
 * reads the complete chat list again, which forgets the groups whose members could not be read, so the lists have to
 * ask for those members again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1000dp-mdpi")
class AccountWideRosterRefreshTest {
    @get:Rule val composeRule = createComposeRule()
    private val fixture = DirectChatPeersFixture()
    private var directChat: ConversationController? = null

    /** Puts a group that the user administers outside the loaded rows. Nobody can read its members yet. */
    @Before
    fun addAnOlderGroup() {
        fixture.chats.foldGroupRecordForTest(group(TEAM).copy(name = TEAM_NAME, admins = listOf(ACCOUNT_HEX)))
        val row = presentedRow(TEAM)
        val title = PresentationTextFfi.Literal(TEAM_NAME)
        val older = row.copy(presentation = row.presentation.copy(title = title))
        fixture.complete = { listOf(presentedRow(GROUP), older) }
    }

    @After
    fun close() {
        directChat?.onCleared()
        fixture.close()
    }

    /** Adding someone to groups from a profile. */
    @Test
    fun aProfileStillOffersRetryAfterAChange() = assertRetryAfterAChange(::openAddToGroups)

    /** Making someone an admin from a profile. */
    @Test
    fun makingAnAdminStillOffersRetryAfterAChange() = assertRetryAfterAChange(::openMakeAdmin)

    /** Adding someone to groups from the details of a direct chat. */
    @Test
    fun aDirectChatStillOffersRetryAfterAChange() = assertRetryAfterAChange(::openDirectChat)

    /** A read from before the change that fails after it. */
    @Test
    fun aProfileOffersRetryForAReadThatOutlastsAChange() = assertRetryForAReadThatOutlastsAChange(::openAddToGroups)

    /** The same in a direct chat. */
    @Test
    fun aDirectChatOffersRetryForAReadThatOutlastsAChange() = assertRetryForAReadThatOutlastsAChange(::openDirectChat)

    /** Members that can be read after the change need no tap on Retry. */
    @Test
    fun aProfileListsAGroupThatBecameReadable() = assertListsAGroupThatBecameReadable(::openAddToGroups)

    /** The same in a direct chat. */
    @Test
    fun aDirectChatListsAGroupThatBecameReadable() = assertListsAGroupThatBecameReadable(::openDirectChat)

    /** And among the groups in common. */
    @Test
    fun groupsInCommonListAGroupThatBecameReadable() {
        openGroupsHub()
        await(hasTestTag("person_profile.groups"))
        composeRule.onNode(hasTestTag("person_profile.groups")).performScrollTo().performClick()
        assertAppearsAfterAChange(roster(KNOWN))
    }

    private fun assertRetryAfterAChange(open: () -> Unit) {
        open()
        await(retry)
        changeElsewhere()
        await(retry)
    }

    private fun assertRetryForAReadThatOutlastsAChange(open: () -> Unit) {
        val end = CompletableDeferred<Unit>()
        fixture.duringRosterRead = { end.await() }
        open()
        awaitIdling("members of the group requested") { TEAM in fixture.rosterReads }
        changeElsewhere()
        end.complete(Unit)
        await(retry)
    }

    private fun assertListsAGroupThatBecameReadable(open: () -> Unit) {
        open()
        await(retry)
        assertAppearsAfterAChange(roster())
    }

    /** Checks that the older group shows once a change comes with [members]. */
    private fun assertAppearsAfterAChange(members: List<AppGroupMemberRecordFfi>) {
        settle()
        fixture.rosters[TEAM] = members
        changeElsewhere()
        await(hasText(TEAM_NAME))
    }

    private fun openAddToGroups() {
        openGroupsHub()
        await(hasTestTag("person_profile.add_to_group"))
        composeRule.onNode(hasTestTag("person_profile.add_to_group")).performScrollTo().performClick()
    }

    private fun openMakeAdmin() {
        openGroupsHub()
        await(hasTestTag("person_profile.promote_groups"))
        composeRule.onNode(hasTestTag("person_profile.promote_groups")).performScrollTo().performClick()
    }

    /** Opens the groups of [KNOWN]'s profile. */
    private fun openGroupsHub() {
        show { ProfileSheet(fixture.state, KNOWN, { _, _ -> }, {}, {}) }
        // The followed contact has the same name. The banner moves the Groups row when it arrives.
        await(hasTestTag(LOOKALIKE_WARNING_BANNER_TAG))
        composeRule
            .onNode(hasTestTag("person_profile.groups_hub"))
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsEnabled()
            .performTouchInput { click() }
        await(hasTestTag("person_profile.groups_hub_screen"))
    }

    /** Opens the groups to add [KNOWN] to from the details of their direct chat. */
    private fun openDirectChat() {
        val controller =
            ConversationController(
                appState = fixture.state,
                initialGroup = group(OLDER).copy(name = ""),
                initialMemberSnapshot = GroupMemberSnapshot(roster(KNOWN)),
                accountRefOverride = ACCOUNT_REF,
                groupRosterReader = { _, _ -> error("members are known") },
            ).also { directChat = it }
        show { GroupDetailsScreen(fixture.state, controller, onBack = {}, onLeft = {}) }
        await(hasTestTag("chat_info.groups"))
        composeRule.onNode(hasTestTag("chat_info.groups")).performScrollTo().performClick()
        composeRule.onNode(hasTestTag("chat_info.add_to_group")).performScrollTo().performClick()
    }

    /** Reports a change of the older group that no loaded row shows, and waits until the list was read again. */
    private fun changeElsewhere() {
        val before = fixture.reads.get()
        composeRule.runOnIdle { fixture.chats.noteOffWindowChange(TEAM) }
        awaitIdling("the complete list read again") { fixture.reads.get() > before }
        settle()
    }

    private fun show(content: @Composable () -> Unit) = fixture.show(composeRule) { WhiteNoiseTheme { content() } }

    /** Lets work outside the main thread that already started show its result. */
    private fun settle() {
        Thread.sleep(SETTLE_MS)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        composeRule.waitForIdle()
    }

    private fun await(matcher: SemanticsMatcher) =
        awaitIdling(matcher.description) {
            composeRule.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }

    /** Waits for [condition] while the main thread keeps working. */
    private fun awaitIdling(
        message: String,
        condition: () -> Boolean,
    ) = composeRule.waitUntil(message, WAIT_MS) {
        shadowOf(android.os.Looper.getMainLooper()).idle()
        Snapshot.sendApplyNotifications()
        condition()
    }

    private companion object {
        const val WAIT_MS = 10_000L
        const val SETTLE_MS = 500L
        const val TEAM_NAME = "Old friends"
        val TEAM = "c3".repeat(32)
        val retry = hasText("Retry")
    }
}
