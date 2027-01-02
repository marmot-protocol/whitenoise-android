package dev.ipf.whitenoise.android.ui.common

import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performTouchInput
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.core.canonicalNpubFromHex
import dev.ipf.whitenoise.android.state.AccountSwitchProfileSeed
import dev.ipf.whitenoise.android.ui.chats.newchat.ContactPickerScreen
import dev.ipf.whitenoise.android.ui.chats.newchat.MemberReviewGroup
import dev.ipf.whitenoise.android.ui.chats.newchat.NewGroupCreationFlow
import dev.ipf.whitenoise.android.ui.chats.newchat.NewGroupRecipientPickerScreen
import dev.ipf.whitenoise.android.ui.chats.newchat.forSelection
import dev.ipf.whitenoise.android.ui.chats.newchat.recipientSelectionSaver
import dev.ipf.whitenoise.android.ui.chats.newchat.resolvedRecipient
import dev.ipf.whitenoise.android.ui.chats.newchat.selectedMemberDisplayName
import dev.ipf.whitenoise.android.ui.chats.newchat.withObservedClaims
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.STRANGER
import dev.ipf.whitenoise.android.ui.share.profile
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1000dp-mdpi")
class SelectedRecipientPublicationRestoreTest {
    @get:Rule val composeRule = createComposeRule()
    private val fixture = DirectChatPeersFixture(stored = emptyMap(), cold = true)
    private val profiles = fixture.state.profiles

    @After
    fun close() = fixture.close()

    /** A later clear and cache eviction cannot bring the original directory claims back into a restored picker. */
    @Test
    fun addMembersDoesNotRestoreDirectoryClaimsAfterANameChangesAndClears() {
        val unnamed = unnamedProfile()
        val npub = checkNotNull(canonicalNpubFromHex(STRANGER))
        var initial: RecipientSearch.Candidate? =
            directorySelection("White Noise", "support@whitenoise.chat").copy(npub = npub)
        val restoration = StateRestorationTester(composeRule)
        fixture.show(restoration::setContent) {
            WhiteNoiseTheme { fixture.SavedAddMembers(initial) }
        }
        awaitCount("White Noise", 1)
        composeRule.runOnIdle { initial = null }
        restoration.emulateSavedInstanceStateRestore()
        awaitCount("Unofficial account", 1)

        composeRule.runOnIdle { publish("Updated name") }
        awaitCount("Updated name", 1)
        awaitCount("Unofficial account", 0)
        composeRule.runOnIdle {
            profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(STRANGER, unnamed, null, null))
            evictProfile()
        }
        awaitCount("White Noise", 0)
        awaitCount("Unofficial account", 0)
        restoration.emulateSavedInstanceStateRestore()
        awaitCount("White Noise", 0)
        awaitCount("Unofficial account", 0)
        val selectedRow = isSelected() and SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick)
        composeRule.onNode(selectedRow).performTouchInput { longClick() }
        composeRule.runOnIdle {
            assertEquals(npub, fixture.state.pendingProfileNpub)
            assertNull(fixture.state.pendingProfileMetadata?.name)
            assertNull(fixture.state.pendingProfileMetadata?.displayName)
            assertNull(fixture.state.pendingProfileMetadata?.nip05)
        }
    }

    /** A successful name-only read reaches warnings and survives both cache eviction and state restoration. */
    @Test
    fun newGroupRetainsANameOnlyPublicationInTheWarningAndSavedSelection() {
        publish("Alice")
        var initial: RecipientSearch.Candidate? = fixture.state.resolvedRecipient(STRANGER)
        val restoration = StateRestorationTester(composeRule)
        fixture.show(restoration::setContent) {
            WhiteNoiseTheme { fixture.NewGroup(initial) }
        }
        awaitCount("Alice", 1)

        composeRule.runOnIdle {
            evictProfile()
            profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(STRANGER, null, "White Noise", null))
            evictProfile()
        }
        awaitCount("White Noise", 1)
        awaitCount("Unofficial account", 1)
        composeRule.runOnIdle { initial = null }
        restoration.emulateSavedInstanceStateRestore()
        awaitCount("White Noise", 1)
        awaitCount("Unofficial account", 1)
    }

    /** Removing a public name should reveal the generated label instead of a public key. */
    @Test
    fun clearingTheSelectedNameUsesTheGeneratedPseudonym() {
        publish("Alice")
        val original = directorySelection("Alice")
        val updated = original.withObservedClaims(unnamedProfile())
        profiles.defaultPseudonyms.putIfCurrent(STRANGER, "Gentle Heron") { true }
        assertEquals("Gentle Heron", selectedMemberDisplayName(updated, fixture.state, live = null))
    }

    /** A name alone cannot disprove the directory address that prompts a brand warning. */
    @Test
    fun aNameOnlyReadPreservesTheSelectedDirectoryAddress() {
        val picked = mutableStateListOf(directorySelection("Alice", "support@whitenoise.chat"))
        fixture.show(composeRule) {
            WhiteNoiseTheme { NewGroupRecipientPickerScreen(fixture.state, picked, {}, {}) }
        }
        awaitCount("Unofficial account", 1)
        composeRule.runOnIdle {
            profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(STRANGER, null, "Ally", null))
        }
        awaitCount("Ally", 1)
        awaitCount("Unofficial account", 1)
        composeRule.runOnIdle { assertEquals("support@whitenoise.chat", picked.single().searchProfile?.nip05) }
    }

    private fun unnamedProfile(): UserProfileMetadataFfi {
        val unnamed = profile("").copy(displayName = null, name = null)
        profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(STRANGER, unnamed, null, null))
        return unnamed
    }

    private fun directorySelection(
        name: String,
        address: String? = null,
    ) = RecipientSearch
        .Candidate(
            STRANGER,
            name,
            STRANGER,
            searchProfile = profile(name, name = name).copy(nip05 = address),
        ).forSelection(fixture.state)

    private fun publish(name: String) {
        val metadata = profile(name, name = name)
        profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(STRANGER, metadata, name, null))
    }

    private fun evictProfile() = fixture.evictWarningProfile()

    private fun awaitCount(
        text: String,
        count: Int,
    ) = composeRule.awaitWarningTextCount(text, count)
}

