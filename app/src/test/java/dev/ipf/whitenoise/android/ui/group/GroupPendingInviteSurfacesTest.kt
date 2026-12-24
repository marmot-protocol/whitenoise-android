package dev.ipf.whitenoise.android.ui.group

import android.content.Context
import android.os.Looper
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AppInvitePlanFfi
import dev.ipf.marmotkit.AppInvitePlanMemberStatusFfi
import dev.ipf.marmotkit.AppInvitePlanStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestDraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupInvitePlanControllerTest
import dev.ipf.whitenoise.android.state.GroupRosterChangeResult
import dev.ipf.whitenoise.android.state.GroupRosterLoadState
import dev.ipf.whitenoise.android.state.OptimisticGroupRosterMutation
import dev.ipf.whitenoise.android.state.SubmittedMemberLabel
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.currentRosterChangeOwner
import dev.ipf.whitenoise.android.state.refreshManagementState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.chats.newchat.REVIEW_FIRST_MEMBER_HEX
import dev.ipf.whitenoise.android.ui.chats.newchat.REVIEW_FIRST_MEMBER_NPUB
import dev.ipf.whitenoise.android.ui.chats.newchat.REVIEW_SECOND_MEMBER_HEX
import dev.ipf.whitenoise.android.ui.chats.newchat.REVIEW_SECOND_MEMBER_NPUB
import dev.ipf.whitenoise.android.ui.profile.ProfileSheet
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsFixtures
import dev.ipf.whitenoise.android.ui.screenshot.ShotsLook
import dev.ipf.whitenoise.android.ui.screenshot.setThemedContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Group management and a person's profile show the pending members the Members page shows (#5931). */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class GroupPendingInviteSurfacesTest : ShotsComposeV2Test() {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val scope = CoroutineScope(Dispatchers.Main.immediate)
    private val release = CompletableDeferred<Unit>()
    private val pendingStatus = context.getString(R.string.invitation_pending)

    /** Ends the held invitation of each test. */
    @After fun endHeldInvitation() {
        release.complete(Unit)
        scope.cancel()
    }

    /** Both people appear in group management with their Members rows, and leave it when the invitation ends. */
    @Test fun groupManagementListsThePendingMembersUntilTheySettle() {
        val controller = showManagement(ShotsLook.Light)
        pendingRow(ADA_NPUB).performScrollTo().assertIsDisplayed()
        pendingRow(BEN_NPUB).performScrollTo().assertIsDisplayed()
        composeRule.runOnIdle { release.complete(Unit) }
        await { controller.pendingInviteMemberRefs.isEmpty() }
        composeRule.onNodeWithTag(GROUP_MANAGEMENT_PENDING_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(GROUP_MANAGEMENT_SCREEN_TAG).assertIsDisplayed()
    }

    /** Removing one unsent invitation from group management keeps the other person pending. */
    @Test fun groupManagementRemovesOnlyTheChosenUnsentInvitation() {
        val controller = showManagement(ShotsLook.Light)
        pendingRow(ADA_NPUB).performScrollTo().performClick()
        composeRule.onNodeWithText(context.getString(R.string.remove)).performClick()
        await { controller.pendingInviteMemberRefs == listOf(BEN) }
        pendingRow(ADA_NPUB).assertDoesNotExist()
        pendingRow(BEN_NPUB).performScrollTo().assertIsDisplayed()
    }

    /** The profile of a pending person says so in one passive, announced line, until the invitation ends. */
    @Test fun profileOfAPendingPersonShowsAndAnnouncesTheInvitation() {
        val controller = showProfile(ShotsLook.Light)
        val line = composeRule.onNode(hasText(pendingStatus) and politeLiveRegion)
        line.performScrollTo().assertIsDisplayed().assertHasNoClickAction()
        composeRule.onAllNodes(hasText("Ada Lovelace")).assertCountEquals(1)
        composeRule.onNodeWithText(pendingText(ADA_NPUB)).assertDoesNotExist()
        composeRule.runOnIdle { release.complete(Unit) }
        await { controller.pendingInviteMemberRefs.isEmpty() }
        composeRule.onNodeWithText(pendingStatus).assertDoesNotExist()
    }

    /** Someone an active invite plan has yet to add reads as a queued invitation on their profile. */
    @Test fun profileOfAPlannedPersonShowsAQueuedInvitation() {
        showProfile(ShotsLook.Light, held = false, plans = listOf(planAdding(ADA)))
        val queued = context.getString(R.string.toast_invitation_queued)
        await { composeRule.onAllNodes(hasText(queued)).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNode(hasText(queued) and politeLiveRegion).performScrollTo().assertIsDisplayed()
    }

    /** A current member's profile has no pending row, even while a plan still names them. */
    @Test fun profileOfAMemberShowsNoInvitation() {
        showProfile(ShotsLook.Light, held = false, plans = listOf(planAdding(ADA)), members = listOf(ADA))
        composeRule.onNodeWithText(context.getString(R.string.toast_invitation_queued)).assertDoesNotExist()
        composeRule.onNodeWithText(pendingStatus).assertDoesNotExist()
    }

    /** Light group management with two pending members under the administration group. */
    @Test fun groupManagementPendingLight() = captureManagement(ShotsLook.Light, "light")

    /** The same rows on the AMOLED theme. */
    @Test fun groupManagementPendingAmoled() = captureManagement(ShotsLook.Amoled, "amoled")

    /** The same rows right to left at double text size in the dark theme. */
    @Test fun groupManagementPendingDarkLargeRtl() = captureManagement(ShotsLook.DarkLargeRtl, "dark_large_rtl")

    /** Light profile of a pending person. */
    @Test fun profilePendingLight() = captureProfile(ShotsLook.Light, "light")

    /** The same profile on the AMOLED theme. */
    @Test fun profilePendingAmoled() = captureProfile(ShotsLook.Amoled, "amoled")

    /** The same profile right to left at double text size in the dark theme. */
    @Test fun profilePendingDarkLargeRtl() = captureProfile(ShotsLook.DarkLargeRtl, "dark_large_rtl")

    /** Records group management scrolled to its pending members. */
    private fun captureManagement(
        look: ShotsLook,
        name: String,
    ) {
        showManagement(look)
        pendingRow(ADA_NPUB).performScrollTo()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/group_management_pending_$name.png")
    }

    /** Records a pending person's profile scrolled to the invitation. */
    private fun captureProfile(
        look: ShotsLook,
        name: String,
    ) {
        showProfile(look)
        composeRule.onNodeWithText(pendingStatus).performScrollTo()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/profile_pending_invite_$name.png")
    }

    /** Opens group management from Details while both invitations are held before native. */
    private fun showManagement(look: ShotsLook): ConversationController {
        val state = appState()
        val controller = groupController(state)
        composeRule.setThemedContent(look) { GroupDetailsScreen(state, controller, onBack = {}, onLeft = {}) }
        makeReady(controller, held = true)
        composeRule.onNodeWithTag("chat_info.group_management").performScrollTo().performClick()
        composeRule
            .onNode(hasScrollToNodeAction() and (managementScreen or hasAnyAncestor(managementScreen)))
            .performScrollToNode(hasTestTag(GROUP_MANAGEMENT_PENDING_TAG))
        return controller
    }

    /** Opens Ada's profile from the group, with her invitation [held] or only named by [plans]. */
    private fun showProfile(
        look: ShotsLook,
        held: Boolean = true,
        plans: List<AppInvitePlanFfi> = emptyList(),
        members: List<String> = emptyList(),
    ): ConversationController {
        val state = appState()
        state.presentDiscoveredProfile(ADA_NPUB, ShotsFixtures.userProfile("Ada Lovelace"))
        val controller = groupController(state, plans, members)
        composeRule.setThemedContent(look) {
            ProfileSheet(state, ADA_NPUB, { _, _ -> }, {}, {}, adminController = controller)
        }
        makeReady(controller, held)
        return controller
    }

    /** Loads the roster and, when [held], submits one invitation for both people that waits before native. */
    private fun makeReady(
        controller: ConversationController,
        held: Boolean,
    ) {
        scope.launch {
            controller.refreshManagementState()
            if (held) holdInvitation(controller)
        }
        await {
            controller.memberRosterState == GroupRosterLoadState.READY &&
                controller.pendingInviteMemberRefs.size == if (held) 2 else 0
        }
        composeRule.waitForIdle()
    }

    /** Queues Ada and Ben as one local invitation and keeps it there until [release]. */
    private suspend fun holdInvitation(controller: ConversationController) {
        val invite =
            OptimisticGroupRosterMutation.Invite(
                memberRefs = listOf(BEN, ADA),
                memberLabels =
                    mapOf(
                        ADA to SubmittedMemberLabel("Ada Lovelace", ADA_NPUB),
                        BEN to SubmittedMemberLabel("Ben Okri", BEN_NPUB),
                    ),
            )
        val owner = checkNotNull(controller.currentRosterChangeOwner())
        controller.appState.groupRosterChanges.submit(owner, invite) { _, _ ->
            release.await()
            GroupRosterChangeResult(listOf(false))
        }
    }

    /** The pending row for the person with [npub] on group management. */
    private fun pendingRow(npub: String): SemanticsNodeInteraction {
        val inPendingList = hasAnyAncestor(hasTestTag(GROUP_MANAGEMENT_PENDING_TAG))
        return composeRule.onNode(hasText(pendingText(npub)) and inPendingList)
    }

    /** The pending line Members shows for [npub]. */
    private fun pendingText(npub: String): String {
        val shortKey = IdentityFormatter.short(npub)
        return context.getString(R.string.invite_pending, shortKey)
    }

    /** Runs the paused main looper until background work reaches [condition]. */
    private fun await(condition: () -> Boolean) =
        composeRule.waitUntil(timeoutMillis = 5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }

    /** An app state for the group's admin that resolves both invitees' keys. */
    private fun appState(): WhiteNoiseAppState {
        val account = GroupInvitePlanControllerTest.ACCOUNT
        val self = GroupInvitePlanControllerTest.SELF
        val state =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
                accountIdHexResolver = { ref ->
                    when (ref) {
                        account -> self
                        ADA_NPUB -> ADA
                        BEN_NPUB -> BEN
                        else -> ref
                    }
                },
                accounts = listOf(UiOtherFixtures.account(account, self)),
                activeAccountRef = account,
                profileReader = { null },
            )
        state.profiles.npubs.put(ADA, ADA_NPUB)
        state.profiles.npubs.put(BEN, BEN_NPUB)
        return state
    }

    /** A controller for a group the account administers with [members], and [plans] as its invite plans. */
    private fun groupController(
        state: WhiteNoiseAppState,
        plans: List<AppInvitePlanFfi> = emptyList(),
        members: List<String> = emptyList(),
    ): ConversationController {
        val self = GroupInvitePlanControllerTest.SELF
        val snapshot = GroupInvitePlanControllerTest.snapshot(listOf(self) + members, listOf(self))
        return ConversationController(
            appState = state,
            initialGroup = conversationTimelineTestGroup(),
            groupSnapshotReader = { _, _ -> snapshot },
            invitePlansReader = { _, _ -> plans },
        )
    }

    /** An active invite plan that has yet to add [person]. */
    private fun planAdding(person: String): AppInvitePlanFfi =
        GroupInvitePlanControllerTest.testPlan(
            status = AppInvitePlanStatusFfi.ACTIVE,
            members =
                listOf(
                    GroupInvitePlanControllerTest.planMember(
                        position = 0u,
                        accountIdHex = person,
                        initialAdmin = false,
                        status = AppInvitePlanMemberStatusFfi.Pending,
                    ),
                ),
        )

    private companion object {
        const val ADA = REVIEW_FIRST_MEMBER_HEX
        const val ADA_NPUB = REVIEW_FIRST_MEMBER_NPUB
        const val BEN = REVIEW_SECOND_MEMBER_HEX
        const val BEN_NPUB = REVIEW_SECOND_MEMBER_NPUB
        val managementScreen = hasTestTag(GROUP_MANAGEMENT_SCREEN_TAG)
        val politeLiveRegion = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
    }
}
