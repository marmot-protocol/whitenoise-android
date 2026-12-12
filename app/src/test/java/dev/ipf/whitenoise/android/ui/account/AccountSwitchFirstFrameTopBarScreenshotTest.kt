package dev.ipf.whitenoise.android.ui.account

import android.content.Context
import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.updateAccountUnreadCount
import dev.ipf.whitenoise.android.ui.AvatarLoaderResetRule
import dev.ipf.whitenoise.android.ui.FeatureChatListTopBar
import dev.ipf.whitenoise.android.ui.chats.AvatarScreenshotFixtures
import dev.ipf.whitenoise.android.ui.featureUserProfile
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsFixtures
import dev.ipf.whitenoise.android.ui.setFeatureShotSurface
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config

/** Visual contract for #2155: account-switch profile seeds own the first top-bar frame. */
@Config(qualifiers = "w360dp-h780dp-mdpi")
class AccountSwitchFirstFrameTopBarScreenshotTest : ShotsComposeV2Test() {
    @get:Rule val avatarReset = AvatarLoaderResetRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** Locally seeded active and other account profiles own first frame. */
    @Test
    @Suppress("LongMethod") // Keep cached seed, first header and real selector checks in one ordered flow.
    fun locallySeededActiveAndOtherAccountProfilesOwnFirstFrame() =
        runTest {
            val appState = appState(includeActiveProfile = true)
            appState.warmProfilePresentationsBlocking(listOf(ACTIVE_ID, STUDIO_ID, WORK_ID))
            AvatarImageLoader.putCached(ACTIVE_AVATAR, AvatarScreenshotFixtures.distinctAvatarBitmap(Color.GREEN))
            AvatarImageLoader.putCached(STUDIO_AVATAR, AvatarScreenshotFixtures.distinctAvatarBitmap(Color.RED))
            AvatarImageLoader.putCached(WORK_AVATAR, AvatarScreenshotFixtures.distinctAvatarBitmap(Color.BLUE))

            assertEquals(ACTIVE_NAME, appState.displayName(ACTIVE_ID))
            assertEquals(STUDIO_NAME, appState.displayName(STUDIO_ID))
            assertEquals(WORK_NAME, appState.displayName(WORK_ID))
            assertEquals(ACTIVE_AVATAR, appState.avatarUrl(ACTIVE_ID))
            assertEquals(STUDIO_AVATAR, appState.avatarUrl(STUDIO_ID))
            assertEquals(WORK_AVATAR, appState.avatarUrl(WORK_ID))

            renderTopBarBox(appState, SCREENSHOT_TAG)

            composeRule.onNodeWithContentDescription(ACTIVE_NAME, substring = true).assertIsDisplayed()
            assertEquals(ACTIVE_REF, appState.activeAccountRef)
            composeRule
                .onNodeWithTag(SCREENSHOT_TAG)
                .captureRoboImage("src/test/snapshots/account_switch_first_frame_seeded_profiles_light.png")

            composeRule
                .onNodeWithTag(otherAccountAvatarTag(STUDIO_REF), useUnmergedTree = true)
                .performTouchInput { longClick() }
            composeRule.onNodeWithTag(profileRowTag(ACTIVE_REF)).assertIsDisplayed().assertIsSelected()
            composeRule.onNodeWithTag(profileRowTag(STUDIO_REF)).assertIsDisplayed().assertIsNotSelected()
            composeRule.onNodeWithTag(profileRowTag(WORK_REF)).assertIsDisplayed().assertIsNotSelected()
            listOf(ACTIVE_NAME, STUDIO_NAME, WORK_NAME).forEach { composeRule.onNodeWithText(it).assertIsDisplayed() }
            assertEquals(ACTIVE_AVATAR, appState.avatarUrl(ACTIVE_ID))
            assertEquals(STUDIO_AVATAR, appState.avatarUrl(STUDIO_ID))
            assertEquals(WORK_AVATAR, appState.avatarUrl(WORK_ID))
            composeRule
                .onNodeWithTag(ACCOUNT_SELECTOR_CONTENT_TAG)
                .captureRoboImage("src/test/snapshots/account_switch_seeded_profiles_selector_light.png")
        }

    @Test fun allAccountTargetsRemainReachableInSelectorLtr() {
        captureAllAccountTargets(LayoutDirection.Ltr, "account_switch_overlapping_targets_ltr.png")
    }

    @Test fun allAccountTargetsRemainReachableInSelectorRtl() {
        captureAllAccountTargets(LayoutDirection.Rtl, "account_switch_overlapping_targets_rtl.png")
    }

