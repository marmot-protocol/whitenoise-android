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
import androidx.compose.ui.test.onAllNodesWithTag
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
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestDraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupInvitePlanControllerTest
import dev.ipf.whitenoise.android.state.GroupRosterChangeResult
import dev.ipf.whitenoise.android.state.GroupRosterLoadState
import dev.ipf.whitenoise.android.state.OptimisticGroupRosterMutation
import dev.ipf.whitenoise.android.state.ProfilePresentation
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.math.abs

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
        composeRule
            .onNodeWithText(context.getString(R.string.group_management_pending_invitations))
            .performScrollTo()
            .assertIsDisplayed()
        pendingRow(ADA_NPUB).performScrollTo().assertIsDisplayed()
        pendingRow(BEN_NPUB).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText(pendingFallbackText(ADA_NPUB)).assertDoesNotExist()
        composeRule.runOnIdle { release.complete(Unit) }
        await { controller.pendingInviteMemberRefs.isEmpty() }
        composeRule.onAllNodes(hasTestTag(GROUP_MANAGEMENT_PENDING_TAG)).assertCountEquals(0)
        composeRule
            .onNodeWithText(context.getString(R.string.group_management_pending_invitations))
            .assertDoesNotExist()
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

    /** A profile-less npub invitee whose default pseudonym cache is warm keeps the shortened npub subtitle fallback. */
    @Test fun profileLessInviteeWithWarmPseudonymKeepsShortNpubSubtitle() {
        val state = appState()
        val peerHex = "cd".repeat(32)
        val peerNpub = "npub1pseudonym0000000000000000000000000000000000000000000000000"
        val pseudonym = "Quiet Otter"
        state.profiles.npubs.put(peerHex, peerNpub)
        state.profiles.defaultPseudonyms.putIfCurrent(peerHex, pseudonym) { true }
        val controller = groupController(state)
        val invite =
            OptimisticGroupRosterMutation.Invite(
                memberRefs = listOf(peerHex),
                memberLabels = mapOf(peerHex to SubmittedMemberLabel(pseudonym, peerNpub)),
            )
        scope.launch {
            controller.refreshManagementState()
            val owner = checkNotNull(controller.currentRosterChangeOwner())
            controller.appState.groupRosterChanges.submit(owner, invite) { _, _ ->
                release.await()
                GroupRosterChangeResult(listOf(false))
            }
        }
        await {
            controller.memberRosterState == GroupRosterLoadState.READY &&
                controller.pendingInviteMemberRefs == listOf(peerHex)
        }
        composeRule.setThemedContent(ShotsLook.Light) {
            GroupPendingInviteRow(
                appState = state,
                invite = GroupPendingInvite(peerHex, queued = false),
                controller = controller,
                onCopy = {},
                onCancel = {},
            )
        }
        composeRule.onNodeWithText(pseudonym).assertIsDisplayed()
        composeRule.onNodeWithText(pendingFallbackText(peerNpub)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.invite_pending_plain)).assertDoesNotExist()
    }

    /**
     * When a live authored name arrives after a generated pseudonym was saved, both displayed name and subtitle update.
     */
    @Test fun liveAuthoredNameArrivingAfterGeneratedPseudonymUpdatesDisplayedLabelAndSubtitle() {
        val state = appState()
        val peerHex = "ce".repeat(32)
        val peerNpub = "npub1lateauthor00000000000000000000000000000000000000000000000"
        val pseudonym = "Quiet Otter"
        state.profiles.npubs.put(peerHex, peerNpub)
        state.profiles.defaultPseudonyms.putIfCurrent(peerHex, pseudonym) { true }
        val controller = groupController(state)
        val invite =
            OptimisticGroupRosterMutation.Invite(
                memberRefs = listOf(peerHex),
                memberLabels = mapOf(peerHex to SubmittedMemberLabel(pseudonym, peerNpub)),
            )
        scope.launch {
            controller.refreshManagementState()
            val owner = checkNotNull(controller.currentRosterChangeOwner())
            controller.appState.groupRosterChanges.submit(owner, invite) { _, _ ->
                release.await()
                GroupRosterChangeResult(listOf(false))
            }
        }
        await {
            controller.memberRosterState == GroupRosterLoadState.READY &&
                controller.pendingInviteMemberRefs == listOf(peerHex)
        }
        composeRule.setThemedContent(ShotsLook.Light) {
            GroupPendingInviteRow(
                appState = state,
                invite = GroupPendingInvite(peerHex, queued = false),
                controller = controller,
                onCopy = {},
                onCancel = {},
            )
        }
        composeRule.onNodeWithText(pseudonym).assertIsDisplayed()
        composeRule.onNodeWithText(pendingFallbackText(peerNpub)).assertIsDisplayed()

        // Simulate a live authored name arriving while the invitation is still pending.
        composeRule.runOnIdle {
            state.profiles.seedPresentationForTest(peerHex, ProfilePresentation("Grace Hopper", null))
            state.profiles.revisions.bump(peerHex)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Grace Hopper").assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.invite_pending_plain)).assertIsDisplayed()
        composeRule.onNodeWithText(pseudonym).assertDoesNotExist()
        composeRule.onNodeWithText(pendingFallbackText(peerNpub)).assertDoesNotExist()
    }

    /** Two pending invitees with the same name show their short keys, and removing one cancels only that memberRef. */
    @Test fun collidingPendingInviteesShowShortKeysAndRemovingOneKeepsTheOther() {
        val state = appState()
        val firstHex = "d1".repeat(32)
        val secondHex = "d2".repeat(32)
        val firstNpub = "npub1adafirst000000000000000000000000000000000000000000000001"
        val secondNpub = "npub1adasecond00000000000000000000000000000000000000000000002"
        state.profiles.npubs.put(firstHex, firstNpub)
        state.profiles.npubs.put(secondHex, secondNpub)
        val controller = groupController(state)
        val invite =
            OptimisticGroupRosterMutation.Invite(
                memberRefs = listOf(firstHex, secondHex),
                memberLabels =
                    mapOf(
                        firstHex to SubmittedMemberLabel("Ada Lovelace", firstNpub),
                        secondHex to SubmittedMemberLabel("Ada Lovelace", secondNpub),
                    ),
            )
        composeRule.setThemedContent(ShotsLook.Light) {
            GroupDetailsScreen(state, controller, onBack = {}, onLeft = {})
        }
        scope.launch {
            controller.refreshManagementState()
            val owner = checkNotNull(controller.currentRosterChangeOwner())
            controller.appState.groupRosterChanges.submit(owner, invite) { _, _ ->
                release.await()
                GroupRosterChangeResult(listOf(false))
            }
        }
        await {
            controller.memberRosterState == GroupRosterLoadState.READY &&
                controller.pendingInviteMemberRefs.size == 2
        }
        composeRule.onNodeWithTag("chat_info.group_management").performScrollTo().performClick()
        val firstPending =
            hasText(pendingFallbackText(firstNpub)) and hasAnyAncestor(hasTestTag(GROUP_MANAGEMENT_PENDING_TAG))
        val secondPending =
            hasText(pendingFallbackText(secondNpub)) and hasAnyAncestor(hasTestTag(GROUP_MANAGEMENT_PENDING_TAG))
        composeRule
            .onNode(hasScrollToNodeAction() and (managementScreen or hasAnyAncestor(managementScreen)))
            .performScrollToNode(firstPending)
        composeRule.onNode(firstPending).assertIsDisplayed()
        composeRule.onNode(secondPending).assertIsDisplayed()

        // Remove only the first colliding invitee; the second stays pending and drops its now-unneeded key suffix.
        composeRule.onNode(firstPending).performClick()
        composeRule.onNodeWithText(context.getString(R.string.remove)).performClick()
        await { controller.pendingInviteMemberRefs == listOf(secondHex) }
        composeRule.waitForIdle()
        assertEquals(listOf(secondHex), controller.pendingInviteMemberRefs)
        composeRule.onNode(firstPending).assertDoesNotExist()
        composeRule
            .onNode(
                hasText("Ada Lovelace") and
                    hasText(context.getString(R.string.invite_pending_plain)) and
                    hasAnyAncestor(hasTestTag(GROUP_MANAGEMENT_PENDING_TAG)),
            ).assertIsDisplayed()
    }

    /** Scanning pending invitees for duplicate names must not trigger network profile lookups for other invitees. */
    @Test fun duplicatePendingInviteeScanDoesNotRequestOffScreenProfiles() {
        val requestedProfiles = mutableListOf<String>()
        val firstHex = "e1".repeat(32)
        val secondHex = "e2".repeat(32)
        val thirdHex = "e3".repeat(32)
        val firstNpub = "npub1scanfirst00000000000000000000000000000000000000000000001"
        val secondNpub = "npub1scansecond0000000000000000000000000000000000000000000002"
        val thirdNpub = "npub1scanthird00000000000000000000000000000000000000000000003"
        val state =
            appState(
                profileReader = { hex ->
                    requestedProfiles += hex
                    null
                },
            )
        state.profiles.npubs.put(firstHex, firstNpub)
        state.profiles.npubs.put(secondHex, secondNpub)
        state.profiles.npubs.put(thirdHex, thirdNpub)
        val controller = groupController(state)
        val invite =
            OptimisticGroupRosterMutation.Invite(
                memberRefs = listOf(firstHex, secondHex, thirdHex),
                memberLabels =
                    mapOf(
                        firstHex to SubmittedMemberLabel("Ada Lovelace", firstNpub),
                        secondHex to SubmittedMemberLabel("Ada Lovelace", secondNpub),
                        thirdHex to SubmittedMemberLabel("Ben Okri", thirdNpub),
                    ),
            )
        scope.launch {
            controller.refreshManagementState()
            val owner = checkNotNull(controller.currentRosterChangeOwner())
            controller.appState.groupRosterChanges.submit(owner, invite) { _, _ ->
                release.await()
                GroupRosterChangeResult(listOf(false))
            }
        }
        await {
            controller.memberRosterState == GroupRosterLoadState.READY &&
                controller.pendingInviteMemberRefs.size == 3
        }
        composeRule.setThemedContent(ShotsLook.Light) {
            GroupPendingInviteRow(
                appState = state,
                invite = GroupPendingInvite(firstHex, queued = false),
                controller = controller,
                onCopy = {},
                onCancel = {},
            )
        }
        composeRule.onNodeWithText(pendingFallbackText(firstNpub)).assertIsDisplayed()
        assertTrue(
            "Duplicate-name scan must not trigger profile lookups for off-screen pending invitees: $requestedProfiles",
            secondHex !in requestedProfiles && thirdHex !in requestedProfiles,
        )
    }

    /** A large invite composes only the rows near the screen, and its last person can still be reached. */
    @Test fun groupManagementComposesOnlyThePendingRowsNearTheScreen() {
        val crowd = List(CROWD_SIZE) { "%064x".format(it + 1) to "npub1crowd%04d".format(it) }
        showManagement(ShotsLook.Light, crowd)
        // The newest person is listed first, so the last row belongs to the first one submitted.
        pendingRow(crowd.last().second).assertIsDisplayed()
        composeRule.onAllNodes(hasText(pendingFallbackText(crowd.first().second))).assertCountEquals(0)
        val composed = composeRule.onAllNodes(hasTestTag(GROUP_MANAGEMENT_PENDING_TAG)).fetchSemanticsNodes().size
        assertTrue("$composed of $CROWD_SIZE pending rows are composed", composed <= MAX_ROWS_NEAR_SCREEN)

        scrollManagementTo(crowd.first().second)
        pendingRow(crowd.first().second).assertIsDisplayed()
    }

    /** The profile of a pending person says so in one passive, announced line, until the invitation ends. */
    @Test fun profileOfAPendingPersonShowsAndAnnouncesTheInvitation() {
        val controller = showProfile(ShotsLook.Light)
        val line = composeRule.onNode(hasText(pendingStatus) and politeLiveRegion)
        line.performScrollTo().assertIsDisplayed().assertHasNoClickAction()
        composeRule.onAllNodes(hasText("Ada Lovelace")).assertCountEquals(1)
        composeRule.onNodeWithText(pendingFallbackText(ADA_NPUB)).assertDoesNotExist()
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

    /** The same rows right to left at double text size in the dark theme, with clocks vertically centered on rows. */
    @Test fun groupManagementPendingDarkLargeRtl() {
        captureManagement(ShotsLook.DarkLargeRtl, "dark_large_rtl")
        val rows = composeRule.onAllNodesWithTag(GROUP_MANAGEMENT_PENDING_TAG).fetchSemanticsNodes()
        val clocks =
            composeRule.onAllNodesWithTag(PENDING_INVITE_CLOCK_TAG, useUnmergedTree = true).fetchSemanticsNodes()
        assertEquals(rows.size, clocks.size)
        assertTrue(rows.isNotEmpty())
        rows.indices.forEach { index ->
            val rowBounds = rows[index].boundsInRoot
            val clockBounds = clocks[index].boundsInRoot
            val rowCenterY = (rowBounds.top + rowBounds.bottom) / 2f
            val clockCenterY = (clockBounds.top + clockBounds.bottom) / 2f
            val maxDriftPx = 4f
            assertTrue(
                "Clock center ($clockCenterY) must align with row center ($rowCenterY) on tall 200% RTL row",
                abs(clockCenterY - rowCenterY) <= maxDriftPx,
            )
        }
    }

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

    /** Opens group management at its pending rows while [invitees], given as id and npub, are held before native. */
    private fun showManagement(
        look: ShotsLook,
        invitees: List<Pair<String, String>> = adaAndBen,
    ): ConversationController {
        val state = appState()
        val controller = groupController(state)
        composeRule.setThemedContent(look) { GroupDetailsScreen(state, controller, onBack = {}, onLeft = {}) }
        makeReady(controller, invitees)
        composeRule.onNodeWithTag("chat_info.group_management").performScrollTo().performClick()
        // Two people fit on the screen together, so end at the lower row. A crowd starts at its first row.
        scrollManagementTo(if (invitees == adaAndBen) BEN_NPUB else invitees.last().second)
        return controller
    }

    /** Scrolls group management until the pending row for [npub] is composed and in view. */
    private fun scrollManagementTo(npub: String) {
        composeRule
            .onNode(hasScrollToNodeAction() and (managementScreen or hasAnyAncestor(managementScreen)))
            .performScrollToNode(pendingMatcher(npub))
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
        makeReady(controller, if (held) adaAndBen else emptyList())
        return controller
    }

    /** Loads the roster and submits one invitation for all [invitees], if any, that waits before native. */
    private fun makeReady(
        controller: ConversationController,
        invitees: List<Pair<String, String>>,
    ) {
        scope.launch {
            controller.refreshManagementState()
            if (invitees.isNotEmpty()) holdInvitation(controller, invitees)
        }
        await {
            controller.memberRosterState == GroupRosterLoadState.READY &&
                controller.pendingInviteMemberRefs.size == invitees.size
        }
        composeRule.waitForIdle()
    }

    /** Queues [invitees] as one local invitation and keeps it there until [release]. */
    private suspend fun holdInvitation(
        controller: ConversationController,
        invitees: List<Pair<String, String>>,
    ) {
        val invite =
            OptimisticGroupRosterMutation.Invite(
                memberRefs = invitees.map { (id, _) -> id },
                memberLabels =
                    invitees.associate { (id, npub) -> id to SubmittedMemberLabel(names[id] ?: npub, npub) },
            )
        val owner = checkNotNull(controller.currentRosterChangeOwner())
        controller.appState.groupRosterChanges.submit(owner, invite) { _, _ ->
            release.await()
            GroupRosterChangeResult(listOf(false))
        }
    }

    /** The pending row for the person with [npub] on group management. */
    private fun pendingRow(npub: String): SemanticsNodeInteraction = composeRule.onNode(pendingMatcher(npub))

    /** Matches the row for the person with [npub] inside its tagged pending item. */
    private fun pendingMatcher(npub: String): SemanticsMatcher {
        val inPendingItem = hasAnyAncestor(hasTestTag(GROUP_MANAGEMENT_PENDING_TAG))
        val name = namesByNpub[npub]
        val rowText =
            if (name != null) {
                hasText(name) and hasText(context.getString(R.string.invite_pending_plain))
            } else {
                hasText(pendingFallbackText(npub))
            }
        return rowText and inPendingItem
    }

    /** The nameless pending line Members shows for [npub]. */
    private fun pendingFallbackText(npub: String): String {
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
    private fun appState(profileReader: (String) -> UserProfileMetadataFfi? = { null }): WhiteNoiseAppState {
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
                profileReader = profileReader,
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
        const val CROWD_SIZE = 100

        /** Rows that fit the 780 dp test screen, with room for the few a lazy list prepares ahead. */
        const val MAX_ROWS_NEAR_SCREEN = 20
        val names = mapOf(ADA to "Ada Lovelace", BEN to "Ben Okri")
        val namesByNpub = mapOf(ADA_NPUB to "Ada Lovelace", BEN_NPUB to "Ben Okri")

        /** One invitation for two people, listed newest first: Ada, then Ben. */
        val adaAndBen = listOf(BEN to BEN_NPUB, ADA to ADA_NPUB)
        val managementScreen = hasTestTag(GROUP_MANAGEMENT_SCREEN_TAG)
        val politeLiveRegion = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
    }
}
