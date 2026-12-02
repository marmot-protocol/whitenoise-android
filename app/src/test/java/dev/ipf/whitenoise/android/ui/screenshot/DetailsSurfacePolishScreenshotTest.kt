package dev.ipf.whitenoise.android.ui.screenshot

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.AppGroupEncryptedMediaComponentFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppProtocolProfileFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.ChatNotifyMode
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.newchat.REVIEW_FIRST_MEMBER_HEX
import dev.ipf.whitenoise.android.ui.chats.newchat.REVIEW_FIRST_MEMBER_NPUB
import dev.ipf.whitenoise.android.ui.chats.newchat.withGroupReviewActorNpub
import dev.ipf.whitenoise.android.ui.group.ChatInfoQuickActions
import dev.ipf.whitenoise.android.ui.group.ConversationMuteControl
import dev.ipf.whitenoise.android.ui.group.GroupDetailsScreen
import dev.ipf.whitenoise.android.ui.profile.PROFILE_MESSAGE_ACTION_TAG
import dev.ipf.whitenoise.android.ui.profile.ProfileSheet
import dev.ipf.whitenoise.android.ui.share.profile
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Full-viewport visual contract for the three details surfaces tracked by #1669. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class DetailsSurfacePolishScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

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

    @Test
    fun groupAdminLight() {
        renderGroupDetails(group(admin = true), groupMembers(), darkTheme = false)
        assertUnavailableCallsAreAbsent()
        assertQuickActionRows(admin = true, expected = listOf(4))
        composeRule.onRoot().captureRoboImage("src/test/snapshots/group_details_admin_full_light.png")
    }

    @Test
    fun groupMemberAmoled() =
        captureGroupDetails(
            snapshot = "group_details_member_full_amoled.png",
            group = group(admin = false),
            members = groupMembers(),
            darkTheme = true,
            amoled = true,
        )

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

    @Test
    fun dmDark() =
        captureGroupDetails(
            snapshot = "dm_details_full_dark.png",
            group = dmGroup(),
            members = listOf(member(SELF_HEX, local = true), member(PEER_HEX)),
            darkTheme = true,
        )

    @Test
    @Config(qualifiers = "ar-rSA-w360dp-h1160dp-mdpi")
    fun dmLargeTextRtl() =
        captureGroupDetails(
            snapshot = "dm_details_large_rtl_dark.png",
            group = dmGroup(),
            members = listOf(member(SELF_HEX, local = true), member(PEER_HEX)),
            darkTheme = true,
            fontScale = 2f,
        )

    @Test
    fun otherProfileLight() =
        captureProfile(
            snapshot = "profile_sheet_other_full_light.png",
            targetHex = PEER_HEX,
            profile =
                UserProfileMetadataFfi(
                    name = "wise-bee",
                    displayName = "Wise Bee",
                    about = LONG_BIO,
                    picture = null,
                    banner = null,
                    nip05 = null,
                    lud16 = "wisebee@example.com",
                ),
            darkTheme = false,
        )

    @Test
    fun ownProfileAmoled() =
        captureProfile(
            snapshot = "profile_sheet_own_full_amoled.png",
            targetHex = SELF_HEX,
            profile =
                UserProfileMetadataFfi(
                    name = "festive-panda",
                    displayName = "Festive Panda",
                    about = "Your public profile, presented without contact-only actions.",
                    picture = null,
                    banner = null,
                    nip05 = null,
                    lud16 = null,
                ),
            darkTheme = true,
            amoled = true,
        )

    @Test
    fun missingProfileLargeFontDark() =
        captureProfile(
            snapshot = "profile_sheet_missing_full_large_dark.png",
            targetHex = PEER_HEX,
            profile = null,
            darkTheme = true,
            fontScale = 2f,
        )

    @Test
    fun unresolvedProfileLargeFontDark() =
        captureProfile(
            snapshot = "profile_sheet_unresolved_full_large_dark.png",
            npub = UNRESOLVED_NPUB,
            targetHex = null,
            profile = null,
            darkTheme = true,
            fontScale = 2f,
        )

    /** The danger zone's reset row and its review, which names the acting account, lead to the local reset. */
    @Test
    fun groupAdminResetConfirmationLight() {
        val selfProfile = UserProfileMetadataFfi("Alice", "Alice", null, null, null, null, null)
        val state = appState(SELF_HEX, selfProfile).withGroupReviewActorNpub(SELF_HEX, SELF_NPUB)
        state.presentDiscoveredProfile(SELF_NPUB, selfProfile)
        renderGroupDetails(
            group = group(admin = true),
            members = groupMembers(),
            darkTheme = false,
            state = state,
        )
        val reset = app.getString(R.string.group_reset_action)
        composeRule.onNodeWithText(reset).performScrollTo()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/group_details_reset_row_light.png")
        composeRule.onNodeWithText(reset).performClick()
        composeRule.onNodeWithText(app.getString(R.string.group_reset_dialog_title)).assertIsDisplayed()
        composeRule.onNodeWithTag("group.action.acting_account").assertIsDisplayed()
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/group_details_reset_dialog_light.png")
    }

    /** With every member already an admin, the disabled Transfer administration row keeps the AMOLED outline whole. */
    @Test
    fun allAdminTransferDisabledAmoled() {
        val members = groupMembers()
        renderGroupDetails(
            group = group(admin = true).copy(admins = members.map { it.memberIdHex }),
            members = members,
            darkTheme = true,
            amoled = true,
        )
        composeRule.onNodeWithTag("chat_info.transfer_admin").performScrollTo().assertIsNotEnabled()
        composeRule
            .onNodeWithTag("chat_info.lifecycle")
            .performScrollTo()
            .captureRoboImage("src/test/snapshots/group_details_all_admin_transfer_amoled.png")
    }

    @Test
    fun transferAdminPickerLight() = captureTransferAdmin("transfer_admin_picker_light.png")

    @Test
    fun transferAdminLargeRtl() = captureTransferAdmin("transfer_admin_picker_large_rtl_amoled.png", largeRtl = true)

    private fun captureTransferAdmin(
        snapshot: String,
        largeRtl: Boolean = false,
    ) {
        val namedMember = "Trail guide"
        val state =
            appState(PEER_HEX, profile(namedMember))
                .withGroupReviewActorNpub(PEER_HEX, PEER_NPUB)
                .withGroupReviewActorNpub(REVIEW_FIRST_MEMBER_HEX, REVIEW_FIRST_MEMBER_NPUB)
        renderGroupDetails(
            group = group(admin = true),
            members = listOf(member(SELF_HEX, local = true), member(PEER_HEX), member(REVIEW_FIRST_MEMBER_HEX)),
            darkTheme = largeRtl,
            amoled = largeRtl,
            state = state,
            fontScale = if (largeRtl) 2f else 1f,
            layoutDirection = LayoutDirection.Rtl.takeIf { largeRtl },
        )
        composeRule.onNodeWithTag("chat_info.transfer_admin").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodes(hasText(namedMember)).fetchSemanticsNodes().isNotEmpty()
        }
        val unnamedKey = IdentityFormatter.short(REVIEW_FIRST_MEMBER_NPUB, prefix = 10, suffix = 8)
        composeRule.onNodeWithText(unnamedKey).assertIsDisplayed()
        composeRule.onNode(isDialog()).assertIsDisplayed().captureRoboImage("src/test/snapshots/$snapshot")
    }

    /** Renders the details screen and records the full viewport once every asynchronous row settled. */
    @Suppress("LongParameterList") // Capture each variant with its explicit accessibility and theme settings.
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
    @Suppress("LongParameterList") // Keep screen data and display settings clear at each call site.
    private fun renderGroupDetails(
        group: AppGroupRecordFfi,
        members: List<AppGroupMemberRecordFfi>,
        darkTheme: Boolean,
        amoled: Boolean = false,
        state: WhiteNoiseAppState = appState(),
        fontScale: Float = 1f,
        layoutDirection: LayoutDirection? = null,
    ) {
        val controller =
            ConversationController(
                appState = state,
                initialGroup = group,
                initialMemberSnapshot = GroupMemberSnapshot(members),
            )

        composeRule.setContent {
            val direction = layoutDirection ?: LocalLayoutDirection.current
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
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
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule
                .onAllNodesWithText(app.getString(R.string.shared_content_in_chat))
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        composeRule.waitForIdle()
    }

    /** Captures profile. */
    private fun captureProfile(
        snapshot: String,
        targetHex: String?,
        profile: UserProfileMetadataFfi?,
        darkTheme: Boolean,
        amoled: Boolean = false,
        fontScale: Float = 1f,
        npub: String = if (targetHex == SELF_HEX) SELF_NPUB else PEER_NPUB,
    ) {
        val appState = appState(profileHex = targetHex, profile = profile)
        appState.presentDiscoveredProfile(npub, profile)

        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = darkTheme, amoled = amoled, fontScale = fontScale) {
                ProfileSheet(
                    appState = appState,
                    npub = npub,
                    onOpenGroup = { _, _ -> },
                    onStartGroup = {},
                    onDismiss = {},
                )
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
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$snapshot")
    }

    private fun assertUnavailableCallsAreAbsent() {
        composeRule.onNodeWithText(app.getString(R.string.quick_action_audio)).assertDoesNotExist()
        composeRule.onNodeWithText(app.getString(R.string.quick_action_video)).assertDoesNotExist()
    }

    private fun appState(
        profileHex: String? = null,
        profile: UserProfileMetadataFfi? = null,
    ): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = app,
            draftStore = DraftStore(EmptyDraftPersistence),
            accountIdHexResolver = { reference ->
                when {
                    reference.equals(SELF_HEX, ignoreCase = true) || reference == SELF_NPUB -> SELF_HEX
                    profileHex != null &&
                        (reference.equals(profileHex, ignoreCase = true) || reference == PEER_NPUB) -> profileHex
                    else -> null
                }
            },
            accounts = listOf(account()),
            activeAccountRef = ACCOUNT_REF,
            profileReader = { accountIdHex -> profile.takeIf { accountIdHex == profileHex } },
            profileDisplayNameReader = { accountIdHex ->
                if (accountIdHex != profileHex) null else profile?.displayName ?: PEER_SHORT_NPUB
            },
        )

    /** Builds the running local-signing self account summary. */
    private fun account() =
        AccountSummaryFfi(
            label = ACCOUNT_REF,
            accountIdHex = SELF_HEX,
            localSigning = true,
            externalSigning = false,
            signedOut = false,
            running = true,
            unlinked = false,
        )

    private fun group(admin: Boolean) =
        AppGroupRecordFfi(
            selfMembership = SelfMembershipFfi.MEMBER,
            groupIdHex = GROUP_HEX,
            protocolProfile = AppProtocolProfileFfi.LEGACY,
            profilePresent = false,
            endpoint = "endpoint",
            name = "Weekend hikers",
            description = "Plans, trail conditions, carpools, and photos for the next weekend hike.",
            admins = if (admin) listOf(SELF_HEX) else listOf(PEER_HEX),
            relays = listOf("wss://relay.example.com"),
            nostrGroupIdHex = "nostr-$GROUP_HEX",
            avatarUrl = null,
            avatarDim = null,
            avatarThumbhash = null,
            imageHashHex = null,
            encryptedMedia = encryptedMedia(),
            archived = false,
            pendingConfirmation = false,
            unrecoverable = false,
            welcomerAccountIdHex = null,
            viaWelcomeMessageIdHex = null,
            disappearingMessageSecs = 0uL,
            leaveRequestPending = false,
            leaveRequestedAtMs = null,
            leaveBlocked = false,
            disbanding = false,
            disbanded = false,
            disbandRequest = null,
        )

    private fun dmGroup() =
        AppGroupRecordFfi(
            selfMembership = SelfMembershipFfi.MEMBER,
            groupIdHex = DM_HEX,
            protocolProfile = AppProtocolProfileFfi.LEGACY,
            profilePresent = false,
            endpoint = "endpoint",
            name = "",
            description = "",
            admins = listOf(SELF_HEX),
            relays = listOf("wss://relay.example.com"),
            nostrGroupIdHex = "nostr-$DM_HEX",
            avatarUrl = null,
            avatarDim = null,
            avatarThumbhash = null,
            imageHashHex = null,
            encryptedMedia = encryptedMedia(),
            archived = false,
            pendingConfirmation = false,
            unrecoverable = false,
            welcomerAccountIdHex = null,
            viaWelcomeMessageIdHex = null,
            disappearingMessageSecs = 0uL,
            leaveRequestPending = false,
            leaveRequestedAtMs = null,
            leaveBlocked = false,
            disbanding = false,
            disbanded = false,
            disbandRequest = null,
        )

    private fun groupMembers(): List<AppGroupMemberRecordFfi> =
        listOf(
            member(SELF_HEX, local = true),
            member(PEER_HEX),
            member("b".repeat(64)),
            member("c".repeat(64)),
            member("d".repeat(64)),
            member("e".repeat(64)),
        )

    private fun member(
        memberId: String,
        local: Boolean = false,
    ) = AppGroupMemberRecordFfi(
        memberIdHex = memberId,
        account = if (local) ACCOUNT_REF else null,
        local = local,
    )

    private fun encryptedMedia() =
        AppGroupEncryptedMediaComponentFfi(
            componentId = 0x8008u,
            component = "marmot.group.encrypted-media.v1",
            required = true,
            version = EncryptedMediaVersionFfi.V1,
            mediaFormat = "encrypted-media-v1",
            allowedLocatorKinds = listOf("blossom-v1"),
            defaultBlobEndpoints =
                listOf(
                    AppBlobEndpointFfi(
                        locatorKind = "blossom-v1",
                        baseUrl = "https://blossom.primal.net",
                    ),
                ),
        )

    private object EmptyDraftPersistence : DraftPersistence {
        override fun read(): Map<String, String> = emptyMap()

        override fun write(
            key: String,
            value: String?,
        ) = Unit
    }

    private companion object {
        const val ACCOUNT_REF = "account-a"
        const val SELF_HEX = "1111111111111111111111111111111111111111111111111111111111111111"
        const val SELF_NPUB = "npub1zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg3zygse4sl3h"
        const val PEER_HEX = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val PEER_NPUB = "npub1424242424242424242424242424242424242424242424242424qamrcaj"
        const val UNRESOLVED_NPUB = "npub1unresolvedprofile"
        const val PEER_SHORT_NPUB = "npub14242424...4qamrcaj"
        const val GROUP_HEX = "group-a"
        const val DM_HEX = "dm-a"
        const val LONG_BIO =
            "Product designer, trail runner, and community organizer. " +
                "Usually sharing field notes, accessibility ideas, and plans for the next group meetup."
    }
}
