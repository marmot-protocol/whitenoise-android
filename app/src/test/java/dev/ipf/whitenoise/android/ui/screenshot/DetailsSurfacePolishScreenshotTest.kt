package dev.ipf.whitenoise.android.ui.screenshot

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupMlsStateFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppProtocolProfileFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockListSubscriptionInterface
import dev.ipf.marmotkit.GroupEncryptionStatusFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ChatNotifyMode
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.newchat.REVIEW_FIRST_MEMBER_HEX
import dev.ipf.whitenoise.android.ui.chats.newchat.REVIEW_FIRST_MEMBER_NPUB
import dev.ipf.whitenoise.android.ui.chats.newchat.withGroupReviewActorNpub
import dev.ipf.whitenoise.android.ui.common.FollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople
import dev.ipf.whitenoise.android.ui.group.CHAT_ENCRYPTION_FACT_TAG
import dev.ipf.whitenoise.android.ui.group.CHAT_ENCRYPTION_STATUS_TAG
import dev.ipf.whitenoise.android.ui.group.ChatEncryptionStatus
import dev.ipf.whitenoise.android.ui.group.ChatInfoQuickActions
import dev.ipf.whitenoise.android.ui.group.ConversationMuteControl
import dev.ipf.whitenoise.android.ui.group.GROUP_INFO_COPY_MEMBER_LIST_TAG
import dev.ipf.whitenoise.android.ui.group.GroupDetailsScreen
import dev.ipf.whitenoise.android.ui.profile.PROFILE_MESSAGE_ACTION_TAG
import dev.ipf.whitenoise.android.ui.profile.ProfileSheet
import dev.ipf.whitenoise.android.ui.screenshot.ShotsDetailsFixture.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.screenshot.ShotsDetailsFixture.GROUP_HEX
import dev.ipf.whitenoise.android.ui.screenshot.ShotsDetailsFixture.PEER_HEX
import dev.ipf.whitenoise.android.ui.screenshot.ShotsDetailsFixture.PEER_NPUB
import dev.ipf.whitenoise.android.ui.screenshot.ShotsDetailsFixture.SELF_HEX
import dev.ipf.whitenoise.android.ui.screenshot.ShotsDetailsFixture.SELF_NPUB
import dev.ipf.whitenoise.android.ui.screenshot.ShotsDetailsFixture.groupMembers
import dev.ipf.whitenoise.android.ui.screenshot.ShotsDetailsFixture.member
import dev.ipf.whitenoise.android.ui.share.profile
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/** Full-viewport visual contract for the three details surfaces tracked by #1669. */
@Config(qualifiers = "w360dp-h780dp-mdpi")
class DetailsSurfacePolishScreenshotTest : ShotsComposeV2Test() {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test
    @Config(qualifiers = "en-w1080dp-h600dp-mdpi")
    fun groupMemberQuickActionsFitOneRowAtFractionalDensity() {
        assertQuickActionRows(admin = false, fontScale = 1f, expected = listOf(3))
    }

    @Test
    @Config(qualifiers = "en-w1080dp-h600dp-mdpi")
    fun groupAdminQuickActionsFitOneRowAtDefaultTextSize() {
        assertQuickActionRows(admin = true, fontScale = 1f, expected = listOf(4), windowWidthPx = 918)
    }

    @Test
    @Config(qualifiers = "en-w1080dp-h600dp-mdpi")
    fun groupAdminQuickActionsStayBalancedAtFractionalDensity() {
        assertQuickActionRows(admin = true, fontScale = 2f, expected = listOf(2, 2))
    }

    private fun assertQuickActionRows(
        admin: Boolean,
        fontScale: Float,
        expected: List<Int>,
        windowWidthPx: Int = 1080,
    ) {
        val density = Density(2.55f)
        val muteControl =
            ConversationMuteControl(
                appState(),
                GROUP_HEX,
                muted = false,
                mutedUntilMs = null,
                pending = false,
                restoreMode = ChatNotifyMode.ALL,
                dialogOpen = mutableStateOf(false),
                isCurrent = { true },
            )
        composeRule.setContent {
            CompositionLocalProvider(LocalDensity provides density) {
                WhiteNoiseTheme(fontScale = fontScale) {
                    Box(Modifier.width(with(density) { windowWidthPx.toDp() })) {
                        ChatInfoQuickActions(
                            onOpenProfile = null,
                            onAddMembers = if (admin) ({}) else null,
                            addMembersEnabled = true,
                            muteControl = muteControl,
                            disappearingState = "",
                            disappearingEnabled = true,
                            onOpenDisappearing = {},
                            onOpenSearch = {},
                        )
                    }
                }
            }
        }
        assertQuickActionRows(admin, expected)
    }

