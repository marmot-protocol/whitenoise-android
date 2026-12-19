package dev.ipf.whitenoise.android.ui.profile

import android.app.Application
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.WCAG_AA_NORMAL_TEXT_CONTRAST
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.contrastRatio
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.common.LocalWhiteNoiseHeaderScroll
import dev.ipf.whitenoise.android.ui.navigation.ProfileGroupForegroundCoordinator
import dev.ipf.whitenoise.android.ui.navigation.ProfileGroupForegroundState
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.theme.AmoledProfileActionContainerColor
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The profile sheet's Message quick action opens the existing 1:1 DM when there is one and only creates otherwise. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h780dp-mdpi")
class ProfileSheetMessageActionTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test fun messageLooksForAnExistingDirectChatBeforeCreatingOne() {
        renderProfile()
        composeRule
            .onAllNodes(hasAnyAncestor(hasTestTag(PROFILE_MESSAGE_ACTION_TAG)) and hasClickAction())
            .onFirst()
            .performClick()
        composeRule.waitForIdle()
        // No chat list is bound, so the existing-DM lookup cannot answer and
        // fails closed on the read. A sheet that skipped the lookup and went
        // straight to create would report a create failure instead.
        composeRule.onNodeWithText(app.getString(R.string.couldnt_load_chats)).assertExists()
    }

    /** AMOLED profile Message stays tappable for contacts and group members and disables while busy (#5200). */
    @Test fun amoledMessageActionWorksForContactAndGroupMemberAndDisablesWhenBusy() {
        var clicks = 0
        var fromGroup by mutableStateOf(false)
        var busy by mutableStateOf(false)
        val person =
            PersonProfilePresentation(
                title = "Alice",
                publishedName = "Alice",
                seed = TARGET_HEX,
                pictureUrl = null,
                bannerUrl = null,
                avatarClickable = false,
                about = "Bio",
                publicKey = "npub1alice",
                nip05 = null,
                nip05Verified = false,
                lightningAddress = null,
                hasTarget = true,
                self = false,
            )
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                PersonProfileContent(
                    person = person,
                    scroll = rememberScrollState(),
                    follow = ProfileFollowRowState(true, false, true),
                    busy = busy,
                    fromGroup = fromGroup,
                    copied = false,
                    onBack = {},
                    onMessage = { clicks += 1 },
                    onFollow = {},
                    onPrivateDetails = {},
                    onStartGroup = {},
                    onGroupEntry = {},
                    onPromote = {},
                    onCopy = {},
                    onAvatar = {},
                    onBanner = {},
                    onCopyLightning = {},
                )
            }
        }
        val button = composeRule.onAllNodes(hasAnyAncestor(hasTestTag(PROFILE_MESSAGE_ACTION_TAG)) and hasClickAction())
        button.onFirst().assertIsDisplayed().performClick()
        assertEquals(1, clicks)

        fromGroup = true
        composeRule.waitForIdle()
        button.onFirst().performClick()
        assertEquals(2, clicks)

        busy = true
        composeRule.waitForIdle()
        button.onFirst().assertIsNotEnabled()
    }

    /** In AMOLED, the profile action footer omits its divider at rest and shows it only once scrolled (#5200). */
    @OptIn(ExperimentalMaterial3Api::class)
    @Test
    fun amoledFooterDividerAppearsOnlyWhenScrolled() {
        var scrollState: androidx.compose.material3.TopAppBarState? = null
        composeRule.setContent {
            val scrollBehavior =
                TopAppBarDefaults.pinnedScrollBehavior(
                    androidx.compose.material3.rememberTopAppBarState(initialHeightOffsetLimit = -100f),
                )
            scrollState = scrollBehavior.state
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                CompositionLocalProvider(LocalWhiteNoiseHeaderScroll provides scrollBehavior) {
                    PersonProfileBottomAction(
                        label = "Message",
                        onClick = {},
                        enabled = true,
                        modifier = Modifier.testTag(PROFILE_MESSAGE_ACTION_TAG),
                    )
                }
            }
        }
        val footer = composeRule.onNodeWithTag(PROFILE_MESSAGE_ACTION_TAG)
        val rest = footer.captureToImage().toPixelMap()
        val x = rest.width / 2
        assertEquals("No divider at rest", rest[x, 4], rest[x, 0])
        composeRule.runOnIdle { requireNotNull(scrollState).contentOffset = -40f }
        composeRule.waitForIdle()
        val scrolled = footer.captureToImage().toPixelMap()
        assertEquals("The divider must not resize the viewport", rest.height, scrolled.height)
        assertTrue("The divider should be visible above the action", scrolled[x, 0] != scrolled[x, 4])
        composeRule.runOnIdle { requireNotNull(scrollState).contentOffset = 0f }
        composeRule.waitForIdle()
        val returned = footer.captureToImage().toPixelMap()
        assertEquals(rest.height, returned.height)
        assertEquals("Remove the divider at the top", returned[x, 4], returned[x, 0])
    }

    /** AMOLED profile footer uses a dark borderless fill with WCAG-readable content at rest and while busy (#5351). */
    @Test fun amoledFooterUsesDarkContrastingFillWhileKeepingLightAndDarkDefaults() {
        var amoledRest: ButtonColors? = null
        var amoledBusy: ButtonColors? = null
        var darkDefault: ButtonColors? = null
        var darkActual: ButtonColors? = null
        var lightDefault: ButtonColors? = null
        var lightActual: ButtonColors? = null
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                amoledRest = personProfileBottomActionColors(busy = false)
                amoledBusy = personProfileBottomActionColors(busy = true)
            }
            WhiteNoiseTheme(darkTheme = true, amoled = false) {
                darkDefault = ButtonDefaults.buttonColors()
                darkActual = personProfileBottomActionColors(busy = false)
            }
            WhiteNoiseTheme(darkTheme = false, amoled = false) {
                lightDefault = ButtonDefaults.buttonColors()
                lightActual = personProfileBottomActionColors(busy = false)
            }
        }
        composeRule.waitForIdle()
        val rest = requireNotNull(amoledRest)
        val busy = requireNotNull(amoledBusy)
        assertEquals(AmoledProfileActionContainerColor, rest.containerColor)
        assertTrue("AMOLED fill must be distinguishable from pure black", rest.containerColor != Color.Black)
        assertTrue("AMOLED fill must stay dark rather than solid white", rest.containerColor.luminance() < 0.1f)
        val restContrast = contrastRatio(rest.contentColor.toOpaqueArgb(), rest.containerColor.toOpaqueArgb())
        assertTrue(
            "Resting AMOLED button text/icon must meet WCAG AA (was $restContrast)",
            restContrast >= WCAG_AA_NORMAL_TEXT_CONTRAST,
        )
        assertEquals(AmoledProfileActionContainerColor, busy.disabledContainerColor)
        val busyContrast =
            contrastRatio(busy.disabledContentColor.toOpaqueArgb(), busy.disabledContainerColor.toOpaqueArgb())
        assertTrue(
            "Busy AMOLED button label/spinner must meet WCAG AA (was $busyContrast)",
            busyContrast >= WCAG_AA_NORMAL_TEXT_CONTRAST,
        )
        assertEquals(darkDefault, darkActual)
        assertEquals(lightDefault, lightActual)
    }

    private fun Color.toOpaqueArgb(): Long = toArgb().toLong() and 0xFFFFFFFFL

    private fun renderProfile(): WhiteNoiseAppState {
        val appState =
            UiOtherFixtures.appState(
                app,
                ACTIVE_ACCOUNT_REF,
                accounts = listOf(activeAccount()),
                accountIdHexResolver = { reference -> reference.takeIf { it == TARGET_NPROFILE }?.let { TARGET_HEX } },
            )
        appState.presentProfile(TARGET_NPROFILE)
        composeRule.setUiOtherContent {
            ProfileGroupForegroundCoordinator(
                appState = appState,
                conversationController = null,
                profileGroupForegroundState = ProfileGroupForegroundState(),
                secureWindowEnabled = null,
                profileSecurePolicy = SecureFlagPolicy.Inherit,
                onOpenConversation = { _, _, _ -> },
                onDismissProfile = appState::clearPresentedProfile,
                onClosePicker = {},
            ) { Text(OWNER_SURFACE) }
        }
        composeRule.waitForIdle()
        return appState
    }

    /** Builds the running, locally signing active account summary. */
    private fun activeAccount() = UiOtherFixtures.account(ACTIVE_ACCOUNT_REF, ACTIVE_ACCOUNT_HEX)

    private companion object {
        const val ACTIVE_ACCOUNT_REF = "active"
        const val ACTIVE_ACCOUNT_HEX =
            "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        const val TARGET_HEX =
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val TARGET_NPROFILE = "nprofile-test-alice"
        const val OWNER_SURFACE = "Chat list shell"
    }
}
