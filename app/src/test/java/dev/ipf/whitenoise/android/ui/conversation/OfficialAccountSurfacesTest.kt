package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.OfficialAccounts
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.core.SupportContact
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.NoOpDraftPersistence
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.newchat.FriendsOnMarmotFixtures
import dev.ipf.whitenoise.android.ui.chats.newchat.FriendsOnMarmotPersonRow
import dev.ipf.whitenoise.android.ui.chats.newchat.GroupCreationPersonRow
import dev.ipf.whitenoise.android.ui.chats.newchat.NewMessagePerson
import dev.ipf.whitenoise.android.ui.chats.newchat.NewMessagePersonRow
import dev.ipf.whitenoise.android.ui.chats.newchat.PersonRow
import dev.ipf.whitenoise.android.ui.common.BRAND_IMPERSONATION_BANNER_TAG
import dev.ipf.whitenoise.android.ui.common.OFFICIAL_VERIFIED_BADGE_COMPACT_TAG
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Guard tests for conversation header impersonation warnings, DM-only official chips, and PersonRow scoping. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class OfficialAccountSurfacesTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun openDmHeaderShowsImpersonationBannerForSuspectedBrandImpersonator() {
        val peerHex = "b".repeat(64)
        val appState =
            appStateWithProfile(
                peerHex = peerHex,
                displayName = "White Noise Support",
                nip05 = "help@whitenoise-support.com",
            )
        val controller = openDmController(appState, peerHex)

        composeRule.setContent {
            WhiteNoiseTheme {
                TopBarUnderTest(appState, controller, openDetailsDescription = "Open details")
            }
        }

        composeRule.onNodeWithTag(BRAND_IMPERSONATION_BANNER_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(OFFICIAL_VERIFIED_BADGE_COMPACT_TAG).assertDoesNotExist()
    }

    @Test
    fun openDmHeaderShowsOfficialChipAndNoBannerForOfficialPeer() {
        val officialHex = requireNotNull(OfficialAccounts.canonicalHexKey(SupportContact.NPUB))
        val appState =
            appStateWithProfile(
                peerHex = officialHex,
                displayName = "White Noise Support",
                nip05 = "support@whitenoise.chat",
            )
        val controller = openDmController(appState, officialHex)

        composeRule.setContent {
            WhiteNoiseTheme {
                TopBarUnderTest(appState, controller, openDetailsDescription = "Open details")
            }
        }

        composeRule.onNodeWithTag(OFFICIAL_VERIFIED_BADGE_COMPACT_TAG, useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag(BRAND_IMPERSONATION_BANNER_TAG).assertDoesNotExist()
    }

    @Test
    fun openDmHeaderShowsNeitherBadgeNorBannerForOrdinaryPeer() {
        val peerHex = "c".repeat(64)
        val appState = appStateWithProfile(peerHex = peerHex, displayName = "Alice", nip05 = "alice@example.com")
        val controller = openDmController(appState, peerHex)

        composeRule.setContent {
            WhiteNoiseTheme {
                TopBarUnderTest(appState, controller, openDetailsDescription = "Open details")
            }
        }

        composeRule.onNodeWithTag(OFFICIAL_VERIFIED_BADGE_COMPACT_TAG, useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithTag(BRAND_IMPERSONATION_BANNER_TAG).assertDoesNotExist()
    }

    @Test
    fun namedGroupHeaderDoesNotShowOfficialChipForOfficialMember() {
        val officialHex = requireNotNull(OfficialAccounts.canonicalHexKey(SupportContact.NPUB))
        val otherHex = "d".repeat(64)
        val appState = appStateWithProfile(peerHex = officialHex, displayName = "White Noise Support", nip05 = null)
        val controller = ConversationController(appState, topBarTestGroup(GROUP_ID, adminId = SELF_HEX))
        controller.members =
            listOf(
                AppGroupMemberRecordFfi(SELF_HEX, ACCOUNT_REF, true),
                AppGroupMemberRecordFfi(officialHex, ACCOUNT_REF, false),
                AppGroupMemberRecordFfi(otherHex, ACCOUNT_REF, false),
            )
        controller.membersLoaded = true

        composeRule.setContent {
            WhiteNoiseTheme {
                TopBarUnderTest(appState, controller, openDetailsDescription = "Open details")
            }
        }

        composeRule.onNodeWithTag(OFFICIAL_VERIFIED_BADGE_COMPACT_TAG, useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithTag(BRAND_IMPERSONATION_BANNER_TAG).assertDoesNotExist()
    }

    @Test
    fun personRowRequiresExplicitOfficialAccountAndIgnoresAvatarSeed() {
        val officialHex = requireNotNull(OfficialAccounts.canonicalHexKey(SupportContact.NPUB))
        composeRule.setContent {
            WhiteNoiseTheme {
                PersonRow(
                    title = "Unavailable group",
                    subtitle = null,
                    avatarSeed = officialHex,
                    avatarUrl = null,
                    officialAccount = null,
                )
            }
        }
        composeRule.onNodeWithTag(OFFICIAL_VERIFIED_BADGE_COMPACT_TAG, useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun personRowShowsOfficialChipWhenExplicitOfficialAccountIsSet() {
        val officialHex = requireNotNull(OfficialAccounts.canonicalHexKey(SupportContact.NPUB))
        composeRule.setContent {
            WhiteNoiseTheme {
                PersonRow(
                    title = "White Noise Support",
                    subtitle = null,
                    avatarSeed = officialHex,
                    avatarUrl = null,
                    officialAccount = officialHex,
                )
            }
        }
        composeRule.onNodeWithTag(OFFICIAL_VERIFIED_BADGE_COMPACT_TAG, useUnmergedTree = true).assertIsDisplayed()
    }

    /** Only the official account keeps its badge from selection through group setup. */
    @Test
    fun newGroupKeepsTheOfficialBadgeThroughSetupAndDropsItForAnImpersonator() {
        val hex = requireNotNull(OfficialAccounts.canonicalHexKey(SupportContact.NPUB))
        val account = mutableStateOf(hex)
        val selected = mutableStateOf<Boolean?>(false)
        composeRule.setContent {
            WhiteNoiseTheme {
                val candidate = RecipientSearch.Candidate(account.value, "White Noise Support", SupportContact.NPUB)
                GroupCreationPersonRow(
                    person = NewMessagePerson(candidate, null, null),
                    index = 0,
                    count = 1,
                    selected = selected.value,
                    onClick = if (selected.value != null) ({ selected.value = true }) else null,
                )
            }
        }
        val badge = composeRule.onNodeWithTag(OFFICIAL_VERIFIED_BADGE_COMPACT_TAG, useUnmergedTree = true)
        badge.assertIsDisplayed()
        composeRule.onNodeWithTag("new_group.person.$hex").performClick().assertIsSelected()
        badge.assertIsDisplayed()
        composeRule.runOnIdle { selected.value = null }
        badge.assertIsDisplayed()
        // The name and displayed npub cannot confer a badge when the underlying account changes.
        composeRule.runOnIdle { account.value = "b".repeat(64) }
        badge.assertDoesNotExist()
    }

    /** A key used as the name appears once, and a matching avatar never confers a badge. */
    @Test
    fun keyOnlyRecipientHasOneLabelAndOnlyTheOfficialAccountGetsABadgeInEveryPicker() {
        val hex = requireNotNull(OfficialAccounts.canonicalHexKey(SupportContact.NPUB))
        val account = mutableStateOf(hex)
        val short = IdentityFormatter.short(SupportContact.NPUB, prefix = 10, suffix = 8)
        composeRule.setContent {
            WhiteNoiseTheme {
                val candidate = RecipientSearch.Candidate(account.value, short, SupportContact.NPUB, isFollowing = true)
                val person = NewMessagePerson(candidate, short, null)
                Column {
                    NewMessagePersonRow(person, 0, 1, enabled = true, creating = false, onClick = {}, onLongClick = {})
                    FriendsOnMarmotPersonRow(person, 0, 1, creatingHex = null, FriendsOnMarmotFixtures.actions())
                    GroupCreationPersonRow(person, 0, 1, selected = false, onClick = {})
                }
            }
        }
        composeRule.onAllNodesWithText(short, useUnmergedTree = true).assertCountEquals(3)
        val badges = composeRule.onAllNodesWithTag(OFFICIAL_VERIFIED_BADGE_COMPACT_TAG, useUnmergedTree = true)
        badges.assertCountEquals(3)
        composeRule.runOnIdle { account.value = "c".repeat(64) }
        badges.assertCountEquals(0)
    }

    private fun appStateWithProfile(
        peerHex: String,
        displayName: String,
        nip05: String?,
    ): WhiteNoiseAppState {
        val profile =
            UserProfileMetadataFfi(
                name = displayName,
                displayName = displayName,
                about = null,
                picture = null,
                nip05 = nip05,
                lud16 = null,
            )
        val appState =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(NoOpDraftPersistence),
                accountIdHexResolver = { candidate ->
                    when {
                        candidate.equals(ACCOUNT_REF, ignoreCase = true) -> SELF_HEX
                        candidate.equals(SELF_HEX, ignoreCase = true) -> SELF_HEX
                        candidate.equals(peerHex, ignoreCase = true) -> peerHex
                        else -> null
                    }
                },
                accounts =
                    listOf(
                        AccountSummaryFfi(
                            label = ACCOUNT_REF,
                            accountIdHex = SELF_HEX,
                            localSigning = true,
                            externalSigning = false,
                            signedOut = false,
                            running = true,
                            unlinked = false,
                        ),
                    ),
                activeAccountRef = ACCOUNT_REF,
                profileReader = { id -> if (id.equals(peerHex, ignoreCase = true)) profile else null },
                profileDisplayNameReader = { id -> if (id.equals(peerHex, ignoreCase = true)) displayName else null },
                profileRefreshRequest = {},
            )
        appState.userProfile(peerHex)
        return appState
    }

    private fun openDmController(
        appState: WhiteNoiseAppState,
        peerHex: String,
    ): ConversationController {
        val dmGroup =
            topBarTestGroup(GROUP_ID, adminId = SELF_HEX).copy(
                name = "",
                pendingConfirmation = false,
            )
        val controller = ConversationController(appState, dmGroup)
        controller.members =
            listOf(
                AppGroupMemberRecordFfi(SELF_HEX, ACCOUNT_REF, true),
                AppGroupMemberRecordFfi(peerHex, ACCOUNT_REF, false),
            )
        controller.membersLoaded = true
        return controller
    }

    private companion object {
        const val ACCOUNT_REF = "personal"
        val SELF_HEX = "01" + "00".repeat(31)
        val GROUP_ID = "04" + "00".repeat(31)
    }
}