    /** Active unread marker keeps its complete circular edge for photo and generated avatars in AMOLED. */
    @Test fun activeUnreadMarkerIsCompleteForPhotoAndGeneratedAvatarsInAmoled() =
        runTest {
            val photoState = appState(includeActiveProfile = true)
            val generatedState = appState(includeActiveProfile = false)
            photoState.warmProfilePresentationsBlocking(listOf(ACTIVE_ID))
            AvatarImageLoader.putCached(ACTIVE_AVATAR, AvatarScreenshotFixtures.distinctAvatarBitmap(Color.GREEN))
            photoState.updateAccountUnreadCount(ACTIVE_REF, 1uL)
            generatedState.updateAccountUnreadCount(ACTIVE_REF, 1uL)

            composeRule.setFeatureShotSurface(darkTheme = true, amoled = true, useBackgroundColor = true) {
                Column(Modifier.fillMaxWidth().testTag(UNREAD_SCREENSHOT_TAG)) {
                    AccountTopBar(photoState, LayoutDirection.Ltr)
                    AccountTopBar(generatedState, LayoutDirection.Rtl)
                }
            }

            composeRule
                .onAllNodesWithTag(ACTIVE_ACCOUNT_UNREAD_DOT_TAG, useUnmergedTree = true)
                .assertCountEquals(2)
            composeRule
                .onNodeWithTag(UNREAD_SCREENSHOT_TAG)
                .captureRoboImage("src/test/snapshots/account_switch_active_unread_dot_amoled_ltr_rtl.png")
        }

    @Composable
    private fun AccountTopBar(
        appState: WhiteNoiseAppState,
        layoutDirection: LayoutDirection,
    ) {
        CompositionLocalProvider(LocalLayoutDirection provides layoutDirection) {
            FeatureChatListTopBar(remember { appState })
        }
    }

    /** Four signed-in accounts at normal phone width keep three separated quick-switch targets (#2796). */
    @Test fun quickSwitchAvatarsKeepSeparatedSlotsAtNormalWidth() =
        captureQuickSwitchStack(
            snapshotName = "account_switch_quick_switch_spacing_normal_width.png",
            surplusAccounts = 0,
            expectOverflow = false,
        )

    /** A constrained bar trades quick targets for the overflow chip rather than compressing them (#2796). */
    @Test
    @Config(sdk = [36], qualifiers = "w320dp-h780dp-mdpi")
    fun quickSwitchAvatarsCollapseIntoOverflowAtConstrainedWidth() =
        captureQuickSwitchStack(
            snapshotName = "account_switch_quick_switch_spacing_constrained_width.png",
            surplusAccounts = 2,
            expectOverflow = true,
        )

    private fun captureQuickSwitchStack(
        snapshotName: String,
        surplusAccounts: Int,
        expectOverflow: Boolean,
    ) {
        val surplus =
            (1..surplusAccounts).map { index ->
                ShotsFixtures.account("surplus-$index", (0x44 + index).toString(16).repeat(32))
            }
        val appState =
            appState(
                otherAccounts =
                    listOf(
                        ShotsFixtures.account(STUDIO_REF, STUDIO_ID),
                        ShotsFixtures.account(WORK_REF, WORK_ID),
                        ShotsFixtures.account("travel", "44".repeat(32)),
                    ) + surplus,
            )
        appState.updateAccountUnreadCount(WORK_REF, 2uL)
        renderTopBarBox(appState, SPACING_SCREENSHOT_TAG, layoutDirection = LayoutDirection.Ltr)
        composeRule.onNodeWithTag(OTHER_ACCOUNT_STACK_TAG).assertIsDisplayed()
        val overflow = composeRule.onNodeWithTag(OTHER_ACCOUNT_OVERFLOW_TAG, useUnmergedTree = true)
        if (expectOverflow) overflow.assertExists() else overflow.assertDoesNotExist()
        composeRule
            .onNodeWithTag(SPACING_SCREENSHOT_TAG)
            .captureRoboImage("src/test/snapshots/$snapshotName")
    }

