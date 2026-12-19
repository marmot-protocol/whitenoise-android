package dev.ipf.whitenoise.android.ui.navigation

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h780dp-mdpi")
class ProfileStartGroupNavigationTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val app: Application = ApplicationProvider.getApplicationContext()

    /**
     * Optional frame export that follows the real support, profile and group ownership handoff in one session, using
     * real production owners with controlled local backend data and no relay or signing work.
     */
    @Test
    @Suppress("LongMethod")
    fun captureSupportProfileAndStartGroupOwners() {
        org.junit.Assume.assumeTrue(System.getenv("ANIMATION_CAPTURE_FRAMES") == "1")
        val supportNpub = dev.ipf.whitenoise.android.core.SupportContact.NPUB
        val state =
            UiOtherFixtures.appState(
                app,
                ACTIVE_ACCOUNT_REF,
                accounts = listOf(activeAccount()),
                accountIdHexResolver = { ref -> TARGET_HEX.takeIf { ref == supportNpub } },
            )
        val foreground = ProfileGroupForegroundState()
        composeRule.setUiOtherContent(darkTheme = true, amoled = true, fontScale = 1f) {
            androidx.compose.runtime.CompositionLocalProvider(
                dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled provides true,
            ) {
                ProfileGroupForegroundCoordinator(
                    appState = state,
                    conversationController = null,
                    profileGroupForegroundState = foreground,
                    secureWindowEnabled = null,
                    profileSecurePolicy = SecureFlagPolicy.Inherit,
                    onOpenConversation = { _, _, _ -> },
                    onDismissProfile = state::clearPresentedProfile,
                    onClosePicker = {},
                ) {
                    dev.ipf.whitenoise.android.ui.settings.SupportScreen(
                        appState = state,
                        onBack = {},
                        onOpenSupportChat = {},
                        onRelays = {},
                        loadRelayLists = {
                            dev.ipf.whitenoise.android.ui.settings.relayLists(
                                emptyList(),
                                listOf("wss://inbox.example.com"),
                            )
                        },
                        existingChat = { null },
                    )
                }
            }
        }
        try {
            composeRule.onNodeWithTag("support.start").performScrollTo().assertIsEnabled()
            captureRemainingOwnerFrames("profile-sheet/forward") {
                composeRule.onNodeWithTag("support.start").performClick()
            }
            assertProfileActionVisible(scrollToAction = false)
            captureRemainingOwnerFrames("profile-sheet/reverse") {
                composeRule
                    .onNode(
                        hasContentDescription(app.getString(R.string.back)) and hasAnyAncestor(isDialog()),
                    ).performClick()
            }
            assertProfileOverlayAbsent()
            composeRule.onNodeWithTag("support.start").assertIsDisplayed()
            composeRule.onNodeWithTag("support.start").performClick()
            composeRule.mainClock.advanceTimeBy(500L)
            assertProfileActionVisible(scrollToAction = false)
            captureRemainingOwnerFrames("profile-start-group/forward") {
                composeRule.onNodeWithText(app.getString(R.string.person_start_group)).performClick()
            }
            assertProfileOverlayAbsent()
            composeRule.onNodeWithText(app.getString(R.string.new_group)).assertIsDisplayed()
            composeRule.onNodeWithContentDescription(app.getString(R.string.back)).performClick()
            composeRule.mainClock.advanceTimeBy(500L)
            composeRule.onNodeWithTag("support.start").assertIsDisplayed()
            composeRule.runOnIdle { assertNull(state.pendingProfileNpub) }
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    /** Exports the source frame, then 32 frames after [action], under `build/animation-frames/<name>`. */
    private fun captureRemainingOwnerFrames(
        name: String,
        action: () -> Unit,
    ) {
        check(System.getenv("ANIMATION_CAPTURE_FRAMES") == "1")
        val folder = File("build/animation-frames/$name").apply { mkdirs() }
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
        captureScreenRoboImage(File(folder, "source.png").path)
        action()
        composeRule.runOnIdle {
            androidx.compose.runtime.snapshots.Snapshot
                .sendApplyNotifications()
        }
        // Include dialog composition/startup frames as well as the 340 ms opening clock.
        repeat(32) { frame ->
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
            captureScreenRoboImage(File(folder, "frame-%03d.png".format(frame)).path)
        }
    }

    @Test fun replacementRetainsLaunchContourUntilCloseAndDoesNotReuseItForUnmeasuredEntry() {
        val bounds =
            androidx.compose.ui.geometry
                .Rect(20f, 100f, 340f, 180f)
        val contour =
            dev.ipf.whitenoise.android.ui.settings.SettingsContour(
                bounds,
                androidx.compose.ui.geometry
                    .RoundRect(bounds, 20f, 20f),
                bounds,
                androidx.compose.ui.graphics.Color.White,
                1f,
            )
        val state = ProfileGroupForegroundState()
        state.open(viewedCandidate(), bounds, contour)
        assertEquals(contour, state.launchContour)
        assertEquals(bounds, state.launchOrigin)
        state.close()
        assertEquals(null, state.launchContour)
        assertEquals(null, state.initialMember)
        state.open(viewedCandidate())
        assertEquals(null, state.launchContour)
        assertEquals(null, state.launchOrigin)
    }

    @Test fun shellProfileStartGroupPromotesPickerWithViewedMember() {
        val candidate = viewedCandidate()
        val state = ProfileGroupForegroundState().apply { open(candidate) }
        assertEquals(
            ProfileForegroundRoute.NewGroup(candidate),
            profileForegroundRoute(
                pendingProfileNpub = null,
                startGroupMember = state.initialMember,
                conversationOpen = false,
            ),
        )
    }

    @Test fun conversationProfileStartGroupPromotesPickerAboveConversation() {
        val candidate = viewedCandidate()
        val state = ProfileGroupForegroundState().apply { open(candidate) }
        assertEquals(
            ProfileForegroundRoute.NewGroup(candidate),
            profileForegroundRoute(
                pendingProfileNpub = null,
                startGroupMember = state.initialMember,
                conversationOpen = true,
            ),
        )
    }

    @Test fun closingPickerClearsShellForegroundRoute() {
        val candidate = viewedCandidate()
        val state = ProfileGroupForegroundState().apply { open(candidate) }
        assertEquals(
            ProfileForegroundRoute.NewGroup(candidate),
            profileForegroundRoute(null, state.initialMember, conversationOpen = false),
        )
        state.close()
        assertEquals(
            ProfileForegroundRoute.None,
            profileForegroundRoute(null, state.initialMember, conversationOpen = false),
        )
    }

    @Test fun closingPickerClearsConversationForegroundRoute() {
        val candidate = viewedCandidate()
        val state = ProfileGroupForegroundState().apply { open(candidate) }
        assertEquals(
            ProfileForegroundRoute.NewGroup(candidate),
            profileForegroundRoute(null, state.initialMember, conversationOpen = true),
        )
        state.close()
        assertEquals(
            ProfileForegroundRoute.None,
            profileForegroundRoute(null, state.initialMember, conversationOpen = true),
        )
    }

    @Test fun notificationArmDismissesProfileNewGroupOverlay() {
        val foregroundState = ProfileGroupForegroundState().apply { open(viewedCandidate()) }
        val fixture = profileFixture(CONVERSATION_SURFACE)
        val controller = conversationController(fixture.appState)
        composeRule.setUiOtherContent {
            ProfileGroupForegroundCoordinator(
                appState = fixture.appState,
                conversationController = controller,
                profileGroupForegroundState = foregroundState,
                secureWindowEnabled = null,
                profileSecurePolicy = SecureFlagPolicy.Inherit,
                onOpenConversation = { _, _, _ -> },
                onDismissProfile = fixture.appState::clearPresentedProfile,
                onClosePicker = {},
            ) { Text(fixture.ownerSurface) }
        }
        composeRule.onNodeWithText(app.getString(R.string.new_group)).assertIsDisplayed()
        composeRule.onNodeWithText(fixture.ownerSurface).assertDoesNotExist()
        composeRule.runOnIdle { armShellNotificationRequest(ShellNavigationState(), foregroundState) }
        composeRule.onNodeWithText(fixture.ownerSurface).assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.new_group)).assertDoesNotExist()
    }

    @Test fun profileArmDismissesProfileNewGroupOverlay() {
        val foregroundState = ProfileGroupForegroundState().apply { open(viewedCandidate()) }
        val fixture = profileFixture(SHELL_SURFACE)
        fixture.appState.presentProfile(TARGET_NPROFILE)
        composeRule.setUiOtherContent {
            ProfileGroupForegroundCoordinator(
                appState = fixture.appState,
                conversationController = null,
                profileGroupForegroundState = foregroundState,
                secureWindowEnabled = null,
                profileSecurePolicy = SecureFlagPolicy.Inherit,
                onOpenConversation = { _, _, _ -> },
                onDismissProfile = fixture.appState::clearPresentedProfile,
                onClosePicker = {},
            ) { Text(fixture.ownerSurface) }
        }
        composeRule.onNodeWithText(app.getString(R.string.new_group)).assertIsDisplayed()
        composeRule.onNodeWithText(fixture.ownerSurface).assertDoesNotExist()
        assertProfileOverlayAbsent()
        composeRule.runOnIdle { armShellProfileForeground(ShellNavigationState(), foregroundState) }
        composeRule.waitForIdle()
        assertProfileActionVisible(scrollToAction = false)
        assertOwnerSurfaceVisible(fixture)
        composeRule.onNodeWithText(app.getString(R.string.new_group)).assertDoesNotExist()
    }

    @Test fun profileReplacementWhileNewGroupActive_showsReplacementProfile() {
        val foregroundState = ProfileGroupForegroundState().apply { open(viewedCandidate()) }
        val fixture = replacementProfileFixture()
        fixture.appState.presentProfile(TARGET_NPROFILE)
        composeRule.setUiOtherContent {
            ProfileGroupForegroundCoordinator(
                appState = fixture.appState,
                conversationController = null,
                profileGroupForegroundState = foregroundState,
                secureWindowEnabled = null,
                profileSecurePolicy = SecureFlagPolicy.Inherit,
                onOpenConversation = { _, _, _ -> },
                onDismissProfile = fixture.appState::clearPresentedProfile,
                onClosePicker = {},
            ) { Text(fixture.ownerSurface) }
        }
        composeRule.onNodeWithText(app.getString(R.string.new_group)).assertIsDisplayed()
        assertProfileOverlayAbsent()
        composeRule.runOnIdle {
            armShellProfileForeground(ShellNavigationState(), foregroundState)
            fixture.appState.presentProfile(REPLACEMENT_NPROFILE)
        }
        composeRule.onNodeWithTag("person_profile.groups_hub").assertIsDisplayed()
        composeRule.onAllNodesWithText(fixture.replacementLabel!!).onFirst().assertIsDisplayed()
        composeRule.onNodeWithText(fixture.targetLabel).assertDoesNotExist()
        composeRule.onNodeWithText(app.getString(R.string.new_group)).assertDoesNotExist()
        assertOwnerSurfaceVisible(fixture)
    }

    @Test fun shellProfileHandoffShowsSelectedMemberAndBackClearsOverlays() {
        val fixture = renderProfileHandoff(conversationController = null, ownerSurface = SHELL_SURFACE)
        assertOwnerSurfaceVisible(fixture)
        assertProfileActionVisible(scrollToAction = false)
        startGroupFromProfile()
        assertProfileOverlayAbsent()
        assertOwnerSurfaceAbsent(fixture)
        assertSelectedMemberPicker(fixture)
        closePicker()
        assertNoProfileOrPickerOverlay(fixture)
    }

    @Test fun conversationProfileHandoffRemovesAdminSheetAndBackClearsOverlays() {
        val fixture = profileFixture(CONVERSATION_SURFACE)
        val controller = conversationController(fixture.appState)
        renderProfileHandoff(fixture, controller)
        assertOwnerSurfaceVisible(fixture)
        assertProfileActionVisible(scrollToAction = true)
        composeRule.onNodeWithText(app.getString(R.string.make_admin)).assertExists()
        composeRule.onNodeWithText(app.getString(R.string.remove_from_group)).assertExists()
        startGroupFromProfile()
        assertProfileOverlayAbsent()
        assertOwnerSurfaceAbsent(fixture)
        composeRule.onNodeWithText(app.getString(R.string.make_admin)).assertDoesNotExist()
        composeRule.onNodeWithText(app.getString(R.string.remove_from_group)).assertDoesNotExist()
        assertSelectedMemberPicker(fixture)
        closePicker()
        assertNoProfileOrPickerOverlay(fixture)
    }

    private fun renderProfileHandoff(
        conversationController: ConversationController?,
        ownerSurface: String,
    ): HandoffFixture {
        val fixture = profileFixture(ownerSurface)
        renderProfileHandoff(fixture, conversationController)
        return fixture
    }

    private fun renderProfileHandoff(
        fixture: HandoffFixture,
        conversationController: ConversationController?,
    ) {
        fixture.appState.presentProfile(TARGET_NPROFILE)
        composeRule.setUiOtherContent {
            ProfileGroupForegroundCoordinator(
                appState = fixture.appState,
                conversationController = conversationController,
                profileGroupForegroundState = ProfileGroupForegroundState(),
                secureWindowEnabled = null,
                profileSecurePolicy = SecureFlagPolicy.Inherit,
                onOpenConversation = { _, _, _ -> },
                onDismissProfile = fixture.appState::clearPresentedProfile,
                onClosePicker = {},
            ) { Text(fixture.ownerSurface) }
        }
        composeRule.waitForIdle()
    }

    private fun profileFixture(ownerSurface: String): HandoffFixture {
        val appState =
            UiOtherFixtures.appState(
                app,
                ACTIVE_ACCOUNT_REF,
                accounts = listOf(activeAccount()),
                accountIdHexResolver = { reference -> reference.takeIf { it == TARGET_NPROFILE }?.let { TARGET_HEX } },
            )
        val targetLabel = appState.displayName(TARGET_HEX)
        return HandoffFixture(
            appState = appState,
            candidate = viewedCandidate().copy(displayName = targetLabel, npub = TARGET_NPROFILE),
            targetLabel = targetLabel,
            ownerSurface = ownerSurface,
            replacementLabel = null,
        )
    }

    private fun replacementProfileFixture(): HandoffFixture {
        val appState =
            UiOtherFixtures.appState(
                app,
                ACTIVE_ACCOUNT_REF,
                accounts = listOf(activeAccount()),
                accountIdHexResolver = { reference ->
                    when (reference) {
                        TARGET_NPROFILE -> TARGET_HEX
                        REPLACEMENT_NPROFILE -> REPLACEMENT_HEX
                        else -> null
                    }
                },
            )
        appState.setContactNickname(TARGET_HEX, TARGET_DISPLAY)
        appState.setContactNickname(REPLACEMENT_HEX, REPLACEMENT_DISPLAY)
        return HandoffFixture(
            appState = appState,
            candidate = viewedCandidate().copy(displayName = TARGET_DISPLAY, npub = TARGET_NPROFILE),
            targetLabel = TARGET_DISPLAY,
            ownerSurface = SHELL_SURFACE,
            replacementLabel = REPLACEMENT_DISPLAY,
        )
    }

    private fun conversationController(appState: WhiteNoiseAppState): ConversationController =
        ConversationController(
            appState = appState,
            initialGroup = group(),
            initialMemberSnapshot =
                GroupMemberSnapshot(
                    listOf(member(ACTIVE_ACCOUNT_HEX, local = true), member(TARGET_HEX, local = false)),
                ),
        )

    private fun assertProfileActionVisible(scrollToAction: Boolean) {
        val action = composeRule.onNodeWithTag("person_profile.groups_hub")
        if (scrollToAction) action.performScrollTo()
        action.assertIsDisplayed().assertIsEnabled()
    }

    private fun startGroupFromProfile() {
        composeRule.onNodeWithTag("person_profile.groups_hub").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText(app.getString(R.string.person_start_group)).assertIsEnabled().performClick()
        composeRule.waitForIdle()
    }

    private fun assertSelectedMemberPicker(fixture: HandoffFixture) {
        composeRule.onNodeWithText(app.getString(R.string.new_group)).assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.destination_filter_selected, 1)).assertIsDisplayed()
        composeRule.onAllNodesWithText(fixture.targetLabel).onFirst().assertIsDisplayed()
        composeRule.onNodeWithContentDescription(app.getString(R.string.back)).assertIsEnabled()
    }

    private fun assertProfileOverlayAbsent() {
        composeRule.onNodeWithTag("person_profile.groups_hub").assertDoesNotExist()
        composeRule.onNodeWithText(app.getString(R.string.person_start_group)).assertDoesNotExist()
    }

    private fun assertOwnerSurfaceVisible(fixture: HandoffFixture) {
        composeRule.onNodeWithText(fixture.ownerSurface).assertIsDisplayed()
    }

    private fun assertOwnerSurfaceAbsent(fixture: HandoffFixture) {
        composeRule.onNodeWithText(fixture.ownerSurface).assertDoesNotExist()
    }

    private fun assertNoProfileOrPickerOverlay(fixture: HandoffFixture) {
        assertProfileOverlayAbsent()
        composeRule
            .onNodeWithText(app.resources.getQuantityString(R.plurals.selected_members_count, 1, 1))
            .assertDoesNotExist()
        composeRule.onNodeWithContentDescription(app.getString(R.string.back)).assertDoesNotExist()
        assertOwnerSurfaceVisible(fixture)
        composeRule.runOnIdle { assertNull(fixture.appState.pendingProfileNpub) }
    }

    private fun closePicker() {
        composeRule.onNodeWithContentDescription(app.getString(R.string.back)).performClick()
        composeRule.waitForIdle()
    }

    private fun viewedCandidate() =
        RecipientSearch.Candidate(
            accountIdHex = "a".repeat(64),
            displayName = "Alice",
            npub = "npub1alice",
        )

    private data class HandoffFixture(
        val appState: WhiteNoiseAppState,
        val candidate: RecipientSearch.Candidate,
        val targetLabel: String,
        val ownerSurface: String,
        val replacementLabel: String? = null,
    )

    /** Builds the running, locally signing active account summary. */
    private fun activeAccount() = UiOtherFixtures.account(ACTIVE_ACCOUNT_REF, ACTIVE_ACCOUNT_HEX)

    private fun member(
        accountIdHex: String,
        local: Boolean,
    ) = AppGroupMemberRecordFfi(
        memberIdHex = accountIdHex,
        account = if (local) ACTIVE_ACCOUNT_REF else null,
        local = local,
    )

    private fun group() =
        UiOtherFixtures.groupRecord("group", "nostr-group").copy(
            name = "Test Group",
            admins = listOf(ACTIVE_ACCOUNT_HEX),
            encryptedMedia = encryptedMedia(),
        )

    private fun encryptedMedia() = UiOtherFixtures.encryptedMedia("https://blossom.primal.net")

    private companion object {
        const val ACTIVE_ACCOUNT_REF = "active"
        const val ACTIVE_ACCOUNT_HEX =
            "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        const val TARGET_HEX =
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val TARGET_NPROFILE = "nprofile-test-alice"
        const val TARGET_DISPLAY = "Profile Alice"
        const val REPLACEMENT_DISPLAY = "Profile Bob"
        const val REPLACEMENT_NPROFILE = "nprofile-test-bob"
        const val REPLACEMENT_HEX =
            "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"
        const val SHELL_SURFACE = "Chat list shell"
        const val CONVERSATION_SURFACE = "Active group conversation"
    }
}
