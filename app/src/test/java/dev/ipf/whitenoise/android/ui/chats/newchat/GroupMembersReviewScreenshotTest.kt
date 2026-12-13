package dev.ipf.whitenoise.android.ui.chats.newchat

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.advanceLocalDeleteTestRuntime
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.featureUserProfile
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.setFeatureShotContent
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.testAccount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-w360dp-h780dp-mdpi")
// Shared Compose fixture covers this dialog across visual variants and terminal ownership boundaries.
@Suppress("LargeClass")
class GroupMembersReviewScreenshotTest : ShotsComposeV2Test() {
    @Test fun cancelWaitsForExit() = checkTerminalExit(cancel = true)

    @Test fun confirmWaitsForExit() = checkTerminalExit()

    @Test fun busyAtCompletionRejectsAndRetiresReview() = checkTerminalExit(changeBusy = true)

    @Test fun adminChangeAtCompletionPreservesEditedReview() = checkTerminalExit(changeAdmins = true)

    @Test fun replacementSelectionRetiresOldReviewAndCancelsCompletion() = checkTerminalExit(replaceSelection = true)

    // Keep the action, mid-exit mutation, and final exactly-once assertions in chronological order.
    @Suppress("LongMethod")
    private fun checkTerminalExit(
        cancel: Boolean = false,
        changeBusy: Boolean = false,
        changeAdmins: Boolean = false,
        replaceSelection: Boolean = false,
    ) {
        val state = ownerState()
        val busy = mutableStateOf(false)
        val admins = mutableStateOf(emptySet<String>())
        val member = mutableStateOf(REVIEW_FIRST_MEMBER_HEX)
        val open = mutableStateOf(true)
        var confirmed = 0
        var dismissed = 0
        composeRule.mainClock.autoAdvance = false
        composeRule.setFeatureShotContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                if (open.value) {
                    GroupMembersReviewDialog(
                        appState = state,
                        groups = listOf(GARDEN_GROUP),
                        members = listOf(RecipientSearch.Candidate(member.value, "Alice", "")),
                        busy = busy.value,
                        initialAdminIds = admins.value,
                        onConfirm = {
                            confirmed++
                            open.value = false
                        },
                        onDismiss = {
                            dismissed++
                            open.value = false
                        },
                        confirmLabel = "Add member",
                    )
                }
            }
        }
        composeRule.mainClock.advanceTimeBy(400)
        if (cancel) {
            composeRule.onNodeWithText("Cancel").performClick()
        } else {
            composeRule.onNodeWithTag(SELECTED_MEMBERS_CONFIRM_TAG).performClick()
        }
        composeRule.mainClock.advanceTimeBy(80)
        composeRule.runOnIdle {
            assertEquals(0, confirmed)
            assertEquals(0, dismissed)
            assertTrue(open.value)
            if (changeBusy) busy.value = true
            if (changeAdmins) admins.value = setOf(REVIEW_FIRST_MEMBER_HEX)
            if (replaceSelection) member.value = REVIEW_SECOND_MEMBER_HEX
            Snapshot.sendApplyNotifications()
        }
        val expectsDismissal = cancel || changeBusy || replaceSelection
        val expectedDismissals = if (expectsDismissal) 1 else 0
        val expectedConfirmations = if (expectsDismissal) 0 else 1
        repeat(2) {
            composeRule.mainClock.advanceTimeBy(800)
            composeRule.runOnIdle {
                assertEquals(expectedConfirmations, confirmed)
                assertEquals(expectedDismissals, dismissed)
                assertEquals(false, open.value)
            }
        }
    }

    /** Captures the destination and public member identity in the light theme. */
    @Test fun destinationAndPublicIdentityLight() = capture("light")

    /** Captures the destination and public member identity in the dark theme. */
    @Test fun destinationAndPublicIdentityDark() = capture("dark", dark = true)

    /** Captures the destination and public member identity on the AMOLED surface. */
    @Test fun destinationAndPublicIdentityAmoled() = capture("amoled", dark = true, amoled = true)

    /** Captures the review pair with large text and RTL layout. */
    @Test fun destinationAndPublicIdentityLargeRtl() = capture("large_rtl", rtl = true)

    /** Keeps confirmation and dismissal inert while an invitation is in progress. */
    @Test fun busyConfirmationCannotSubmitOrDismiss() {
        var submits = 0
        var dismisses = 0
        setReviewDialog(
            members = listOf(RecipientSearch.Candidate(REVIEW_SECOND_MEMBER_HEX, "Alice", REVIEW_SECOND_MEMBER_NPUB)),
            groups = listOf(MemberReviewGroup("group", "Garden club")),
            busy = true,
            onDismiss = { dismisses += 1 },
            onConfirm = { submits += 1 },
        )
        composeRule.onNodeWithTag(SELECTED_MEMBERS_CONFIRM_TAG).assertIsNotEnabled().performClick()
        composeRule.onNodeWithText("Cancel").assertIsNotEnabled().performClick()
        assertEquals(0, submits)
        assertEquals(0, dismisses)
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/group_member_review_busy.png")
    }

    /** A callback retained by the old dialog cannot submit after the same account gets a new runtime. */
    @Test fun retainedReviewCallbackRejectsRuntimeReplacement() {
        val state = ownerState()
        var submitted = 0
        setReviewDialog(
            state = state,
            members = listOf(RecipientSearch.Candidate("b".repeat(64), "Alice", "")),
            onConfirm = { submitted++ },
            confirmLabel = "Add members",
        )
        val retained = confirmClickAction()
        composeRule.runOnIdle {
            state.advanceLocalDeleteTestRuntime()
            retained()
        }
        assertEquals(0, submitted)
    }

    /** Even a retained semantics callback can claim its review only once. */
    @Test fun retainedCallbackCannotRepeatCompletedSubmission() = retainedCallbackIsInvalidated(submitFirst = true)

    /** Dismissal and an identical reopening never revive the old presentation. */
    @Test fun retainedCallbackCannotSubmitIdenticallyReopenedReview() {
        retainedCallbackIsInvalidated(submitFirst = false)
    }

    private fun retainedCallbackIsInvalidated(submitFirst: Boolean) {
        val state = emptyAppState()
        val visible = mutableStateOf(true)
        var submitted = 0
        composeRule.setFeatureShotContent {
            if (visible.value) {
                GroupMembersReviewDialog(
                    appState = state,
                    groups = listOf(GARDEN_GROUP),
                    members = listOf(RecipientSearch.Candidate("b".repeat(64), "Alice", "")),
                    busy = false,
                    onDismiss = { visible.value = false },
                    onConfirm = { submitted++ },
                    confirmLabel = "Add members",
                )
            }
        }
        val retained = confirmClickAction()
        if (submitFirst) {
            composeRule.runOnIdle {
                retained()
                retained()
            }
            completeTerminalExit()
            assertEquals(1, submitted)
        } else {
            composeRule.onNodeWithText("Cancel").performClick()
            composeRule.waitForIdle()
            composeRule.runOnIdle { visible.value = true }
            composeRule.waitForIdle()
            composeRule.runOnIdle { invokeDetachedReviewClick(retained) }
            assertEquals(0, submitted)
            composeRule.onNodeWithTag(SELECTED_MEMBERS_CONFIRM_TAG).performClick()
            completeTerminalExit()
            assertEquals(1, submitted)
        }
    }

    /** An unavailable formatter never leaks raw keys or operational group identifiers; the actor stays an avatar. */
    @Test fun unavailableFormatterHidesRawKeysAndShowsActorAvatar() {
        val actor = "a".repeat(64)
        val member = "b".repeat(64)
        setReviewDialog(
            state = emptyAppState(accounts = listOf(testAccount("Owner", actor)), activeAccountRef = "Owner"),
            members = listOf(RecipientSearch.Candidate(member, "", "")),
            darkTheme = true,
        )
        composeRule.onNodeWithTag("group.action.acting_account").assertIsDisplayed()
        listOf(actor, member, "Public key", "Group ID").forEach {
            composeRule.onAllNodesWithText(it, substring = true).assertCountEquals(0)
        }
        composeRule.onAllNodesWithText("1 group").assertCountEquals(0)
        composeRule.onNodeWithTag(SELECTED_MEMBERS_CONFIRM_TAG).assertIsDisplayed()
        composeRule
            .onNode(isDialog())
            .captureRoboImage("src/test/snapshots/group_action_missing_public_metadata_dark.png")
    }

    /** An opaque runtime reference never becomes a public key; its local account label stays explicit. */
    @Test fun opaqueActorReferenceUsesExplicitLocalLabel() {
        val state =
            emptyAppState(
                accounts = listOf(testAccount("Owner", "private-runtime-reference")),
                activeAccountRef = "Owner",
            )
        composeRule.setFeatureShotContent { GroupActingAccountIdentity(state, "Owner") }
        composeRule.onNodeWithText("Local account label: Owner").assertIsDisplayed()
        composeRule.onAllNodesWithText("private-runtime-reference").assertCountEquals(0)
        composeRule.onAllNodesWithText("Public key (hex)").assertCountEquals(0)
    }

    /** Revoking admin rights explicitly keeps membership and identifies the account performing it. */
    @Test fun revokeReviewExplainsMembershipAndActorDark() {
        setReviewDialog(
            members = listOf(publicCandidate("b".repeat(64), "Private Alice", "", "Public Alice")),
            darkTheme = true,
            confirmLabel = "Remove admin",
            title = "Remove admin",
            description = "This removes admin rights. The person stays a member.",
            invitation = false,
        )
        composeRule.onNodeWithTag("group.action.acting_account").assertExists()
        composeRule.onNodeWithText("This removes admin rights. The person stays a member.").assertIsDisplayed()
        composeRule.onNodeWithText("Public Alice").performScrollTo().assertIsDisplayed()
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/group_action_revoke_review_dark.png")
    }

    /** Same-named destinations remain separate rows while their operational IDs stay hidden. */
    @Test fun duplicateGroupNamesKeepSeparateRowsWithoutIdentifiers() {
        setReviewDialog(
            state = emptyAppState().withGroupReviewActorNpub(),
            groups =
                listOf(
                    MemberReviewGroup("garden-one", "Garden club"),
                    MemberReviewGroup("garden-two", "Garden club"),
                ),
            members = listOf(RecipientSearch.Candidate("b".repeat(64), "Alice", "")),
        )
        composeRule.onAllNodesWithText("Garden club").assertCountEquals(2)
        composeRule.onNodeWithContentDescription("Group ID, garden-one").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Group ID, garden-two").assertDoesNotExist()
        composeRule.onNodeWithTag(SELECTED_MEMBERS_CONFIRM_TAG).assertIsDisplayed()
    }

    /** Duplicate public names remain distinguishable and copy the complete canonical npub. */
    @Test fun sameNamedPeopleKeepSeparateCopyableNpubs() {
        setReviewDialog(
            state = emptyAppState().withGroupReviewActorNpub(),
            members =
                listOf(
                    publicCandidate(REVIEW_FIRST_MEMBER_HEX, "Alex", REVIEW_FIRST_MEMBER_NPUB),
                    publicCandidate(REVIEW_SECOND_MEMBER_HEX, "Alex", REVIEW_SECOND_MEMBER_NPUB),
                ),
            confirmLabel = "Add members",
        )
        composeRule.onAllNodesWithText("Alex").assertCountEquals(2)
        val clipboard =
            ApplicationProvider
                .getApplicationContext<Context>()
                .getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        listOf(REVIEW_FIRST_MEMBER_NPUB, REVIEW_SECOND_MEMBER_NPUB).forEach { npub ->
            val memberCopy = composeRule.onNodeWithContentDescription("Alex, Member, $npub")
            memberCopy.performScrollTo()
            val memberBounds = memberCopy.fetchSemanticsNode().boundsInRoot
            assertTrue(memberBounds.height >= 48f && memberBounds.width >= 48f)
            memberCopy.performClick()
            composeRule.onNodeWithText(npub.chunked(5).joinToString(" "), useUnmergedTree = true).assertDoesNotExist()
            // The dialog has no room for the whole key, so copying leaves the row at its height.
            assertEquals(memberBounds.height, memberCopy.fetchSemanticsNode().boundsInRoot.height, 0.5f)
            assertEquals(
                npub,
                clipboard.primaryClip!!
                    .getItemAt(0)
                    .text
                    .toString(),
            )
        }
    }

    /** Keeps review actions and the final member reachable when the list overflows. */
    @Test fun overflowingReviewKeepsActionsAndLastMemberReachable() {
        val members =
            (1..8).map {
                publicCandidate(
                    it.toString(16).padStart(64, '0'),
                    "Private member $it",
                    "npub1member$it",
                    "Member $it",
                )
            }
        var submits = 0
        setReviewDialog(
            members = members,
            fontScale = 2f,
            onConfirm = { submits += 1 },
            confirmLabel = "Add members",
        )
        composeRule.onNodeWithTag(SELECTED_MEMBERS_CONFIRM_TAG).assertIsDisplayed()
        composeRule.onNodeWithText("Member 8").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Cancel").assertIsDisplayed()
        composeRule
            .onNodeWithTag(DIALOG_TAG)
            .captureRoboImage("src/test/snapshots/group_member_review_overflow.png")
        composeRule.onNodeWithTag(SELECTED_MEMBERS_CONFIRM_TAG).performClick()
        completeTerminalExit()
        assertEquals(1, submits)
    }

    /** A dozen destinations scroll in the body, so huge text never pushes the actions off screen. */
    @Test fun manyDestinationsKeepActionsAndLastGroupReachable() {
        setReviewDialog(
            groups = (1..30).map { MemberReviewGroup("group-$it", "Group $it") },
            members = listOf(publicCandidate("b".repeat(64), "Private member", "npub1member", "Member")),
            fontScale = 2f,
        )
        composeRule.onNodeWithTag(SELECTED_MEMBERS_CONFIRM_TAG).assertIsDisplayed()
        composeRule.onNodeWithText("Cancel").assertIsDisplayed()
        composeRule.onNodeWithText("Group 30").assertIsNotDisplayed()
        composeRule.onNodeWithText("Group 30").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag(SELECTED_MEMBERS_CONFIRM_TAG).assertIsDisplayed()
        composeRule
            .onNodeWithTag(DIALOG_TAG)
            .captureRoboImage("src/test/snapshots/group_member_review_many_groups.png")
    }

    /** Retains selection on cancellation and closes review when its destination changes. */
    @Test fun cancellingPreservesSelectionAndChangingGroupClosesReview() {
        val state = ownerState()
        val selected = mutableStateListOf(publicCandidate(REVIEW_FIRST_MEMBER_HEX, "Alice", REVIEW_FIRST_MEMBER_NPUB))
        val admins = mutableStateListOf<String>()
        val group = mutableStateOf(GARDEN_GROUP)
        var submits = 0
        composeRule.setFeatureShotContent {
            ContactPickerScreen(
                appState = state,
                title = "Choose people",
                selected = selected,
                onBack = {},
                onConfirm = { submits += 1 },
                confirmLabel = "Add member",
                reviewGroup = group.value,
                initialAdminIds = admins.toSet(),
                onInitialAdminChange = { person, admin ->
                    if (admin) admins.add(person.accountIdHex) else admins.remove(person.accountIdHex)
                },
            )
        }
        composeRule.onNodeWithTag(CONTACT_PICKER_CONFIRM_TAG).performClick()
        composeRule.onNodeWithContentDescription("Admin, Alice").performClick()
        composeRule.onNodeWithText("Cancel").performClick()
        composeRule.onNodeWithTag(DIALOG_TAG).assertDoesNotExist()
        assertEquals(1, selected.size)
        assertEquals(listOf(REVIEW_FIRST_MEMBER_HEX), admins.toList())
        assertEquals(0, submits)
        composeRule.onNodeWithTag(CONTACT_PICKER_CONFIRM_TAG).performClick()
        composeRule.onNodeWithContentDescription("Admin, Alice").assertIsOn()
        composeRule.runOnIdle { group.value = MemberReviewGroup("orchard", "Orchard club") }
        composeRule.onNodeWithTag(DIALOG_TAG).assertDoesNotExist()
        assertEquals(0, submits)
    }

    /** Changing one member's role never transfers that privilege to another person after removal. */
    @Test fun removingMemberDoesNotMoveTheirAdminRoleToAnotherPerson() {
        val state = ownerState()
        val selected =
            mutableStateListOf(
                publicCandidate("b".repeat(64), "Alice", "npub1Alice"),
                publicCandidate("c".repeat(64), "Bob", "npub1Bob"),
            )
        val admins = mutableStateListOf<String>()
        composeRule.setFeatureShotContent {
            GroupMembersReviewDialog(
                appState = state,
                groups = listOf(GARDEN_GROUP),
                members = selected,
                busy = false,
                onDismiss = {},
                onConfirm = {},
                confirmLabel = "Add members",
                initialAdminIds = admins.toSet(),
                onInitialAdminChange = { person, admin ->
                    if (admin) admins.add(person.accountIdHex) else admins.remove(person.accountIdHex)
                },
            )
        }
        composeRule.onNodeWithContentDescription("Admin, Alice").performClick()
        composeRule.runOnIdle { assertEquals(listOf("b".repeat(64)), admins.toList()) }
        composeRule.runOnIdle { selected.removeAt(0) }
        composeRule.onNodeWithContentDescription("Admin, Bob").assertIsOff()
        composeRule.onNodeWithContentDescription("Admin, Bob").assertIsDisplayed()
    }

    /** Unrelated work can disable confirmation without trapping the user or showing false progress. */
    @Test fun unrelatedWorkStillAllowsCancellingRoleReview() {
        var dismisses = 0
        setReviewDialog(
            members = listOf(RecipientSearch.Candidate(UNNAMED_MEMBER_HEX, "", UNNAMED_MEMBER_NPUB)),
            busy = true,
            dismissEnabled = true,
            showProgress = false,
            invitation = false,
            description = null,
            title = "Make admin",
            confirmLabel = "Make admin",
            onDismiss = { dismisses += 1 },
        )
        composeRule.onNode(hasTestTag(SELECTED_MEMBERS_CONFIRM_TAG) and hasText("Make admin")).assertIsNotEnabled()
        composeRule.onNodeWithText("Cancel").performClick()
        completeTerminalExit()
        assertEquals(1, dismisses)
    }

    /** An unresolved public name shows exactly one shortened npub, below its destinations. */
    @Test fun unnamedMemberHasOneAbbreviatedIdentity() {
        setReviewDialog(
            groups = listOf(GARDEN_GROUP, MemberReviewGroup("orchard", "Orchard club")),
            members = listOf(RecipientSearch.Candidate(UNNAMED_MEMBER_HEX, UNNAMED_MEMBER_NPUB, UNNAMED_MEMBER_NPUB)),
        )
        composeRule.onAllNodesWithText(UNNAMED_MEMBER_NPUB).assertCountEquals(0)
        val short = IdentityFormatter.short(UNNAMED_MEMBER_NPUB, prefix = 10, suffix = 8)
        composeRule.onAllNodesWithText(short).assertCountEquals(1)
        val person = composeRule.onNodeWithTag("group.members.review.member").fetchSemanticsNode().boundsInRoot
        val group = composeRule.onNodeWithTag("group.members.review.destination").fetchSemanticsNode().boundsInRoot
        assertTrue(group.bottom <= person.top)
        composeRule
            .onNodeWithTag(DIALOG_TAG)
            .captureRoboImage("src/test/snapshots/group_member_review_unnamed.png")
    }

    /** Separates each member's own role control at large font sizes. */
    @Test
    @Config(qualifiers = "en-w360dp-h1280dp-mdpi")
    fun multipleMembersLarge() = captureMultipleMembers(false)

    /** Mirrors the member rows without losing per-member control grouping. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h1280dp-mdpi")
    fun multipleMembersLargeRtl() = captureMultipleMembers(true)

    private fun captureMultipleMembers(rtl: Boolean) {
        val members =
            listOf(
                publicCandidate(REVIEW_FIRST_MEMBER_HEX, "Alice", REVIEW_FIRST_MEMBER_NPUB),
                publicCandidate(REVIEW_SECOND_MEMBER_HEX, "Bob", REVIEW_SECOND_MEMBER_NPUB),
            )
        setReviewDialog(
            members = members,
            fontScale = 1.5f,
            rtl = rtl,
            confirmLabel = "Add members",
            initialAdminIds = setOf(members.first().accountIdHex),
            onInitialAdminChange = { _, _ -> },
        )
        composeRule.onAllNodesWithText("Add members").assertCountEquals(2)
        composeRule.onNodeWithContentDescription("Admin, Alice").assertIsOn()
        composeRule.onNodeWithContentDescription("Admin, Bob").performScrollTo().assertIsOff()
        val suffix = if (rtl) "rtl" else "ltr"
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/group_member_review_multiple_$suffix.png")
    }

    /** Commit the accepted action and drain its exit before checking business callbacks. */
    private fun completeTerminalExit() {
        composeRule.runOnUiThread { Snapshot.sendApplyNotifications() }
        composeRule.mainClock.advanceTimeBy(400)
        composeRule.waitForIdle()
    }

    private fun capture(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
    ) {
        var submits = 0
        composeRule.showGroupMembersReview(dark, amoled, rtl) { submits += 1 }
        composeRule.assertGroupMembersReview(rtl)
        composeRule
            .onNodeWithTag(DIALOG_TAG)
            .captureRoboImage("src/test/snapshots/group_member_review_$name.png")
        composeRule.onNodeWithTag(SELECTED_MEMBERS_CONFIRM_TAG).assertIsDisplayed().performClick()
        completeTerminalExit()
        assertEquals(1, submits)
    }

    private fun confirmClickAction() =
        composeRule
            .onNodeWithTag(SELECTED_MEMBERS_CONFIRM_TAG)
            .fetchSemanticsNode()
            .config[SemanticsActions.OnClick]
            .action!!

    private fun ownerState() =
        emptyAppState(accounts = listOf(testAccount("Owner", "a".repeat(64))), activeAccountRef = "Owner")
            .withGroupReviewActorNpub()

    private fun publicCandidate(
        hex: String,
        name: String,
        npub: String,
        publicName: String = name,
    ) = RecipientSearch.Candidate(
        hex,
        name,
        npub,
        searchProfile = featureUserProfile(displayName = null, name = publicName),
    )

    /**
     * Shows the review dialog. [title], [dismissEnabled] and [showProgress] are forwarded only when set, so callers
     * that omit them exercise the production defaults; the last two must be overridden together.
     */
    @Suppress("LongParameterList", "LongMethod")
    private fun setReviewDialog(
        members: List<RecipientSearch.Candidate>,
        state: WhiteNoiseAppState = ownerState(),
        groups: List<MemberReviewGroup> = listOf(GARDEN_GROUP),
        busy: Boolean = false,
        darkTheme: Boolean = false,
        fontScale: Float = 1f,
        rtl: Boolean? = null,
        confirmLabel: String = "Add member",
        title: String? = null,
        description: String? = null,
        invitation: Boolean = true,
        dismissEnabled: Boolean? = null,
        showProgress: Boolean? = null,
        initialAdminIds: Set<String> = emptySet(),
        onInitialAdminChange: ((RecipientSearch.Candidate, Boolean) -> Unit)? = null,
        onDismiss: () -> Unit = {},
        onConfirm: () -> Unit = {},
    ) {
        require((dismissEnabled == null) == (showProgress == null)) {
            "override dismissEnabled and showProgress together"
        }
        composeRule.setFeatureShotContent(darkTheme = darkTheme, fontScale = fontScale, rtl = rtl) {
            when {
                title == null && dismissEnabled == null ->
                    GroupMembersReviewDialog(
                        appState = state,
                        groups = groups,
                        members = members,
                        busy = busy,
                        onDismiss = onDismiss,
                        onConfirm = onConfirm,
                        confirmLabel = confirmLabel,
                        description = description,
                        invitation = invitation,
                        initialAdminIds = initialAdminIds,
                        onInitialAdminChange = onInitialAdminChange,
                    )
                title != null && dismissEnabled == null ->
                    GroupMembersReviewDialog(
                        appState = state,
                        groups = groups,
                        members = members,
                        busy = busy,
                        onDismiss = onDismiss,
                        onConfirm = onConfirm,
                        confirmLabel = confirmLabel,
                        title = title,
                        description = description,
                        invitation = invitation,
                        initialAdminIds = initialAdminIds,
                        onInitialAdminChange = onInitialAdminChange,
                    )
                title == null ->
                    GroupMembersReviewDialog(
                        appState = state,
                        groups = groups,
                        members = members,
                        busy = busy,
                        onDismiss = onDismiss,
                        onConfirm = onConfirm,
                        confirmLabel = confirmLabel,
                        description = description,
                        invitation = invitation,
                        dismissEnabled = requireNotNull(dismissEnabled),
                        showProgress = requireNotNull(showProgress),
                        initialAdminIds = initialAdminIds,
                        onInitialAdminChange = onInitialAdminChange,
                    )
                else ->
                    GroupMembersReviewDialog(
                        appState = state,
                        groups = groups,
                        members = members,
                        busy = busy,
                        onDismiss = onDismiss,
                        onConfirm = onConfirm,
                        confirmLabel = confirmLabel,
                        title = title,
                        description = description,
                        invitation = invitation,
                        dismissEnabled = requireNotNull(dismissEnabled),
                        showProgress = requireNotNull(showProgress),
                        initialAdminIds = initialAdminIds,
                        onInitialAdminChange = onInitialAdminChange,
                    )
            }
        }
    }

    private companion object {
        const val DIALOG_TAG = "group.members.review.dialog"
        val GARDEN_GROUP = MemberReviewGroup("garden", "Garden club")
        const val UNNAMED_MEMBER_HEX = "202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f"
        const val UNNAMED_MEMBER_NPUB = "npub1yqsjygeyy5nzw2pf9g4jctfw9ucrzv3nxs6nvdec8yark0pa8clst3m4tg"
    }
}

/** A disposed UI node rejects the saved semantics action before invoking application code. */
private fun invokeDetachedReviewClick(action: () -> Boolean) {
    try {
        action()
    } catch (failure: IllegalStateException) {
        if (failure.message != "Cannot read CompositionLocal because the Modifier node is not currently attached.") {
            throw failure
        }
    }
}