    private fun captureAllAccountTargets(
        layoutDirection: LayoutDirection,
        snapshotName: String,
    ) {
        val appState =
            appState(
                otherAccounts =
                    listOf(
                        ShotsFixtures.account(STUDIO_REF, STUDIO_ID),
                        ShotsFixtures.account(WORK_REF, WORK_ID),
                        ShotsFixtures.account("travel", "44".repeat(32)),
                        ShotsFixtures.account("community", "55".repeat(32)),
                        ShotsFixtures.account("archive", "66".repeat(32)),
                    ),
            )
        renderTopBarBox(appState, SCREENSHOT_TAG, rtl = layoutDirection == LayoutDirection.Rtl)
        assertEquals(ACTIVE_REF, appState.activeAccountRef)
        composeRule
            .onNodeWithTag(OTHER_ACCOUNT_OVERFLOW_TAG, useUnmergedTree = true)
            .assertIsDisplayed()
            .performTouchInput { click() }
        val labels = listOf(ACTIVE_REF, STUDIO_REF, WORK_REF, "travel", "community", "archive")
        labels.forEachIndexed { index, label ->
            composeRule.onNode(hasScrollToIndexAction()).performScrollToIndex(index)
            val row = composeRule.onNodeWithTag(profileRowTag(label))
            row.assertIsDisplayed().assertHasClickAction()
            if (label == ACTIVE_REF) row.assertIsSelected() else row.assertIsNotSelected()
        }
        // Former overflow accounts remain reachable through the real scrolling list; pinned actions stay available.
        composeRule.onNodeWithTag("profile_switcher.add_profile").assertIsDisplayed().assertHasClickAction()
        composeRule.onNodeWithTag("profile_switcher.settings").assertIsDisplayed().assertHasClickAction()
        assertEquals(ACTIVE_REF, appState.activeAccountRef)
        composeRule.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        composeRule.onNodeWithTag(profileRowTag(ACTIVE_REF)).assertIsDisplayed()
        composeRule
            .onNodeWithTag(ACCOUNT_SELECTOR_CONTENT_TAG)
            .captureRoboImage("src/test/snapshots/$snapshotName")
    }

    private fun renderTopBarBox(
        appState: WhiteNoiseAppState,
        tag: String,
        rtl: Boolean? = null,
        layoutDirection: LayoutDirection? = null,
    ) {
        composeRule.setFeatureShotSurface(darkTheme = false, rtl = rtl, useBackgroundColor = true) {
            Box(Modifier.fillMaxWidth().testTag(tag)) {
                if (layoutDirection != null) {
                    AccountTopBar(appState, layoutDirection)
                } else {
                    FeatureChatListTopBar(remember { appState })
                }
            }
        }
    }

    private fun profileRowTag(label: String): String = "profile_switcher.profile.$label"

    private fun appState(
        otherAccounts: List<AccountSummaryFfi> =
            listOf(
                ShotsFixtures.account(STUDIO_REF, STUDIO_ID),
                ShotsFixtures.account(WORK_REF, WORK_ID),
            ),
        includeActiveProfile: Boolean = false,
    ) = WhiteNoiseAppState(
        context = context,
        draftStore = DraftStore(ShotsFixtures.NoDrafts),
        accountIdHexResolver = { ACTIVE_ID },
        accounts = listOf(ShotsFixtures.account(ACTIVE_REF, ACTIVE_ID)) + otherAccounts,
        activeAccountRef = ACTIVE_REF,
        profileReader = { accountId ->
            profileSpec(accountId, includeActiveProfile)?.let { (name, picture) ->
                featureUserProfile(displayName = name, picture = picture)
            }
        },
        profileDisplayNameReader = { accountId -> profileSpec(accountId, includeActiveProfile)?.first },
        profileRefreshRequest = {},
    )

    private fun profileSpec(
        accountIdHex: String,
        includeActiveProfile: Boolean,
    ): Pair<String, String>? =
        when (accountIdHex) {
            ACTIVE_ID -> (ACTIVE_NAME to ACTIVE_AVATAR).takeIf { includeActiveProfile }
            STUDIO_ID -> STUDIO_NAME to STUDIO_AVATAR
            WORK_ID -> WORK_NAME to WORK_AVATAR
            else -> null
        }

    private companion object {
        const val SCREENSHOT_TAG = "account-switch-first-frame-seeded-profiles"
        const val UNREAD_SCREENSHOT_TAG = "account-switch-active-unread-dot"
        const val SPACING_SCREENSHOT_TAG = "account-switch-quick-switch-spacing"
        const val ACTIVE_REF = "personal"
        const val STUDIO_REF = "studio"
        const val WORK_REF = "work"
        const val ACTIVE_NAME = "Personal profile"
        const val STUDIO_NAME = "Studio profile"
        const val WORK_NAME = "Work profile"
        const val ACTIVE_AVATAR = "https://profiles.example/personal.png"
        const val STUDIO_AVATAR = "https://profiles.example/studio.png"
        const val WORK_AVATAR = "https://profiles.example/work.png"
        val ACTIVE_ID = "11".repeat(32)
        val STUDIO_ID = "22".repeat(32)
        val WORK_ID = "33".repeat(32)
    }
}
