package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ExpiredInviteRecord
import dev.ipf.whitenoise.android.state.ExpiredInviteRow
import dev.ipf.whitenoise.android.state.ExpiredInviteRowKind
import dev.ipf.whitenoise.android.state.GroupInviteNotice
import dev.ipf.whitenoise.android.state.GroupInviteNotices
import dev.ipf.whitenoise.android.state.PendingWelcomeRecord
import dev.ipf.whitenoise.android.state.ProfilePresentation
import dev.ipf.whitenoise.android.state.memberInviteNotice
import dev.ipf.whitenoise.android.ui.chats.newchat.PersonRow
import dev.ipf.whitenoise.android.ui.group.ExpiredInviteRowContent
import dev.ipf.whitenoise.android.ui.group.GroupExpiredInvitesNotice
import dev.ipf.whitenoise.android.ui.group.GroupMemberRosterRow
import dev.ipf.whitenoise.android.ui.group.MemberExpiredInviteDismissAction
import dev.ipf.whitenoise.android.ui.group.detailsController
import dev.ipf.whitenoise.android.ui.group.detailsGroup
import dev.ipf.whitenoise.android.ui.group.detailsMember
import dev.ipf.whitenoise.android.ui.group.inviteNoticeStatusLine
import dev.ipf.whitenoise.android.ui.group.memberRoleLabel
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * Covers Group details' expired-invitations notice and Members' pending-Welcome and expired-invitation rows across
 * themes, RTL at 200% font scale, German, and interactive Dismiss/a11y behavior.
 */
@Config(qualifiers = "en-w360dp-h900dp-mdpi")
class GroupInviteNoticesScreenshotTest : ShotsComposeTest() {
    private val app = ApplicationProvider.getApplicationContext<Context>()

    /** Captures overview notice, pending Welcome rows, expired member row, and below-roster expired rows in light. */
    @Test fun inviteNoticesLight() = capture("group_invite_notices_light")

    /** Captures the same notice set on an AMOLED dark surface. */
    @Test fun inviteNoticesAmoled() = capture("group_invite_notices_amoled", amoled = true)

    /** Captures the notice set at 200% font scale in RTL on a taller viewport so every wrapping line fits. */
    @Test
    @Config(qualifiers = "en-w360dp-h1800dp-mdpi")
    fun inviteNoticesLargeRtl() = capture("group_invite_notices_large_rtl", largeRtl = true)

    /** Captures the notice set in German to verify wrapping on longer localized strings. */
    @Test
    @Config(qualifiers = "de-w360dp-h900dp-mdpi")
    fun inviteNoticesGerman() = capture("group_invite_notices_de")

    /** Tapping Dismiss invokes the callback once, names the member for TalkBack, and disables while in flight. */
    @Test fun memberDismissActionDisablesWhileInFlightAndAnnouncesMemberName() {
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val notices =
            GroupInviteNotices(
                accountRef = ACCOUNT,
                groupIdHex = GROUP,
                readPending = { emptyList() },
                readExpired = {
                    listOf(ExpiredInviteRecord("c-linus", GROUP, LINUS, ownDevice = false, availableUntil = 100L))
                },
                dismissCustody = {
                    calls++
                    gate.await()
                },
                owns = { true },
            )
        runBlocking { notices.refreshExpired() }
        val clicked = mutableListOf<String>()
        composeRule.setContent {
            WhiteNoiseTheme {
                MemberExpiredInviteDismissAction(
                    memberIdHex = LINUS,
                    memberTitle = "Linus Torvalds",
                    notices = notices,
                    onDismissExpired = { clicked += it },
                )
            }
        }
        val expectedDesc = app.getString(R.string.group_invite_dismiss_expired_description, "Linus Torvalds")
        composeRule.onNodeWithContentDescription(expectedDesc).assertIsDisplayed()
        composeRule.onNodeWithTag("group-member-dismiss-expired.$LINUS").assertIsEnabled().performClick()
        assertEquals(listOf(LINUS), clicked)

        // Start an in-flight dismissal and verify the button stays visible but disabled until MDK responds.
        runBlocking {
            val job = launch(start = CoroutineStart.UNDISPATCHED) { notices.dismiss(LINUS) }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("group-member-dismiss-expired.$LINUS").assertIsDisplayed().assertIsNotEnabled()
            assertEquals(1, calls)
            gate.complete(Unit)
            job.join()
        }
    }