    private fun assertQuickActionRows(
        admin: Boolean,
        expected: List<Int>,
    ) {
        val actions =
            buildList {
                if (admin) add(R.string.add_member)
                addAll(listOf(R.string.mute, R.string.disappearing, R.string.quick_action_search))
            }
        val buttonTops =
            actions.map { action ->
                val button = composeRule.onNodeWithContentDescription(app.getString(action))
                button.fetchSemanticsNode().boundsInRoot.top
            }
        val rows = buttonTops.groupingBy { it }.eachCount()
        assertEquals(expected, rows.values.toList())
    }

    @Test fun groupAdminLight() {
        renderGroupDetails(group(admin = true), groupMembers(), darkTheme = false)
        assertUnavailableCallsAreAbsent()
        assertQuickActionRows(admin = true, expected = listOf(4))
        composeRule.onRoot().captureRoboImage("src/test/snapshots/group_details_admin_full_light.png")
    }

    @Test fun groupMemberAmoled() =
        captureGroupDetails(
            snapshot = "group_details_member_full_amoled.png",
            group = group(admin = false),
            members = groupMembers(),
            darkTheme = true,
            amoled = true,
        )

    /** The member view on AMOLED black, right to left (Arabic locale), at double font scale. */
    @Test
    @Config(qualifiers = "ar-rSA-w360dp-h1160dp-mdpi")
    fun groupMemberLargeTextRtl() =
        captureGroupDetails(
            snapshot = "group_details_member_large_rtl_amoled.png",
            group = group(admin = false),
            members = groupMembers(),
            darkTheme = true,
            amoled = true,
            fontScale = 2f,
        )

    @Test fun dmDark() =
        captureGroupDetails(
            snapshot = "dm_details_full_dark.png",
            group = dmGroup(),
            members = listOf(member(SELF_HEX, local = true), member(PEER_HEX)),
            darkTheme = true,
        )

    /** The encryption status follows group settings and actions. */
    @Test
    @Config(qualifiers = "w360dp-h900dp-mdpi")
    fun groupQuantumSafeFooterAmoled() =
        captureQuantumSafeFooter(
            "group_details_quantum_safe_footer_amoled",
            group(admin = false),
            groupMembers(),
        )

    /** Direct chats also put the encryption status below their controls. */
    @Test
    @Config(qualifiers = "w360dp-h900dp-mdpi")
    fun dmQuantumSafeFooterAmoled() =
        captureQuantumSafeFooter(
            "dm_details_quantum_safe_footer_amoled",
            dmGroup(),
            listOf(member(SELF_HEX, local = true), member(PEER_HEX)),
        )

