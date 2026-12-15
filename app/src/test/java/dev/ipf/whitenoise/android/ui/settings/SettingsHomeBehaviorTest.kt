package dev.ipf.whitenoise.android.ui.settings

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.AppRevision
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.common.LocalTopNoticeHost
import dev.ipf.whitenoise.android.ui.common.TopNoticeHost
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.updates.AppUpdateInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Behaviour contract of the Settings home: every row, header action and sheet trigger a restyle must keep. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class SettingsHomeBehaviorTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val opened = mutableListOf<SettingsDetail>()
    private var shareConnectCount = 0
    private var editProfilePictureCount = 0
    private var addProfileCount = 0
    private var switchProfileCount = 0
    private var signOutCount = 0
    private var appUpdateCount = 0
    private var backCount = 0
    private var searchOpenCount = 0
    private var homeHost: @Composable (@Composable () -> Unit) -> Unit = { it() }

    @Test fun versionFooterCopiesInstalledBuildIdentity() {
        mount(profileCount = 1)
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag("settings.version_footer"))
        composeRule
            .onNodeWithTag("settings.version_footer")
            .assertTextEquals("Version 2026.9.11")
            .assertHasClickAction()
            .assert(
                androidx.compose.ui.test.SemanticsMatcher.expectValue(
                    androidx.compose.ui.semantics.SemanticsProperties.Role,
                    androidx.compose.ui.semantics.Role.Button,
                ),
            ).performClick()
        composeRule.runOnIdle {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            assertEquals(
                buildIdentity("2026.9.11", BuildConfig.VERSION_CODE, AppRevision.FULL_SHA, AppRevision.SOURCE_PR),
                clipboard.primaryClip
                    ?.getItemAt(0)
                    ?.text
                    ?.toString(),
            )
        }
    }

    @Test
    @Config(sdk = [32])
    fun versionFooterShowsCopiedFeedbackBeforeAndroid13() {
        val notices = mutableListOf<Pair<Int, TransientNoticeKind>>()
        val host =
            TopNoticeHost(SnackbarHostState(), notice = { null }, present = { title, kind -> notices += title to kind })
        composeRule.setUiOtherContent {
            CompositionLocalProvider(LocalTopNoticeHost provides host) { SettingsVersionFooter("2026.9.11") }
        }
        composeRule.onNodeWithTag("settings.version_footer").performClick()
        composeRule.runOnIdle { assertEquals(listOf(R.string.copied to TransientNoticeKind.Confirmation), notices) }
    }

    @Test fun searchToolbarActionIsAccessibleAndOpensOnlySearch() {
        mount(profileCount = 1)
        composeRule
            .onNodeWithContentDescription(context.getString(R.string.settings_search))
            .assertHasClickAction()
            .performClick()
        composeRule.runOnIdle {
            assertEquals(1, searchOpenCount)
            assertEquals(emptyList<SettingsDetail>(), opened)
            assertEquals(0, appUpdateCount)
            assertEquals(0, signOutCount)
        }
    }

    /** Signed-out Settings keeps its app rows without claiming a profile read is running. */
    @Test fun signedOutHasNoReadinessSpinnerCopy() {
        mount(profileCount = 0, hasActiveAccount = false)
        composeRule.onNodeWithText("Loading profile…").assertDoesNotExist()
        scrollToAndClick("Notifications")
        composeRule.runOnIdle { assertEquals(listOf(SettingsDetail.Notifications), opened) }
    }

    /** Every hub and support row with a destination opens exactly that detail, in the prototype's order. */
    @Test fun rowsOpenTheirDetailsInPrototypeOrder() {
        mount(profileCount = 1)
        val expected = SettingsHomeRow.entries.mapNotNull { it.detail }
        SettingsHomeRow.entries.filter { it.detail != null }.forEach { row ->
            scrollToAndClick(context.getString(row.titleRes))
        }
        composeRule.runOnIdle { assertEquals(expected, opened) }
    }

    /** Every home group stands alone without a heading, and AI agents follows the preferences group. */
    @Test fun homeGroupsAreUnheadedAndAgentsFollowPreferences() {
        mount(profileCount = 1)
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag("settings.section.AppPreferences"))
        composeRule
            .onAllNodes(isHeading() and hasAnyAncestor(hasTestTag("settings.section.AppPreferences")))
            .assertCountEquals(0)
        composeRule.onNode(hasText("Preferences")).assertDoesNotExist()
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("AI agents"))
        composeRule
            .onNode(hasText("AI agents") and hasAnyAncestor(hasTestTag("settings.section.Assist")))
            .assertExists()
    }

    @Test fun profileRowOpensShareConnectAndOneProfileOffersAddProfile() {
        mount(profileCount = 1)
        composeRule.onNodeWithTag("settings.active_profile").assertHasClickAction().performClick()
        composeRule.onNodeWithTag("settings.switch_profile").assertDoesNotExist()
        composeRule.onNodeWithTag("settings.add_profile").performClick()
        composeRule.runOnIdle {
            assertEquals(1, shareConnectCount)
            assertEquals(1, addProfileCount)
            assertEquals(0, switchProfileCount)
        }
    }

    /** The avatar and the rest of the profile row are separate one-destination controls. */
    @Test fun profileAvatarOpensPictureActionsWithoutOpeningShareConnect() {
        mount(profileCount = 1)
        composeRule.onNodeWithTag("settings.active_profile_avatar").assertHasClickAction().performClick()
        composeRule.runOnIdle {
            assertEquals(1, editProfilePictureCount)
            assertEquals(0, shareConnectCount)
        }
        composeRule.onNodeWithTag("settings.active_profile").performClick()
        composeRule.runOnIdle {
            assertEquals(1, editProfilePictureCount)
            assertEquals(1, shareConnectCount)
        }
    }

    /** Account sits in the profile group, between the profile row and Switch profile, and opens the Account hub. */
    @Test fun accountSitsInTheProfileGroupAboveSwitchProfile() {
        mount(profileCount = 2)
        val profileGroup = hasAnyAncestor(hasTestTag("settings.profile_group"))
        val profile = composeRule.onNodeWithTag("settings.active_profile").fetchSemanticsNode().boundsInRoot
        val account = composeRule.onNode(hasText("Account") and profileGroup).fetchSemanticsNode().boundsInRoot
        val switch = composeRule.onNodeWithTag("settings.switch_profile").fetchSemanticsNode().boundsInRoot
        assertTrue("Account must follow the profile row: $account vs $profile", account.top > profile.top)
        assertTrue("Switch profile must follow Account: $switch vs $account", switch.top > account.top)
        composeRule.onNodeWithTag("settings.section.Account").assertDoesNotExist()
        composeRule.onNode(hasText("Account") and profileGroup).performClick()
        composeRule.runOnIdle { assertEquals(listOf(SettingsDetail.Account), opened) }
    }

    /** With more than one profile the header offers switching, which opens the production selector. */
    @Test fun severalProfilesOfferSwitchProfileInsteadOfAddProfile() {
        mount(profileCount = 2)
        composeRule.onNodeWithTag("settings.add_profile").assertDoesNotExist()
        composeRule.onNodeWithTag("settings.switch_profile").performClick()
        composeRule.runOnIdle {
            assertEquals(1, switchProfileCount)
            assertEquals(0, addProfileCount)
        }
    }

    @Test fun signOutAppUpdatesAndBackFireOncePerTap() {
        mount(profileCount = 1)
        scrollToAndClick("Sign out")
        scrollToAndClick("App updates")
        composeRule.onNodeWithText("Check for updates").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Back").performClick()
        composeRule.runOnIdle {
            assertEquals(1, signOutCount)
            assertEquals(1, appUpdateCount)
            assertEquals(1, backCount)
        }
    }

    /** Without an active account the home shows neither the profile group, its Account row, nor sign out. */
    @Test fun withoutAnAccountTheHomeHasNoProfileHeaderOrSignOut() {
        mount(profileCount = 0, hasActiveAccount = false)
        composeRule.onNodeWithTag("settings.active_profile").assertDoesNotExist()
        composeRule.onNodeWithText("Sign out").assertDoesNotExist()
        composeRule.onNodeWithText("Account").assertDoesNotExist()
    }

    /** The concise available row reports the actual newest version without installed/count fixture text. */
    @Test fun availableUpdateRowShowsTheRealRelease() {
        mount(profileCount = 1, updateInfo = updateInfo().copy(latestVersion = "2026.9.13", releasesBehind = 4))
        scrollToAndClick("App updates")
        composeRule.onNodeWithText("Version 2026.9.13 is available on Zapstore.").assertIsDisplayed()
        composeRule.runOnIdle { assertEquals(1, appUpdateCount) }
    }

    /** A current installation retains the native explicit recheck entry without claiming a release is available. */
    @Test fun currentUpdateRowDoesNotClaimAnAvailableRelease() {
        mount(profileCount = 1, updateInfo = updateInfo().copy(latestVersion = "2026.9.11"))
        scrollToAndClick("App updates")
        composeRule.onNodeWithText("Up to date").assertIsDisplayed()
    }

    /** A failed latest attempt wins over cached availability and keeps its retry wording. */
    @Test fun failedCheckShowsRetryInsteadOfCachedAvailability() {
        mount(
            profileCount = 1,
            updateInfo = updateInfo().copy(latestVersion = "2026.9.13", lastAttemptErrorReport = "safe report"),
        )
        scrollToAndClick("App updates")
        composeRule.onNodeWithText("Couldn't check for updates. Tap to retry.").assertIsDisplayed()
        composeRule.onNodeWithText("Version 2026.9.13 is available on Zapstore.").assertDoesNotExist()
    }

    /** Self-managed row visibility never leaks into the Play distribution. */
    @Test fun storeManagedHomeOmitsTheUpdateRow() {
        mount(profileCount = 1, selfUpdateEnabled = false, updateInfo = updateInfo().copy(latestVersion = "2026.9.13"))
        composeRule.onNodeWithTag("settings.app_updates").assertDoesNotExist()
    }

    /** The active profile's short key copies the whole key, while the rest of the row still opens Share & connect. */
    @Test fun activeProfileKeyCopiesWithoutOpeningShareConnect() {
        val npub = "npub1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqzqujme"
        mount(profileCount = 1, npub = npub)
        val clipboard =
            ApplicationProvider
                .getApplicationContext<android.content.Context>()
                .getSystemService(android.content.ClipboardManager::class.java)
        composeRule.onNodeWithTag("settings.active_profile_public_key", useUnmergedTree = true).performClick()
        assertEquals(
            npub,
            clipboard.primaryClip
                ?.getItemAt(0)
                ?.text
                ?.toString(),
        )
        assertEquals(0, shareConnectCount)
        composeRule.onNodeWithText("Alice", useUnmergedTree = true).performClick()
        assertEquals(1, shareConnectCount)
    }

    /** A tap reveals the full key once. Returning to the saved row must never dim it again. */
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun activeProfileKeyFadesInOnlyOnFreshExpansion() {
        val npub = "npub1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqzqujme"
        val visible = mutableStateOf(true)
        homeHost = { home ->
            val holder = rememberSaveableStateHolder()
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                if (visible.value) holder.SaveableStateProvider("home", home)
            }
        }
        mount(profileCount = 1, npub = npub)

        /** Measures the darkest key text against the light card without relying on fixed glyph positions. */
        fun darkestRed(): Float {
            val grouped = publicKeyDisplayGroups(npub).joinToString(" ")
            val pixels = composeRule.onNodeWithText(grouped, useUnmergedTree = true).captureToImage().toPixelMap()
            return (0 until pixels.height).minOf { y -> (0 until pixels.width).minOf { x -> pixels[x, y].red } }
        }

        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithTag("settings.active_profile_public_key", useUnmergedTree = true).performClick()
        composeRule.mainClock.advanceTimeByFrame()
        val first = darkestRed()
        composeRule.mainClock.advanceTimeBy(250)
        val settled = darkestRed()
        assertTrue("Expected a dim first frame. First $first, settled $settled", first > settled + 0.1f)

        /** Applies the visibility change before advancing one frame so the first restored frame can be sampled. */
        fun showHome(show: Boolean) {
            composeRule.runOnUiThread {
                visible.value = show
                Snapshot.sendApplyNotifications()
            }
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
        }

        showHome(false)
        composeRule.onNodeWithTag("settings.active_profile").assertDoesNotExist()
        showHome(true)
        assertEquals(settled, darkestRed(), 0.02f)
    }

    /** Mounts the composable under test. */
    private fun mount(
        profileCount: Int,
        hasActiveAccount: Boolean = true,
        selfUpdateEnabled: Boolean = true,
        updateInfo: AppUpdateInfo = updateInfo(),
        npub: String = "",
    ) {
        val home: @Composable () -> Unit = {
            SettingsHomeContent(
                state = settingsHomeState(hasActiveAccount = hasActiveAccount, selfUpdateEnabled = selfUpdateEnabled),
                account =
                    if (hasActiveAccount) {
                        SettingsHomeAccount(
                            "Alice",
                            "npub1alice…9x2k",
                            "alice-account-id",
                            pictureUrl = null,
                            npub = npub,
                        )
                    } else {
                        null
                    },
                profileCount = profileCount,
                appUpdateInfo = updateInfo,
                versionName = "2026.9.11",
                onBack = { backCount++ },
                onOpenShareConnect = { shareConnectCount++ },
                onOpenProfilePictureActions = { editProfilePictureCount++ },
                onAddProfile = { addProfileCount++ },
                onSwitchProfile = { switchProfileCount++ },
                onOpenDetail = { opened += it },
                onAppUpdateAction = { appUpdateCount++ },
                onSignOut = { signOutCount++ },
                onSearchOpenChange = { if (it) searchOpenCount++ },
            )
        }
        composeRule.setUiOtherContent(darkTheme = false) { homeHost(home) }
    }

    /** Updates info. */
    private fun updateInfo() =
        AppUpdateInfo(
            installedVersion = "2026.9.11",
            latestVersion = null,
            checkedAtMillis = null,
            dismissedVersion = null,
            releasesBehind = null,
        )

    private fun scrollToAndClick(title: String) {
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(title))
        composeRule.onNodeWithText(title).performClick()
    }
}
