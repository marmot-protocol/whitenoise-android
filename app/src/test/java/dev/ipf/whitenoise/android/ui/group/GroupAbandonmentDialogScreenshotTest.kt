package dev.ipf.whitenoise.android.ui.group

import android.app.Application
import android.content.ClipboardManager
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ErrorPresentation
import dev.ipf.whitenoise.android.state.ProfilePresentation
import dev.ipf.whitenoise.android.ui.chats.newchat.GROUP_REVIEW_ACTOR_HEX
import dev.ipf.whitenoise.android.ui.chats.newchat.GROUP_REVIEW_ACTOR_NPUB
import dev.ipf.whitenoise.android.ui.chats.newchat.withGroupReviewActorNpub
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.setFeatureShotContent
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.testAccount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/** #3310 abandonment confirmation: review and failure states across themes, RTL and large text, plus its semantics. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class GroupAbandonmentDialogScreenshotTest : ShotsComposeTest() {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val reviewState by lazy {
        emptyAppState(
            accounts =
                listOf(
                    testAccount(DM.accountRef, GROUP_REVIEW_ACTOR_HEX),
                    testAccount("active", "c".repeat(64)),
                ),
            activeAccountRef = "active",
        ).withGroupReviewActorNpub()
    }

    @Test fun dmReviewLight() = capture("dm_review_light", DM)

    @Test fun dmReviewDark() = capture("dm_review_dark", DM, dark = true)

    /** A group reset review on AMOLED, keeping the group wording of the same forget. */
    @Test fun groupReviewAmoled() = capture("group_review_amoled", GROUP, dark = true, amoled = true)

    @Test fun groupReviewLargeRtl() {
        capture("group_review_large_rtl", GROUP, dark = true, amoled = true, scale = 2f, rtl = true)
    }

    /** A long-named direct chat at 200% text in RTL keeps every line and both actions reachable. */
    @Test fun dmReviewLargeRtl() = capture("dm_review_large_rtl", LONG_DM, scale = 2f, rtl = true)

    /** A failed direct-chat attempt shows its readable error and a retry in the light theme. */
    @Test fun dmFailedLight() = capture("dm_failed_light", DM, status = FAILED)

    @Test fun dmFailedLargeRtl() {
        capture("dm_failed_large_rtl", DM, status = FAILED, dark = true, scale = 2f, rtl = true)
        val detail = composeRule.onNodeWithTag("group.abandon.error.detail", useUnmergedTree = true)
        val initialBottom = detail.getUnclippedBoundsInRoot().bottom
        composeRule.onNodeWithTag("group.abandon.error").performScrollTo()
        val bottom = detail.assertIsDisplayed().getUnclippedBoundsInRoot().bottom
        val copy = composeRule.onNodeWithTag("group.abandon.error.copy").assertIsDisplayed()
        val close = composeRule.onNodeWithTag("group.abandon.cancel").assertIsDisplayed()
        val retry = composeRule.onNodeWithTag("group.abandon.confirm").assertIsDisplayed()
        assertTrue(bottom <= initialBottom)
        val footerTop = copy.getUnclippedBoundsInRoot().top
        assertTrue(bottom < footerTop)
        assertEquals(footerTop, close.getUnclippedBoundsInRoot().top)
        assertEquals(footerTop, retry.getUnclippedBoundsInRoot().top)
    }

    @Test fun groupFailedDark() = capture("group_failed_dark", GROUP, status = FAILED, dark = true)

    /** The leave-blocked escape path offered after a Leave that did not finish. */
    @Test fun leaveBlockedNoticeLight() = captureLeaveBlocked("light", isDm = true)

    /** The group's leave-blocked reset notice in the dark theme. */
    @Test fun leaveBlockedNoticeDark() = captureLeaveBlocked("group_dark", isDm = false, dark = true)

    /** The direct chat's leave-blocked notice at 200% text in RTL keeps its hint and action readable. */
    @Test fun leaveBlockedNoticeLargeRtl() = captureLeaveBlocked("large_rtl", isDm = true, scale = 2f, rtl = true)

    /** The sole-admin gate for a direct chat: Cancel and an error-coloured Abandon chat on this device. */
    @Test fun soleAdminDmLight() = captureSoleAdmin("dm_light", isDm = true)

    /** The sole-admin gate for a group at 200% text in RTL in the dark theme. */
    @Test fun soleAdminGroupLargeRtl() = captureSoleAdmin("group_large_rtl", isDm = false, dark = true, large = true)

    /** In the sole-admin gate Cancel only dismisses, and only the destructive action opens the abandonment. */
    @Test fun soleAdminCancelDismissesAndAbandonOpensTheReview() {
        var abandons = 0
        var dismissals = 0
        val lifetime = mutableStateOf(0)
        composeRule.setFeatureShotContent {
            key(lifetime.value) {
                GroupSoleAdminLeaveDialog(
                    groupName = "Alice",
                    isDm = true,
                    onAbandon = { abandons++ },
                    onDismiss = { dismissals++ },
                )
            }
        }
        composeRule.onNodeWithText(app.getString(R.string.sole_admin_abandon_hint_dm)).assertIsDisplayed()
        composeRule.onNodeWithTag("chat_info.sole_admin_leave.cancel").performClick()
        composeRule.waitForIdle()
        assertEquals(0, abandons)
        assertEquals(1, dismissals)
        composeRule.runOnIdle { lifetime.value++ }
        composeRule
            .onNodeWithTag("chat_info.sole_admin_leave.abandon")
            .assertTextEquals(app.getString(R.string.delete_from_device))
            .performClick()
        composeRule.waitForIdle()
        assertEquals(1, abandons)
        assertEquals(1, dismissals)
    }

    /** The chat list's bulk review names every selected chat and the account, with both kinds' consequences. */
    @Test fun bulkMixedReviewLight() = captureBulk("light")

    /** The bulk review at 200% text in RTL in the dark theme keeps every chat, consequence and button reachable. */
    @Test fun bulkMixedReviewLargeRtl() = captureBulk("large_rtl", dark = true, large = true)

    /** The bulk review lists each chat with its own kind and confirms once for all of them. */
    @Test fun bulkReviewNamesEveryChatAndConfirmsOnce() {
        var confirms = 0
        composeRule.setFeatureShotContent {
            GroupAbandonmentDialog(
                listOf(DM, GROUP),
                onConfirm = { confirms++ },
                onDismiss = {},
                appState = reviewState,
            )
        }
        composeRule.onNodeWithText(app.getString(R.string.chats_abandon_dialog_title)).assertIsDisplayed()
        listOf(
            app.getString(R.string.abandon_identity_chat, DM.conversationTitle),
            app.getString(R.string.abandon_identity_group, GROUP.conversationTitle),
        ).forEach { composeRule.onAllNodesWithText(it).assertCountEquals(1) }
        composeRule.onAllNodesWithTag("group.action.acting_account").assertCountEquals(1)
        composeRule.onNodeWithTag("group.abandon.confirm").performClick()
        composeRule.waitForIdle()
        assertEquals(1, confirms)
    }

    /** Several chats always read as abandoning chats, whatever their kinds, while one chat keeps its own wording. */
    @Test fun severalChatsUsePluralWordingAndOneKeepsItsOwn() {
        assertEquals(R.string.chats_abandon_action, groupAbandonmentBatchLabel(listOf(false, false)))
        assertEquals(R.string.chats_abandon_action, groupAbandonmentBatchLabel(listOf(true, true)))
        assertEquals(R.string.chats_abandon_action, groupAbandonmentBatchLabel(listOf(true, false)))
        assertEquals(R.string.group_reset_action, groupAbandonmentBatchLabel(listOf(false)))
        assertEquals(R.string.delete_from_device, groupAbandonmentBatchLabel(listOf(true)))
        val groups = listOf(GROUP, GROUP.copy(groupIdHex = "group-books", conversationTitle = "Book club"))
        composeRule.setFeatureShotContent {
            GroupAbandonmentDialog(groups, onConfirm = {}, onDismiss = {}, appState = reviewState)
        }
        composeRule.onNodeWithText(app.getString(R.string.chats_abandon_dialog_title)).assertIsDisplayed()
        composeRule
            .onNodeWithTag("group.abandon.confirm")
            .assertTextEquals(app.getString(R.string.chat_abandon_confirm))
    }

    /** The dialog names the action, the exact conversation and the acting account, and Cancel submits nothing. */
    @Test fun reviewNamesTheTargetAndCancelSubmitsNothing() {
        var confirms = 0
        var dismissals = 0
        render(DM, GroupAbandonmentStatus.Review, onConfirm = { confirms++ }, onDismiss = { dismissals++ })
        composeRule.onNodeWithText(app.getString(R.string.chat_abandon_dialog_title)).assertIsDisplayed()
        val chat = app.getString(R.string.abandon_identity_chat, DM.conversationTitle)
        val targetBounds = composeRule.onNodeWithText(chat).assertIsDisplayed().getUnclippedBoundsInRoot()
        val role = app.getString(R.string.group_action_account_role)
        val roleBounds =
            composeRule.onNodeWithText(role, useUnmergedTree = true).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertEquals(targetBounds.left, roleBounds.left)
        assertTrue(roleBounds.top - targetBounds.bottom <= 18.dp)
        val account =
            composeRule
                .onNodeWithContentDescription("$role, ${DM.accountRef}, $GROUP_REVIEW_ACTOR_NPUB")
                .assertIsDisplayed()
        val accountBounds = account.getUnclippedBoundsInRoot()
        assertTrue(accountBounds.bottom - accountBounds.top >= 48.dp)
        account.performClick()
        assertClipboardText(GROUP_REVIEW_ACTOR_NPUB)
        composeRule
            .onNodeWithTag("group.abandon.confirm")
            .assertTextEquals(app.getString(R.string.delete_group_confirm))
        composeRule.onNodeWithTag("group.abandon.cancel").performClick()
        composeRule.waitForIdle()
        assertEquals(0, confirms)
        assertEquals(1, dismissals)
    }

    /** A single signed-in account hides the acting account row and uses plain English reset copy. */
    @Test fun singleAccountGroupResetHidesAccountRowAndUsesPlainEnglish() {
        val singleState =
            emptyAppState(
                accounts = listOf(testAccount(GROUP.accountRef, GROUP_REVIEW_ACTOR_HEX)),
                activeAccountRef = GROUP.accountRef,
            ).withGroupReviewActorNpub()
        composeRule.setFeatureShotContent {
            GroupAbandonmentDialog(
                target = GROUP,
                status = GroupAbandonmentStatus.Review,
                onConfirm = {},
                onDismiss = {},
                appState = singleState,
            )
        }
        composeRule.onNodeWithText("Reset group").assertIsDisplayed()
        composeRule.onNodeWithText("Reset this group?").assertDoesNotExist()
        composeRule.onNodeWithTag("group.action.acting_account").assertDoesNotExist()
        composeRule
            .onNodeWithText(app.getString(R.string.group_reset_dialog_message))
            .assertIsDisplayed()
        composeRule.onNodeWithText("encryption state", substring = true).assertDoesNotExist()
    }

    /** Multi-account group reset shows the plain profile name instead of a raw npub while keeping npub copyable. */
    @Test fun multiAccountGroupResetShowsProfileNameInsteadOfRawNpub() {
        val multiState =
            emptyAppState(
                accounts =
                    listOf(
                        testAccount(GROUP.accountRef, GROUP_REVIEW_ACTOR_HEX),
                        testAccount("work", "c".repeat(64)),
                    ),
                activeAccountRef = "work",
            ).withGroupReviewActorNpub()
        multiState.profiles.seedPresentationForTest(GROUP_REVIEW_ACTOR_HEX, ProfilePresentation("Maya Lin", null))
        composeRule.setFeatureShotContent {
            GroupAbandonmentDialog(
                target = GROUP,
                status = GroupAbandonmentStatus.Review,
                onConfirm = {},
                onDismiss = {},
                appState = multiState,
            )
        }
        val role = app.getString(R.string.group_action_account_role)
        composeRule.onNodeWithText(role, useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("Maya Lin", useUnmergedTree = true).assertIsDisplayed()
        composeRule
            .onNodeWithText(IdentityFormatter.short(GROUP_REVIEW_ACTOR_NPUB, prefix = 8, suffix = 4))
            .assertDoesNotExist()
        val account =
            composeRule.onNodeWithContentDescription("$role, Maya Lin, $GROUP_REVIEW_ACTOR_NPUB").assertIsDisplayed()
        account.performClick()
        assertClipboardText(GROUP_REVIEW_ACTOR_NPUB)
    }

    /** A retained signed-out account does not count as a second signed-in account, so the acting row stays hidden. */
    @Test fun signedOutAccountDoesNotShowActingAccountRow() {
        val stateWithSignedOut =
            emptyAppState(
                accounts =
                    listOf(
                        testAccount(GROUP.accountRef, GROUP_REVIEW_ACTOR_HEX),
                        testAccount("signed-out", "c".repeat(64)).copy(signedOut = true),
                    ),
                activeAccountRef = GROUP.accountRef,
            ).withGroupReviewActorNpub()
        composeRule.setFeatureShotContent {
            GroupAbandonmentDialog(
                target = GROUP,
                status = GroupAbandonmentStatus.Review,
                onConfirm = {},
                onDismiss = {},
                appState = stateWithSignedOut,
            )
        }
        composeRule.onNodeWithTag("group.action.acting_account").assertDoesNotExist()
    }

    /** TalkBack spoken description strips raw emoji shortcodes from the account name while keeping the full npub. */
    @Test fun multiAccountSpokenDescriptionStripsEmojiShortcodesAndKeepsNpub() {
        val multiState =
            emptyAppState(
                accounts =
                    listOf(
                        testAccount(GROUP.accountRef, GROUP_REVIEW_ACTOR_HEX),
                        testAccount("work", "c".repeat(64)),
                    ),
                activeAccountRef = "work",
            ).withGroupReviewActorNpub()
        multiState.profiles.seedPresentationForTest(
            GROUP_REVIEW_ACTOR_HEX,
            ProfilePresentation("Maya :marmot: Lin", null),
        )
        composeRule.setFeatureShotContent {
            GroupAbandonmentDialog(
                target = GROUP,
                status = GroupAbandonmentStatus.Review,
                onConfirm = {},
                onDismiss = {},
                appState = multiState,
            )
        }
        val role = app.getString(R.string.group_action_account_role)
        composeRule
            .onNodeWithContentDescription("$role, Maya Marmot Lin, $GROUP_REVIEW_ACTOR_NPUB")
            .assertIsDisplayed()
            .performClick()
        assertClipboardText(GROUP_REVIEW_ACTOR_NPUB)
        composeRule
            .onNodeWithContentDescription(":marmot:", substring = true)
            .assertDoesNotExist()
    }

    /** Two signed-in accounts sharing a display name show the captured account's shortened key for disambiguation. */
    @Test fun collidingSignedInAccountNamesShowCapturedShortKey() {
        val otherHex = "c".repeat(64)
        val otherNpub = "npub1other0000000000000000000000000000000000000000000000000000"
        val collidingState =
            emptyAppState(
                accounts =
                    listOf(
                        testAccount(GROUP.accountRef, GROUP_REVIEW_ACTOR_HEX),
                        testAccount("work", otherHex),
                    ),
                activeAccountRef = "work",
            ).withGroupReviewActorNpub()
        collidingState.profiles.npubs.put(otherHex, otherNpub)
        collidingState.profiles.seedPresentationForTest(GROUP_REVIEW_ACTOR_HEX, ProfilePresentation("Maya Lin", null))
        collidingState.profiles.seedPresentationForTest(otherHex, ProfilePresentation("Maya Lin", null))
        composeRule.setFeatureShotContent {
            GroupAbandonmentDialog(
                target = GROUP,
                status = GroupAbandonmentStatus.Review,
                onConfirm = {},
                onDismiss = {},
                appState = collidingState,
            )
        }
        val expectedShortKey = IdentityFormatter.short(GROUP_REVIEW_ACTOR_NPUB, prefix = 8, suffix = 4)
        val otherShortKey = IdentityFormatter.short(otherNpub, prefix = 8, suffix = 4)
        composeRule.onNodeWithText("Maya Lin", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText(expectedShortKey, useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText(otherShortKey, useUnmergedTree = true).assertDoesNotExist()
    }

    /** When another signed-in account has a cold/unresolved profile, keep the captured account's short key visible. */
    @Test fun unresolvedOtherSignedInAccountKeepsCapturedShortKey() {
        val otherHex = "d".repeat(64)
        val otherNpub = "npub1cold00000000000000000000000000000000000000000000000000000"
        val coldState =
            emptyAppState(
                accounts =
                    listOf(
                        testAccount(GROUP.accountRef, GROUP_REVIEW_ACTOR_HEX),
                        testAccount(otherNpub, otherHex),
                    ),
                activeAccountRef = GROUP.accountRef,
            ).withGroupReviewActorNpub()
        coldState.profiles.npubs.put(otherHex, otherNpub)
        coldState.profiles.seedPresentationForTest(GROUP_REVIEW_ACTOR_HEX, ProfilePresentation("Maya Lin", null))
        composeRule.setFeatureShotContent {
            GroupAbandonmentDialog(
                target = GROUP,
                status = GroupAbandonmentStatus.Review,
                onConfirm = {},
                onDismiss = {},
                appState = coldState,
            )
        }
        val expectedShortKey = IdentityFormatter.short(GROUP_REVIEW_ACTOR_NPUB, prefix = 8, suffix = 4)
        composeRule.onNodeWithText("Maya Lin", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText(expectedShortKey, useUnmergedTree = true).assertIsDisplayed()
    }

    /** While the forget runs, confirm is disabled so repeated taps cannot submit again. */
    @Test fun runningDisablesConfirmAndFailureOffersRetry() {
        val status = mutableStateOf(GroupAbandonmentStatus.Running)
        var confirms = 0
        composeRule.setFeatureShotContent {
            GroupAbandonmentDialog(DM, status.value, onConfirm = { confirms++ }, onDismiss = {}, appState = reviewState)
        }
        composeRule.onNodeWithTag("group.abandon.confirm").assertIsNotEnabled()
        status.value = GroupAbandonmentStatus.Failed
        composeRule.onNodeWithTag("group.abandon.error").assertIsDisplayed()
        composeRule.onNodeWithTag("group.abandon.error.copy").assertDoesNotExist()
        composeRule.onNodeWithTag("group.abandon.confirm").assertIsEnabled().performClick()
        composeRule.waitForIdle()
        assertEquals(1, confirms)
    }

    /** The detail scrolls in the body and Copy shares the footer with Close and Retry. */
    @Test fun failedReviewOwnsTheErrorDetailAndCopy() {
        render(DM, FAILED, error = ERROR)
        val detail = app.getString(R.string.latest_group_error, ERROR_MESSAGE)
        composeRule.onNode(hasText(detail) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        val callout = composeRule.onNodeWithTag("group.abandon.error").getUnclippedBoundsInRoot()
        val close = composeRule.onNodeWithTag("group.abandon.cancel").getUnclippedBoundsInRoot()
        val retry = composeRule.onNodeWithTag("group.abandon.confirm").getUnclippedBoundsInRoot()
        val copy =
            composeRule
                .onNode(hasTestTag("group.abandon.error.copy") and hasAnyAncestor(isDialog()))
                .assertIsDisplayed()
        val copyBounds = copy.getUnclippedBoundsInRoot()
        assertTrue(copyBounds.top >= callout.bottom)
        assertEquals(close.top, copyBounds.top)
        assertEquals(retry.top, copyBounds.top)
        copy.performClick()
        assertClipboardText(ERROR.report)
        composeRule.onNodeWithTag("group.abandon.confirm").assertIsEnabled()
    }

    private fun assertClipboardText(expected: String) {
        val clipboard = app.getSystemService(ClipboardManager::class.java)
        assertEquals(
            expected,
            clipboard.primaryClip
                ?.getItemAt(0)
                ?.text
                ?.toString(),
        )
    }

    private fun captureLeaveBlocked(
        name: String,
        isDm: Boolean,
        dark: Boolean = false,
        scale: Float = 1f,
        rtl: Boolean = false,
    ) {
        composeRule.setFeatureShotContent(darkTheme = dark, fontScale = scale, rtl = rtl) {
            GroupLeaveBlockedNotice(isDm = isDm, enabled = true, onAbandon = {})
        }
        composeRule
            .onNodeWithTag("chat_info.leave_blocked")
            .captureRoboImage("src/test/snapshots/group_abandon_leave_blocked_$name.png")
    }

    private fun captureBulk(
        name: String,
        dark: Boolean = false,
        large: Boolean = false,
    ) {
        composeRule.setFeatureShotContent(darkTheme = dark, fontScale = if (large) 2f else 1f, rtl = large) {
            GroupAbandonmentDialog(listOf(DM, GROUP), onConfirm = {}, onDismiss = {}, appState = reviewState)
        }
        composeRule.waitForIdle()
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/group_abandon_bulk_mixed_$name.png")
        if (large) assertResetWarningAndActionsReachable()
    }

    private fun captureSoleAdmin(
        name: String,
        isDm: Boolean,
        dark: Boolean = false,
        large: Boolean = false,
    ) {
        val groupName = if (isDm) "Alice" else "Hiking club"
        composeRule.setFeatureShotContent(darkTheme = dark, fontScale = if (large) 2f else 1f, rtl = large) {
            GroupSoleAdminLeaveDialog(groupName, isDm, onAbandon = {}, onDismiss = {})
        }
        composeRule.waitForIdle()
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/group_abandon_sole_admin_$name.png")
    }

    private fun capture(
        name: String,
        target: GroupAbandonmentTarget,
        status: GroupAbandonmentStatus = GroupAbandonmentStatus.Review,
        dark: Boolean = false,
        amoled: Boolean = false,
        scale: Float = 1f,
        rtl: Boolean = false,
    ) {
        val error = ERROR.takeIf { status == FAILED }
        render(target, status, dark = dark, amoled = amoled, scale = scale, rtl = rtl, error = error)
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/group_abandon_$name.png")
        if (scale > 1f && !target.isDm) assertResetWarningAndActionsReachable()
    }

    private fun assertResetWarningAndActionsReachable() {
        composeRule
            .onNodeWithText(app.getString(R.string.group_reset_dialog_message))
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithTag("group.abandon.confirm").assertIsDisplayed()
        composeRule.onNodeWithTag("group.abandon.cancel").assertIsDisplayed()
    }

    @Suppress("LongParameterList") // Test appearance switches mirror the screenshot matrix.
    private fun render(
        target: GroupAbandonmentTarget,
        status: GroupAbandonmentStatus,
        onConfirm: () -> Unit = {},
        onDismiss: () -> Unit = {},
        dark: Boolean = false,
        amoled: Boolean = false,
        scale: Float = 1f,
        rtl: Boolean = false,
        error: ErrorPresentation? = null,
    ) {
        composeRule.setFeatureShotContent(darkTheme = dark, amoled = amoled, fontScale = scale, rtl = rtl) {
            GroupAbandonmentDialog(
                target = target,
                status = status,
                onConfirm = onConfirm,
                onDismiss = onDismiss,
                appState = reviewState,
                error = error,
            )
        }
        composeRule.waitForIdle()
    }

    private companion object {
        val DM = GroupAbandonmentTarget("account-a", "group-dm", "Alice", isDm = true)
        val GROUP = GroupAbandonmentTarget("account-a", "group-hiking", "Hiking club", isDm = false)
        val LONG_DM = DM.copy(conversationTitle = "Alexandria Montgomery-Fitzwilliam (work phone, second account)")
        val FAILED = GroupAbandonmentStatus.Failed
        const val ERROR_MESSAGE = "The relay did not answer."
        val ERROR = ErrorPresentation(AppText.Plain(ERROR_MESSAGE), "operation=group_forget code=timeout")
    }
}