    /** Own-device below-roster rows use the dedicated own-device Dismiss accessibility description. */
    @Test fun ownDeviceRowUsesDedicatedDismissDescription() {
        var dismissed = 0
        composeRule.setContent {
            WhiteNoiseTheme {
                ExpiredInviteRowContent(
                    row = ExpiredInviteRow(SELF, SELF, ExpiredInviteRowKind.OWN_DEVICE),
                    title = stringResource(R.string.you),
                    avatarUrl = null,
                    dismissing = false,
                    onDismiss = { dismissed++ },
                )
            }
        }
        val desc = app.getString(R.string.group_invite_dismiss_expired_own_device_description)
        composeRule
            .onNodeWithContentDescription(desc)
            .assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        assertEquals(1, dismissed)
    }

    /**
     * Exercises the production [GroupMemberRosterRow] with an expired invitation: Dismiss sits side-by-side outside the
     * row click target with a >= 48dp touch target, and each click fires only its own callback.
     */
    @Test fun productionMemberRosterRowAndTrailingDismissHaveSeparateNonNestedClickTargets() {
        val fixture = detailsController(detailsGroup(), verifiedRoster = true)
        val linusNpub = "npub1linus0000000000000000000000000000000000000000000000000000"
        fixture.appState.profiles.apply {
            npubs.put(LINUS, linusNpub)
            seedPresentationForTest(LINUS, ProfilePresentation("Linus Torvalds", null))
        }
        val notices = fixtureNotices()
        val dismissed = mutableListOf<String>()
        composeRule.setContent {
            WhiteNoiseTheme {
                GroupMemberRosterRow(
                    appState = fixture.appState,
                    controller = fixture.controller,
                    member = detailsMember(LINUS),
                    index = 0,
                    count = 1,
                    isSelfRow = false,
                    mutationPending = false,
                    nativeGroup = Any(),
                    suppressChrome = { false },
                    inviteNotices = notices,
                    onDismissExpired = { dismissed += it },
                )
            }
        }
        val desc = app.getString(R.string.group_invite_dismiss_expired_description, "Linus Torvalds")
        val dismissNode =
            composeRule
                .onNodeWithContentDescription(desc)
                .assertIsDisplayed()
                .assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp)
        val rowClickNode =
            composeRule.onNode(
                hasClickAction() and
                    hasAnyAncestor(hasTestTag("chat_info.member.$LINUS")) and
                    !hasTestTag("group-member-dismiss-expired.$LINUS"),
                useUnmergedTree = true,
            )
        assertSideBySideNonNested(rowClickNode, dismissNode)
        rowClickNode.performClick()
        composeRule.runOnIdle {
            assertEquals(linusNpub, fixture.appState.pendingProfileNpub)
            assertEquals(emptyList<String>(), dismissed)
            fixture.appState.clearPresentedProfile()
        }
        dismissNode.performClick()
        composeRule.runOnIdle {
            assertNull(fixture.appState.pendingProfileNpub)
            assertEquals(listOf(LINUS), dismissed)
        }
    }

    /** Asserts [dismissNode] sits beside [rowClickNode] in the same vertical band and has no clickable ancestor. */
    private fun assertSideBySideNonNested(
        rowClickNode: SemanticsNodeInteraction,
        dismissNode: SemanticsNodeInteraction,
    ) {
        val rowBounds = rowClickNode.getUnclippedBoundsInRoot()
        val dismissBounds = dismissNode.getUnclippedBoundsInRoot()
        assertTrue("Dismiss must sit beside row click target", dismissBounds.left >= rowBounds.right)
        assertTrue(
            "Dismiss must share row vertical band",
            dismissBounds.top < rowBounds.bottom && dismissBounds.bottom > rowBounds.top,
        )
        var ancestor = dismissNode.fetchSemanticsNode().parent
        while (ancestor != null) {
            assertFalse("Dismiss must not nest in clickable ancestor", SemanticsActions.OnClick in ancestor.config)
            ancestor = ancestor.parent
        }
    }

    /** Group details overview notice renders only when count >= 1 and opens Members when tapped. */
    @Test fun overviewNoticeRendersOnlyForPositiveCountAndOpensMembers() {
        var opened = 0
        composeRule.setContent {
            WhiteNoiseTheme {
                Column {
                    GroupExpiredInvitesNotice(count = 0, onOpen = { opened += 10 })
                    GroupExpiredInvitesNotice(count = 2, onOpen = { opened++ })
                }
            }
        }
        composeRule.onNodeWithTag("chat_info.expired_invites_notice").assertIsDisplayed().performClick()
        assertEquals(1, opened)
    }

    /** Non-admin viewers who cannot remove the invitee see the neutral expired label instead of a remove prompt. */
    @Test fun expiredStatusShowsNeutralLabelWhenViewerCannotRemoveMember() {
        val expired = GroupInviteNotice.Expired(listOf("c-linus"))
        composeRule.setContent {
            WhiteNoiseTheme {
                Column {
                    inviteNoticeStatusLine(expired, ADA, canRemoveMember = true)()
                    inviteNoticeStatusLine(expired, LINUS, canRemoveMember = false)()
                }
            }
        }
        composeRule.onNodeWithText(app.getString(R.string.group_member_invitation_expired)).assertIsDisplayed()
        composeRule
            .onNodeWithText(app.getString(R.string.group_member_invitation_expired_off_roster))
            .assertIsDisplayed()
    }

    /**
     * At 200% font scale in RTL, expired-invitation recipient names wrap without visual truncation beside Dismiss on
     * both roster [GroupMemberRosterRow] and off-roster [ExpiredInviteRowContent].
     */
    @Test
    @Config(qualifiers = "en-w360dp-h1800dp-mdpi")
    fun expiredInviteRecipientNamesWrapWithoutTruncationAtLargeRtl() {
        val fixture = detailsController(detailsGroup(), verifiedRoster = true)
        val linusNpub = "npub1linus0000000000000000000000000000000000000000000000000000"
        fixture.appState.profiles.apply {
            npubs.put(LINUS, linusNpub)
            seedPresentationForTest(LINUS, ProfilePresentation("Linus Torvalds", null))
        }
        val notices = fixtureNotices()
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true, fontScale = 2f, rtl = true) {
                Surface(modifier = Modifier.width(360.dp)) {
                    Column {
                        GroupMemberRosterRow(
                            appState = fixture.appState,
                            controller = fixture.controller,
                            member = detailsMember(LINUS),
                            index = 0,
                            count = 1,
                            isSelfRow = false,
                            mutationPending = false,
                            nativeGroup = Any(),
                            suppressChrome = { false },
                            inviteNotices = notices,
                        )
                        ExpiredInviteRowContent(
                            row = ExpiredInviteRow(MARGARET, MARGARET, ExpiredInviteRowKind.OFF_ROSTER),
                            title = "Margaret Hamilton",
                            avatarUrl = null,
                            dismissing = false,
                            onDismiss = {},
                        )
                    }
                }
            }
        }
        listOf("Linus Torvalds", "Margaret Hamilton").forEach { name ->
            val layouts = mutableListOf<TextLayoutResult>()
            composeRule
                .onNodeWithText(name, useUnmergedTree = true)
                .fetchSemanticsNode()
                .config[SemanticsActions.GetTextLayoutResult]
                .action
                ?.invoke(layouts)
            assertFalse("$name must wrap without overflow at 200% RTL", layouts.single().hasVisualOverflow)
        }
    }

    /** Banner and status labels use TextDirection.Content so English fallback renders cleanly in RTL layouts. */
    @Test fun expiredNoticeAndStatusUseContentTextDirectionInRtl() {
        val expired = GroupInviteNotice.Expired(listOf("c-linus"))
        composeRule.setContent {
            ShotsTheme(rtl = true) {
                Column {
                    GroupExpiredInvitesNotice(count = 3, onOpen = {})
                    inviteNoticeStatusLine(expired, LINUS, canRemoveMember = true)()
                }
            }
        }
        val noticeLayouts = mutableListOf<TextLayoutResult>()
        val statusLayouts = mutableListOf<TextLayoutResult>()
        composeRule
            .onNodeWithTag("chat_info.expired_invites_notice")
            .fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult]
            .action
            ?.invoke(noticeLayouts)
        composeRule
            .onNodeWithTag("group-member-invite-notice.$LINUS")
            .fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult]
            .action
            ?.invoke(statusLayouts)
        val noticeStyle = noticeLayouts.single().layoutInput.style
        val statusStyle = statusLayouts.single().layoutInput.style
        assertEquals(TextDirection.Content, noticeStyle.textDirection)
        assertEquals(TextDirection.Content, statusStyle.textDirection)
    }

    /** Renders the overview notice and all Members pending-Welcome and expired-invitation row variants. */
    private fun capture(
        name: String,
        amoled: Boolean = false,
        largeRtl: Boolean = false,
    ) {
        val notices = fixtureNotices()
        composeRule.setContent {
            ShotsTheme(
                darkTheme = amoled,
                amoled = amoled,
                fontScale = if (largeRtl) 2f else 1f,
                rtl = largeRtl,
            ) {
                Surface(modifier = Modifier.width(360.dp).testTag(TAG)) {
                    InviteNoticesFixtureColumn(notices)
                }
            }
        }

        composeRule.onNodeWithTag("chat_info.expired_invites_notice").assertExists()
        composeRule.onNodeWithTag("group-member-invite-notice.$ADA", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithTag("group-member-invite-notice.$GRACE", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithTag("group-member-invite-notice.$LINUS", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithTag("group-member-dismiss-expired.$LINUS").assertExists()
        composeRule.onNodeWithTag("chat_info.expired_invite.$MARGARET").assertExists()
        composeRule.onNodeWithTag("chat_info.expired_invite.$SELF").assertExists()
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$name.png")
    }

    /** Renders the overview notice, roster member rows, and below-roster expired rows for screenshots. */
    @Suppress("FunctionNaming")
    @Composable
    private fun InviteNoticesFixtureColumn(notices: GroupInviteNotices) {
        Column {
            GroupExpiredInvitesNotice(count = 3, onOpen = {})
            ROSTER_ROWS.forEach { (title, memberIdHex, isAdmin) ->
                val notice =
                    memberInviteNotice(
                        deliveries = emptyMap(),
                        notices = notices,
                        memberIdHex = memberIdHex,
                        isSelf = false,
                        mutationPending = false,
                    )
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        PersonRow(
                            segmented = false,
                            title = title,
                            subtitle = memberRoleLabel(isAdmin, updating = false),
                            secondaryContent = notice?.let { inviteNoticeStatusLine(it, memberIdHex) },
                            avatarSeed = memberIdHex,
                            avatarUrl = null,
                            titleMaxLines = if (notice is GroupInviteNotice.Expired) Int.MAX_VALUE else 1,
                        )
                    }
                    if (notice is GroupInviteNotice.Expired) {
                        MemberExpiredInviteDismissAction(
                            memberIdHex,
                            title,
                            notices,
                            onDismissExpired = {},
                            modifier = Modifier.padding(end = Dimens.spaceXs),
                        )
                    }
                }
            }
            BELOW_ROSTER_ROWS.forEach { (row, title) ->
                ExpiredInviteRowContent(
                    row = row,
                    title = title ?: stringResource(R.string.you),
                    avatarUrl = null,
                    dismissing = false,
                    onDismiss = {},
                )
            }
        }
    }

    /** Builds a loaded [GroupInviteNotices] fixture covering delayed, size-refused, and expired rows. */
    private fun fixtureNotices(): GroupInviteNotices {
        val pending =
            listOf(
                PendingWelcomeRecord(GROUP, ADA, sizeRefused = false, recordedAt = 100L),
                PendingWelcomeRecord(GROUP, GRACE, sizeRefused = true, recordedAt = 100L),
            )
        val expired =
            listOf(
                ExpiredInviteRecord("c-linus", GROUP, LINUS, ownDevice = false, availableUntil = 200L),
                ExpiredInviteRecord("c-margaret", GROUP, MARGARET, ownDevice = false, availableUntil = 200L),
                ExpiredInviteRecord("c-self", GROUP, SELF, ownDevice = true, availableUntil = 200L),
            )
        return GroupInviteNotices(
            accountRef = ACCOUNT,
            groupIdHex = GROUP,
            readPending = { pending },
            readExpired = { expired },
            dismissCustody = {},
            owns = { true },
        ).also {
            runBlocking {
                it.refreshPending()
                it.refreshExpired()
            }
        }
    }

    private companion object {
        const val TAG = "group-invite-notices-rows"
        const val ACCOUNT = "account"
        const val GROUP = "0a1b"
        const val ADA = "aa01"
        const val GRACE = "bb02"
        const val LINUS = "cc03"
        const val MARGARET = "dd04"
        const val SELF = "ff06"

        val ROSTER_ROWS =
            listOf(
                Triple("Ada Lovelace", ADA, false),
                Triple("Grace Hopper", GRACE, true),
                Triple("Linus Torvalds", LINUS, false),
            )

        val BELOW_ROSTER_ROWS =
            listOf(
                ExpiredInviteRow(MARGARET, MARGARET, ExpiredInviteRowKind.OFF_ROSTER) to "Margaret Hamilton",
                ExpiredInviteRow(SELF, SELF, ExpiredInviteRowKind.OWN_DEVICE) to null,
            )
    }
}