    /** Scrolls to the footer and checks that Developer tools precedes it. */
    private fun captureQuantumSafeFooter(
        snapshot: String,
        group: AppGroupRecordFfi,
        members: List<AppGroupMemberRecordFfi>,
    ) {
        val state =
            ShotsDetailsFixture.appState(
                app,
                profileHex = PEER_HEX,
                profile = wiseBeeProfile(),
                runtime = quantumSafeChatRuntime(group.groupIdHex),
            )
        renderGroupDetails(group, members, darkTheme = true, amoled = true, state = state)
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodes(hasTestTag(CHAT_ENCRYPTION_STATUS_TAG)).fetchSemanticsNodes().isNotEmpty()
        }
        val list = composeRule.onNodeWithTag("chat_info.list")
        val scrollRange = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        list.performSemanticsAction(SemanticsActions.ScrollBy) { scroll -> scroll(0f, scrollRange.maxValue()) }
        val footer = composeRule.onNodeWithTag(CHAT_ENCRYPTION_STATUS_TAG).assertIsDisplayed()
        val footerTop = footer.fetchSemanticsNode().boundsInRoot.top
        val developerTools = composeRule.onNodeWithTag("chat_info.developer_tools")
        assertTrue(developerTools.fetchSemanticsNode().boundsInRoot.bottom <= footerTop)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$snapshot.png")
        assertDeveloperToolsAgree(state)
    }

    /** Developer tools gives the footer's answer for the same chat, and only while Developer mode is on. */
    private fun assertDeveloperToolsAgree(state: WhiteNoiseAppState) {
        composeRule.onNodeWithTag("chat_info.developer_tools").performScrollTo().performClick()
        composeRule.onNodeWithTag(GROUP_INFO_COPY_MEMBER_LIST_TAG).assertExists()
        composeRule.onNodeWithTag(CHAT_ENCRYPTION_FACT_TAG).assertDoesNotExist()
        composeRule.runOnIdle { state.updateDeveloperMode(true) }
        val confirmed = hasText(app.getString(ChatEncryptionStatus.QUANTUM_SAFE.titleRes))
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule
                .onAllNodes(hasTestTag(CHAT_ENCRYPTION_FACT_TAG) and confirmed)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
    }

    /** Supplies a chat that MDK reports as created post-quantum, with no ReInit component, to the real overview. */
    private fun quantumSafeChatRuntime(groupId: String): AppMarmotRuntime {
        val mlsState =
            AppGroupMlsStateFfi(
                groupIdHex = groupId,
                protocolProfile = AppProtocolProfileFfi.LEGACY,
                lifecycleState = GroupLifecycleStateFfi.STABLE,
                epoch = 1uL,
                memberCount = 2u,
                unrecoverable = false,
                requiredAppComponents = listOf(0x8011u),
                disbandingEnabled = false,
                disbanding = false,
                disbandingBlockers = emptyList(),
                disbandRequest = null,
                convergenceParked = false,
                encryptionStatus = GroupEncryptionStatusFfi.POST_QUANTUM,
            )
        val marmot =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, args ->
                when (method.name.substringBefore('-')) {
                    "groupMlsState" -> mlsState
                    "toString" -> "Upgraded chat fixture"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    else -> throw UnsupportedOperationException(method.name)
                }
            } as MarmotInterface
        return AppMarmotRuntime("upgraded-chat", marmot)
    }

    @Test fun otherProfileLight() =
        captureProfile(
            snapshot = "profile_sheet_other_full_light.png",
            targetHex = PEER_HEX,
            profile = wiseBeeProfile(about = LONG_BIO),
            darkTheme = false,
        )

    /** Member profile opened from inside a group by an admin puts Group actions first above Contact and Groups. */
    @Test fun otherProfileFromGroupAdminLight() =
        captureProfile(
            snapshot = "profile_sheet_from_group_admin_light.png",
            targetHex = PEER_HEX,
            profile = wiseBeeProfile(),
            darkTheme = false,
            groupContextAdmin = true,
        )

    /** Member profile opened from inside a group by a non-admin shows per-group mute first on AMOLED black. */
    @Test fun otherProfileFromGroupMemberAmoled() =
        captureProfile(
            snapshot = "profile_sheet_from_group_member_amoled.png",
            targetHex = PEER_HEX,
            profile = wiseBeeProfile(),
            darkTheme = true,
            amoled = true,
            groupContextAdmin = false,
        )

    @Test fun ownProfileAmoled() =
        captureProfile(
            snapshot = "profile_sheet_own_full_amoled.png",
            targetHex = SELF_HEX,
            profile =
                ShotsFixtures.userProfile(
                    name = "festive-panda",
                    displayName = "Festive Panda",
                    about = "Your public profile, presented without contact-only actions.",
                ),
            darkTheme = true,
            amoled = true,
        )

    /** A peer without metadata still offers an enabled Message action at double font scale. */
    @Test fun missingProfileLargeFontKeepsMessageAction() =
        captureProfile(
            snapshot = null,
            targetHex = PEER_HEX,
            profile = null,
            darkTheme = false,
            fontScale = 2f,
        )

    /** An unresolved key offers no Message action at double font scale. */
    @Test fun unresolvedProfileLargeFontHidesMessageAction() =
        captureProfile(
            snapshot = null,
            npub = UNRESOLVED_NPUB,
            targetHex = null,
            profile = null,
            darkTheme = false,
            fontScale = 2f,
        )

    /** Group management's reset row and its review, which names the acting account, lead to the local reset. */
    @Test fun groupAdminResetConfirmationLight() {
        val selfProfile = ShotsFixtures.userProfile("Alice")
        val state = appState(SELF_HEX, selfProfile).withGroupReviewActorNpub(SELF_HEX, SELF_NPUB)
        state.presentDiscoveredProfile(SELF_NPUB, selfProfile)
        renderGroupDetails(group(admin = true), groupMembers(), darkTheme = false, state = state)
        composeRule.onNodeWithTag("chat_info.group_management").performScrollTo().performClick()
        val reset = app.getString(R.string.group_reset_action)
        composeRule.onNodeWithText(reset).performScrollTo()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/group_details_reset_row_light.png")
        composeRule.onNodeWithText(reset).performClick()
        composeRule.onNodeWithText(app.getString(R.string.group_reset_dialog_title)).assertIsDisplayed()
        composeRule.onNodeWithTag("group.action.acting_account").assertDoesNotExist()
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/group_details_reset_dialog_light.png")
    }

    /** With every member already an admin, the disabled Transfer administration row keeps the AMOLED outline whole. */
    @Test fun allAdminTransferDisabledAmoled() {
        val members = groupMembers()
        renderGroupDetails(
            group = group(admin = true).copy(admins = members.map { it.memberIdHex }),
            members = members,
            darkTheme = true,
            amoled = true,
        )
        composeRule.onNodeWithTag("chat_info.group_management").performScrollTo().performClick()
        composeRule.onNodeWithTag("chat_info.transfer_admin").performScrollTo().assertIsNotEnabled()
        composeRule
            .onNodeWithTag("chat_info.lifecycle")
            .performScrollTo()
            .captureRoboImage("src/test/snapshots/group_details_all_admin_transfer_amoled.png")
    }

    /** Full-viewport view of the dedicated Group management sub-page for an admin. */
    @Test fun groupManagementAdminLight() {
        captureDetailsSubpage("chat_info.group_management", "group_management_admin_light.png")
    }

    /** Full-viewport view of Group management for a non-admin member (read-only policy without dead chevron). */
    @Test fun groupManagementMemberLight() {
        captureDetailsSubpage("chat_info.group_management", "group_management_member_light.png", admin = false)
    }

    /** A member who cannot edit an active timer still reads its offline risk on the read-only row (#5408). */
    @Test fun groupManagementMemberActiveTimerLight() {
        renderGroupDetails(
            group(admin = false).copy(disappearingMessageSecs = 86_400uL),
            groupMembers(),
            darkTheme = false,
        )
        composeRule.onNodeWithTag("chat_info.group_management").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText(app.getString(R.string.disappearing_offline_notice)).assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/group_management_member_active_timer_light.png")
    }

    /** Full-viewport view of the Layer 2 Chat settings sub-page. */
    @Test fun chatSettingsLight() = captureDetailsSubpage("chat_info.chat_settings", "chat_settings_light.png")

    /** Full-viewport view of Developer tools with developer mode enabled (Transcript, MLS, Push panels inside). */
    @Test fun groupInfoDeveloperLight() {
        val state = appState().apply { updateDeveloperMode(true) }
        captureDetailsSubpage("chat_info.developer_tools", "group_info_developer_light.png", state = state)
    }

    /** Scrolled bottom of User Profile showing Layer 1 primary card and isolated Safety card above Message. */
    @Test fun otherProfileBottomLight() {
        captureProfile(snapshot = null, targetHex = PEER_HEX, profile = wiseBeeProfile(), darkTheme = false)
        composeRule.onNodeWithTag("person_profile.safety").performScrollTo()
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/profile_sheet_other_bottom_light.png")
    }

    /** Layer 2 Contact settings sub-screen opened from User Profile. */
    @Test fun profileContactSettingsLight() {
        captureProfileSubpage("person_profile.contact_settings", "profile_contact_settings_light.png")
    }

    /** Layer 2 Groups sub-screen opened from User Profile. */
    @Test fun profileGroupsHubLight() {
        captureProfileSubpage("person_profile.groups_hub", "profile_groups_hub_light.png")
    }

    /** Full uncut vertical capture of Layer 1 Group Details so the entire screen is visible in one frame. */
    @Test
    @Config(qualifiers = "w360dp-h920dp-mdpi")
    fun groupAdminFullVerticalLight() {
        renderGroupDetails(group(admin = true), groupMembers(), darkTheme = false)
        assertUnavailableCallsAreAbsent()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/group_details_admin_vertical_light.png")
    }

    @Test fun transferAdminPickerLight() = captureTransferAdmin("transfer_admin_picker_light.png")

    private fun captureTransferAdmin(snapshot: String) {
        val namedMember = "Trail guide"
        val state =
            appState(PEER_HEX, profile(namedMember))
                .withGroupReviewActorNpub(PEER_HEX, PEER_NPUB)
                .withGroupReviewActorNpub(REVIEW_FIRST_MEMBER_HEX, REVIEW_FIRST_MEMBER_NPUB)
        renderGroupDetails(
            group = group(admin = true),
            members = listOf(member(SELF_HEX, local = true), member(PEER_HEX), member(REVIEW_FIRST_MEMBER_HEX)),
            darkTheme = false,
            state = state,
        )
        composeRule.onNodeWithTag("chat_info.group_management").performScrollTo().performClick()
        composeRule.onNodeWithTag("chat_info.transfer_admin").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodes(hasText(namedMember)).fetchSemanticsNodes().isNotEmpty()
        }
        val unnamedKey = IdentityFormatter.short(REVIEW_FIRST_MEMBER_NPUB, prefix = 10, suffix = 8)
        composeRule.onNodeWithText(unnamedKey).assertIsDisplayed()
        composeRule.onNode(isDialog()).assertIsDisplayed().captureRoboImage("src/test/snapshots/$snapshot")
    }

    /** Renders the details screen and records the full viewport once every asynchronous row settled. */
    private fun captureGroupDetails(
        snapshot: String,
        group: AppGroupRecordFfi,
        members: List<AppGroupMemberRecordFfi>,
        darkTheme: Boolean,
        amoled: Boolean = false,
        fontScale: Float = 1f,
    ) {
        renderGroupDetails(group, members, darkTheme, amoled, fontScale = fontScale)
        assertUnavailableCallsAreAbsent()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$snapshot")
    }

    /**
     * Composes the details screen for [group]. Without a native runtime the attachment index cannot be read, so
     * Shared in chat falls back to every category rather than hiding attachments older than the loaded chat.
     */
    private fun renderGroupDetails(
        group: AppGroupRecordFfi,
        members: List<AppGroupMemberRecordFfi>,
        darkTheme: Boolean,
        amoled: Boolean = false,
        state: WhiteNoiseAppState = appState(),
        fontScale: Float = 1f,
    ) {
        val controller =
            ConversationController(
                appState = state,
                initialGroup = group,
                initialMemberSnapshot = GroupMemberSnapshot(members),
            )
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = darkTheme, amoled = amoled, fontScale = fontScale) {
                GroupDetailsScreen(
                    appState = state,
                    controller = controller,
                    onBack = {},
                    onLeft = {},
                    onOpenSearch = {},
                )
            }
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule
                .onAllNodesWithText(app.getString(R.string.shared_content_in_chat))
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        composeRule.waitForIdle()
    }

    /** Renders the profile sheet, asserts its Message action and records [snapshot] when set. */
    private fun captureProfile(
        snapshot: String?,
        targetHex: String?,
        profile: UserProfileMetadataFfi?,
        darkTheme: Boolean,
        amoled: Boolean = false,
        fontScale: Float = 1f,
        npub: String = if (targetHex == SELF_HEX) SELF_NPUB else PEER_NPUB,
        groupContextAdmin: Boolean? = null,
    ) {
        val appState = appState(profileHex = targetHex, profile = profile)
        appState.presentDiscoveredProfile(npub, profile)
        val blockSnapshot = BlockListSnapshotFfi(1uL, emptyList())
        appState.runtimeMirrors.blocks.bind(ACCOUNT_REF) {
            object : BlockListSubscriptionInterface {
                override fun snapshot(): BlockListSnapshotFfi = blockSnapshot

                override suspend fun next(): BlockListSnapshotFfi? = null
            }
        }
        appState.runtimeMirrors.blocks.install(blockSnapshot)
        val followed =
            FollowedPeople.of(
                follows = emptyList(),
                ownAccountIdHex = SELF_HEX,
                accountRef = ACCOUNT_REF,
                relationshipRevision = appState.relationshipRevision,
            )
        val groupController =
            groupContextAdmin?.let { isAdmin ->
                ConversationController(
                    appState = appState,
                    initialGroup = group(admin = isAdmin),
                    initialMemberSnapshot = GroupMemberSnapshot(groupMembers()),
                )
            }
        composeRule.setContent {
            CompositionLocalProvider(LocalFollowedPeople provides followed) {
                WhiteNoiseTheme(darkTheme = darkTheme, amoled = amoled, fontScale = fontScale) {
                    ProfileSheet(
                        appState = appState,
                        npub = npub,
                        onOpenGroup = { _, _ -> },
                        onStartGroup = {},
                        onDismiss = {},
                        adminController = groupController,
                    )
                }
            }
        }
        composeRule.waitForIdle()
        assertUnavailableCallsAreAbsent()
        if (targetHex == null || targetHex == SELF_HEX) {
            composeRule.onNodeWithTag(PROFILE_MESSAGE_ACTION_TAG).assertDoesNotExist()
        } else {
            composeRule.onNodeWithTag(PROFILE_MESSAGE_ACTION_TAG).assertIsDisplayed()
            composeRule
                .onNode(hasClickAction() and hasAnyAncestor(hasTestTag(PROFILE_MESSAGE_ACTION_TAG)))
                .assertIsEnabled()
        }
        if (snapshot != null) composeRule.onRoot().captureRoboImage("src/test/snapshots/$snapshot")
    }

    private fun assertUnavailableCallsAreAbsent() {
        composeRule.onNodeWithText(app.getString(R.string.quick_action_audio)).assertDoesNotExist()
        composeRule.onNodeWithText(app.getString(R.string.quick_action_video)).assertDoesNotExist()
    }

    private fun captureDetailsSubpage(
        rowTag: String,
        snapshot: String,
        admin: Boolean = true,
        state: WhiteNoiseAppState = appState(),
    ) {
        renderGroupDetails(group(admin), groupMembers(), darkTheme = false, state = state)
        composeRule.onNodeWithTag(rowTag).performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$snapshot")
    }

    private fun captureProfileSubpage(
        rowTag: String,
        snapshot: String,
    ) {
        captureProfile(snapshot = null, targetHex = PEER_HEX, profile = wiseBeeProfile(), darkTheme = false)
        composeRule.onNodeWithTag(rowTag).performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$snapshot")
    }

    private fun wiseBeeProfile(about: String = "Trail runner and weekend organizer.") =
        ShotsFixtures.userProfile(
            name = "wise-bee",
            displayName = "Wise Bee",
            about = about,
            lud16 = "wisebee@example.com",
        )

    private fun appState(
        profileHex: String? = null,
        profile: UserProfileMetadataFfi? = null,
    ): WhiteNoiseAppState = ShotsDetailsFixture.appState(app, profileHex = profileHex, profile = profile)

    private fun group(admin: Boolean) = ShotsDetailsFixture.group(admin, blobBaseUrl = "https://blossom.primal.net")

    private fun dmGroup() =
        ShotsFixtures
            .group(
                groupIdHex = DM_HEX,
                name = "",
                admins = listOf(SELF_HEX),
                nostrGroupIdHex = "nostr-$DM_HEX",
                encryptedMedia = ShotsFixtures.encryptedMedia("https://blossom.primal.net"),
            ).copy(
                endpoint = "endpoint",
                relays = listOf("wss://relay.example.com"),
            )

    private companion object {
        const val UNRESOLVED_NPUB = "npub1unresolvedprofile"
        const val DM_HEX = "dm-a"
        const val LONG_BIO =
            "Product designer, trail runner, and community organizer. " +
                "Usually sharing field notes, accessibility ideas, and plans for the next group meetup."
    }
}