@Composable
internal fun DirectChatPeersFixture.NewGroup(initial: RecipientSearch.Candidate?) {
    NewGroupCreationFlow(
        state,
        onCreateCompletedOpen = { _, _ -> },
        onClose = {},
        onCreateSubmitted = { 0L },
        onCreateFlowSuperseded = {},
        initialMembers = listOfNotNull(initial),
        onLeaveWhileCreating = {},
    )
}

@Composable
internal fun DirectChatPeersFixture.SavedAddMembers(initial: RecipientSearch.Candidate?) {
    val published = remember { mutableStateOf(emptyMap<String, UserProfileMetadataFfi>()) }
    val selected =
        rememberSaveable(saver = recipientSelectionSaver { published.value }) {
            mutableStateListOf<RecipientSearch.Candidate>().apply { initial?.let(::add) }
        }
    ContactPickerScreen(
        state,
        "Add members",
        selected,
        {},
        {},
        reviewGroup = MemberReviewGroup("garden", "Garden club", colorSeed = "garden"),
        onSelectedProfiles = { published.value = it },
    )
}

internal fun DirectChatPeersFixture.evictWarningProfile() {
    val profiles = state.profiles
    val profile = profile("Other contact")
    for (number in 1..4_100) {
        val id = number.toString(16).padStart(64, '0')
        profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(id, profile, profile.displayName, null))
    }
    assertNull(profiles.cachedUserProfile(STRANGER))
    assertNull(profiles.cachedPresentation(STRANGER))
}

internal fun ComposeContentTestRule.awaitWarningTextCount(
    text: String,
    count: Int,
) = waitUntil("$count of $text", 10_000) {
    shadowOf(Looper.getMainLooper()).idle()
    Snapshot.sendApplyNotifications()
    onAllNodes(hasText(text), useUnmergedTree = true).fetchSemanticsNodes().size == count
}
