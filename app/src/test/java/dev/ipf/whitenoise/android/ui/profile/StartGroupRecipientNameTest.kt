package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.AccountSelectionName
import dev.ipf.whitenoise.android.state.AccountSwitchProfileSeed
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.ui.chats.newchat.NewGroupCreationFlow
import dev.ipf.whitenoise.android.ui.chats.newchat.forSelection
import dev.ipf.whitenoise.android.ui.chats.newchat.restoredRecipients
import dev.ipf.whitenoise.android.ui.chats.newchat.savedRecipient
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.KNOWN
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.OLDER
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.roster
import dev.ipf.whitenoise.android.ui.group.GroupDetailsScreen
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.awaitTextDisplayed
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.share.profile
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Start group can show a sender hint before the profile arrives, but a saved draft cannot claim it as a name. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1000dp-mdpi")
class StartGroupRecipientNameTest {
    @get:Rule val composeRule = createComposeRule()
    private val fixture = DirectChatPeersFixture(stored = emptyMap())
    private var conversation: ConversationController? = null
    private var selected: RecipientSearch.Candidate? = null

    /** Installs a sender name with no stored profile. */
    private fun recordSenderHint() {
        fixture.state.profiles.recordNotificationDisplayNameHint(KNOWN, HINT)
    }

    @After
    fun close() {
        conversation?.onCleared()
        fixture.close()
    }

    /** A profile opened for the sender keeps that hint out of the saved selection. */
    @Test
    fun startingFromAProfileDoesNotSaveTheNotificationName() {
        recordSenderHint()
        show {
            ProfileSheet(
                appState = fixture.state,
                npub = KNOWN,
                onOpenGroup = { _, _ -> },
                onStartGroup = { selected = it },
                onDismiss = {},
            )
        }
        composeRule.onNodeWithTag("person_profile.groups_hub").performScrollTo().performClick()
        composeRule.onNodeWithTag("person_profile.start_group").performScrollTo().performClick()
        assertSavedNameIsFallback()
    }

    /** A refresh while the sheet is open supersedes the original search result for group creation too. */
    @Test
    fun startingAfterARefreshDropsTheOldDirectoryClaims() {
        val state = fixture.state
        state.presentDiscoveredProfile(KNOWN, profile("White Noise"), origin = null)
        val fresh = profile("Alice", name = "Alice")
        state.profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(KNOWN, fresh, "Alice", null))
        val picked = state.profileGroupRecipient(KNOWN, "Alice", KNOWN, AccountSelectionName("Alice"), null)
        assertNull(picked.searchProfile)
        assertEquals("Alice", picked.displayName)
    }

    /** An unchanged, unnamed local record has no newer name to replace the directory warning. */
    @Test
    fun startingFromADiscoveredProfileRetainsItsDirectoryNameAndWarning() {
        val unnamed = profile("").copy(name = null, displayName = null)
        fixture.state.profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(KNOWN, unnamed, null, null))
        checkDirectoryWarning()
    }

    /** Starting a group without a cached record must preserve the same public claims as a direct pick. */
    @Test
    fun startingWithNoCachedProfileRetainsTheSecondaryDirectoryName() {
        assertNull(fixture.state.profiles.cachedUserProfile(KNOWN))
        checkDirectoryWarning()
    }

    /** Only the secondary name matches here. The display name and address give no reason to warn. */
    private fun checkDirectoryWarning() {
        val state = fixture.state
        val discovery = profile("Robin", name = "White Noise")
        val direct = RecipientSearch.Candidate(KNOWN, "Robin", KNOWN, searchProfile = discovery).forSelection(state)
        state.presentDiscoveredProfile(KNOWN, discovery, origin = null)
        startGroupFromDiscoveredProfile()
        composeRule.awaitTextDisplayed("Robin")
        composeRule.awaitTextDisplayed("Unofficial account")
        composeRule.runOnIdle {
            val picked = checkNotNull(selected)
            assertEquals(direct.searchProfile, picked.searchProfile)
            assertEquals(direct.cachedProfileAtSelection, picked.cachedProfileAtSelection)
        }
    }

    /** A cached name still needs the warning from an address available only on the discovered profile. */
    @Test
    fun startingFromANamedProfileRetainsTheDiscoveredAddressWarning() {
        val state = fixture.state
        val cached = profile("Robin")
        val discovered = profile("Older title").copy(nip05 = "support@whitenoise.chat")
        state.profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(KNOWN, cached, "Robin", null))
        state.presentDiscoveredProfile(KNOWN, discovered, origin = null)
        startGroupFromDiscoveredProfile()
        composeRule.awaitTextDisplayed("Robin")
        composeRule.awaitTextDisplayed("Unofficial account")
        composeRule.runOnIdle {
            val picked = checkNotNull(selected)
            assertEquals(cached, picked.cachedProfileAtSelection)
            assertEquals("support@whitenoise.chat", picked.searchProfile?.nip05)
            assertNull(picked.searchProfile?.name)
            assertEquals("Robin", picked.searchProfile?.displayName)
        }
    }

    /** Opens the actual profile actions and hands their selection to the group picker. */
    private fun startGroupFromDiscoveredProfile() {
        val state = fixture.state
        show {
            var recipient by remember { mutableStateOf<RecipientSearch.Candidate?>(null) }
            val initial = recipient
            if (initial == null) {
                ProfileSheet(
                    appState = state,
                    npub = KNOWN,
                    onOpenGroup = { _, _ -> },
                    onStartGroup = {
                        selected = it
                        recipient = it
                    },
                    onDismiss = {},
                )
            } else {
                NewGroupCreationFlow(
                    appState = state,
                    onCreateCompletedOpen = { _, _ -> },
                    onClose = {},
                    onCreateSubmitted = { 0L },
                    onCreateFlowSuperseded = {},
                    initialMembers = listOf(initial),
                    onLeaveWhileCreating = {},
                )
            }
        }
        composeRule.onNodeWithTag("person_profile.groups_hub").performScrollTo().performClick()
        composeRule.onNodeWithTag("person_profile.start_group").performScrollTo().performClick()
    }

    /** A direct chat's Start group action keeps its peer's hint out of the saved selection. */
    @Test
    fun startingFromDirectChatDetailsDoesNotSaveTheNotificationName() {
        recordSenderHint()
        val direct =
            ConversationController(
                appState = fixture.state,
                initialGroup = group(OLDER).copy(name = ""),
                initialMemberSnapshot = GroupMemberSnapshot(roster(KNOWN)),
                accountRefOverride = ACCOUNT_REF,
                groupRosterReader = { _, _ -> error("members are known") },
            ).also { conversation = it }
        show {
            GroupDetailsScreen(
                appState = fixture.state,
                controller = direct,
                onBack = {},
                onLeft = {},
                onStartGroupWithPeer = { selected = it },
            )
        }
        composeRule.onNodeWithTag("chat_info.groups").performScrollTo().performClick()
        composeRule.onNodeWithTag("chat_info.start_group").performScrollTo().performClick()
        assertSavedNameIsFallback()
    }

    private fun show(content: @Composable () -> Unit) = fixture.show(composeRule) { WhiteNoiseTheme { content() } }

    private fun assertSavedNameIsFallback() {
        composeRule.runOnIdle {
            val recipient = checkNotNull(selected)
            assertEquals(KNOWN, recipient.accountIdHex)
            assertEquals(HINT, recipient.displayName)
            val restored = restoredRecipients(savedRecipient(recipient)).single()
            assertEquals(recipient.npub, restored.displayName)
            assertFalse(restored.displayNameIsRealName)
        }
    }

    private companion object {
        const val HINT = "Name from notification"
    }
}
