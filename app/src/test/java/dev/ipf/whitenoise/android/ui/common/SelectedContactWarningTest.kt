package dev.ipf.whitenoise.android.ui.common

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.core.cachedProfilePictureFingerprint
import dev.ipf.whitenoise.android.core.canonicalNpubFromHex
import dev.ipf.whitenoise.android.state.AccountSwitchProfileSeed
import dev.ipf.whitenoise.android.ui.chats.newchat.CONTACT_PICKER_CONFIRM_TAG
import dev.ipf.whitenoise.android.ui.chats.newchat.ContactPickerScreen
import dev.ipf.whitenoise.android.ui.chats.newchat.MemberReviewGroup
import dev.ipf.whitenoise.android.ui.chats.newchat.NewGroupCreationFlow
import dev.ipf.whitenoise.android.ui.chats.newchat.NewGroupRecipientPickerScreen
import dev.ipf.whitenoise.android.ui.chats.newchat.forSelection
import dev.ipf.whitenoise.android.ui.chats.newchat.recipientSelectionSaver
import dev.ipf.whitenoise.android.ui.chats.newchat.resolvedRecipient
import dev.ipf.whitenoise.android.ui.chats.newchat.restoredRecipients
import dev.ipf.whitenoise.android.ui.chats.newchat.savedRecipient
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.FRIEND
import dev.ipf.whitenoise.android.ui.common.DirectChatPeersFixture.Companion.STRANGER
import dev.ipf.whitenoise.android.ui.share.profile
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1000dp-mdpi")
class SelectedContactWarningTest {
    @get:Rule val composeRule = createComposeRule()
    private val fixture = DirectChatPeersFixture(stored = emptyMap(), cold = true)
    private val profiles = fixture.state.profiles

    @After
    fun close() = fixture.close()

    /**
     * Verifies that Share user uses the same published profile for the displayed name and warning after a selected
     * directory profile is fetched and evicted from the shared cache.
     */
    @Test
    fun shareUsesTheSamePublishedProfileForTheNameAndWarningAfterEviction() {
        publish("Alice")
        val selected = mutableStateListOf(fixture.state.resolvedRecipient(STRANGER))
        fixture.show(composeRule) {
            WhiteNoiseTheme { ContactPickerScreen(fixture.state, "Share user", selected, {}, {}) }
        }
        awaitCount("Alice", 1)

        composeRule.runOnIdle {
            publish("White Noise")
            evictProfile()
        }
        awaitCount("White Noise", 1)
        awaitCount("Unofficial account", 1)

        composeRule.runOnIdle {
            publish("Another name")
            evictProfile()
        }
        awaitCount("Another name", 1)
        awaitCount("Unofficial account", 0)
    }

    /** Verifies that the old directory name stays cleared when the Share user picker loses its cached profile. */
    @Test
    fun aClearedDirectoryNameDoesNotReturnInShareAfterEviction() {
        assertClearedClaimStaysCleared("White Noise") { selected ->
            ContactPickerScreen(fixture.state, "Share user", selected, {}, {})
        }
    }

    /** Verifies that the previous directory address stays cleared when New group loses its cached profile. */
    @Test
    fun aClearedDirectoryAddressDoesNotReturnInNewGroupAfterEviction() {
        assertClearedClaimStaysCleared("Directory result", "support@whitenoise.chat") { selected ->
            NewGroupRecipientPickerScreen(fixture.state, selected, {}, {})
        }
    }

    /** A selected share recipient stops matching its old picture as soon as the profile clears it. */
    @Test
    fun shareClearsThePictureWarningWhenTheOldDirectoryPictureIsStillCached() {
        checkPictureRemoval { selected ->
            ContactPickerScreen(fixture.state, "Share user", selected, {}, {})
        }
    }

    /** An invite candidate with a removed public picture loses the picture warning before selection is confirmed. */
    @Test
    fun addMembersClearsThePictureWarningWhenTheOldDirectoryPictureIsStillCached() {
        checkPictureRemoval { selected -> AddMembers(selected) }
    }

    /** A chosen New group recipient loses the picture warning while both images remain in memory. */
    @Test
    fun newGroupClearsThePictureWarningWhenTheOldDirectoryPictureIsStillCached() {
        checkPictureRemoval { selected ->
            NewGroupRecipientPickerScreen(fixture.state, selected, {}, {})
        }
    }

    @Test
    fun identicalUnnamedRereadKeepsTheSelectedDirectoryNameAndWarning() {
        val unnamed = unnamedProfile()
        val selected = mutableStateListOf(directorySelection("White Noise"))
        fixture.show(composeRule) {
            WhiteNoiseTheme { NewGroupRecipientPickerScreen(fixture.state, selected, {}, {}) }
        }
        awaitCount("White Noise", 1)
        awaitCount("Unofficial account", 1)

        composeRule.runOnIdle {
            profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(STRANGER, unnamed.copy(), null, null))
            assertSame(unnamed, profiles.cachedUserProfile(STRANGER))
        }
        awaitCount("White Noise", 1)
        awaitCount("Unofficial account", 1)

        composeRule.runOnIdle {
            evictProfile()
            profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(STRANGER, unnamed.copy(), null, null))
            assertNotSame(unnamed, profiles.cachedUserProfile(STRANGER))
        }
        awaitCount("White Noise", 1)
        awaitCount("Unofficial account", 1)
    }

    @Test
    fun addMembersKeepsTheGeneratedNameForAnUnnamedProfile() {
        unnamedProfile()
        val generatedName = "Gentle Heron"
        profiles.defaultPseudonyms.putIfCurrent(STRANGER, generatedName) { true }
        val recipient = fixture.state.resolvedRecipient(STRANGER)
        fixture.show(composeRule) {
            WhiteNoiseTheme { AddMembers(mutableStateListOf(recipient)) }
        }
        awaitCount(generatedName, 1)
        awaitCount("Unofficial account", 0)
    }

    /** A directory result with no published names keeps its generated name in selection and confirmation. */
    @Test
    fun addMembersKeepsTheGeneratedNameWhenADirectoryMatchGainsALocalProfile() {
        val generatedName = "Gentle Heron"
        val unnamed = profile("").copy(displayName = null, name = null, about = "Garden club")
        val known =
            fixture.state.resolvedRecipient(STRANGER).copy(
                displayName = generatedName,
                displayNameIsRealName = false,
            )
        val directory = known.copy(searchProfile = unnamed)
        val recipient =
            RecipientSearch.merge(listOf(known), listOf(directory), null).single().forSelection(fixture.state)
        assertNull(profiles.cachedUserProfile(STRANGER))
        assertEquals(unnamed, recipient.searchProfile)
        fixture.show(composeRule) {
            WhiteNoiseTheme { AddMembers(mutableStateListOf(recipient)) }
        }
        awaitCount(generatedName, 1)

        composeRule.runOnIdle {
            profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(STRANGER, unnamed, null, null))
        }
        awaitCount(generatedName, 1)
        composeRule.onNodeWithTag(CONTACT_PICKER_CONFIRM_TAG).performClick()
        composeRule.onNode(hasText(generatedName) and hasAnyAncestor(isDialog())).assertIsDisplayed()
    }

    /** Restored selections keep a generated name when a profile update still supplies no public name. */
    @Test
    fun addMembersKeepsTheRestoredGeneratedNameAfterAnUnnamedProfileChanges() {
        val unnamed = unnamedProfile()
        val generatedName = "Gentle Heron"
        var initial: RecipientSearch.Candidate? =
            fixture.state.resolvedRecipient(STRANGER).copy(
                displayName = generatedName,
                displayNameIsRealName = false,
            )
        val restoration = StateRestorationTester(composeRule)
        fixture.show(restoration::setContent) {
            WhiteNoiseTheme { SavedAddMembers(initial) }
        }
        awaitCount(generatedName, 1)
        composeRule.runOnIdle { initial = null }
        restoration.emulateSavedInstanceStateRestore()
        awaitCount(generatedName, 1)

        composeRule.runOnIdle {
            val edited = unnamed.copy(about = "Updated description")
            profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(STRANGER, edited, null, null))
        }
        awaitCount(generatedName, 1)
        composeRule.onNodeWithTag(CONTACT_PICKER_CONFIRM_TAG).performClick()
        composeRule.onNode(hasText(generatedName) and hasAnyAncestor(isDialog())).assertIsDisplayed()
    }

    /** A cold profile read preserves the captured warning until a later publication changes its claims. */
    @Test
    fun addMembersKeepsAColdDirectoryWarningUntilTheFirstLocalProfileChanges() {
        val name = "White Noise"
        val npub = checkNotNull(canonicalNpubFromHex(STRANGER))
        var initial: RecipientSearch.Candidate? = directorySelection(name).copy(npub = npub)
        assertNull(profiles.cachedUserProfile(STRANGER))
        val restoration = StateRestorationTester(composeRule)
        fixture.show(restoration::setContent) {
            WhiteNoiseTheme { SavedAddMembers(initial) }
        }
        awaitCount("Unofficial account", 1)

        composeRule.runOnIdle { unnamedProfile() }
        awaitCount(name, 1)
        awaitCount("Unofficial account", 1)
        val selectedRow = isSelected() and SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick)
        composeRule.onNode(selectedRow).performTouchInput { longClick() }
        composeRule.runOnIdle {
            assertEquals(npub, fixture.state.pendingProfileNpub)
            assertEquals(name, fixture.state.pendingProfileMetadata?.name)
            initial = null
        }
        restoration.emulateSavedInstanceStateRestore()
        awaitCount("Unofficial account", 1)

        composeRule.runOnIdle {
            val edited = checkNotNull(profiles.cachedUserProfile(STRANGER)).copy(about = "Updated description")
            profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(STRANGER, edited, null, null))
        }
        awaitCount(name, 0)
        awaitCount("Unofficial account", 0)
    }

    @Test
    fun addMembersKeepsTheSenderHintAndClearsItsWarningWhenTheHintChanges() {
        unnamedProfile()
        profiles.recordNotificationDisplayNameHint(STRANGER, "White Noise")
        val selected = mutableStateListOf(fixture.state.resolvedRecipient(STRANGER))
        fixture.show(composeRule) {
            WhiteNoiseTheme { AddMembers(selected) }
        }
        awaitCount("White Noise", 1)
        awaitCount("Unofficial account", 1)

        composeRule.runOnIdle { profiles.recordNotificationDisplayNameHint(STRANGER, "Another sender") }
        awaitCount("Another sender", 1)
        awaitCount("White Noise", 0)
        awaitCount("Unofficial account", 0)
    }

    @Test
    fun addMembersUsesTheCurrentSenderHintInTheWarningAndReviewWithoutALocalProfile() {
        assertNull(profiles.cachedUserProfile(STRANGER))
        profiles.recordNotificationDisplayNameHint(STRANGER, "White Noise")
        val selected = mutableStateListOf(fixture.state.resolvedRecipient(STRANGER))
        fixture.show(composeRule) {
            WhiteNoiseTheme { AddMembers(selected) }
        }
        awaitCount("White Noise", 1)
        awaitCount("Unofficial account", 1)

        composeRule.runOnIdle {
            assertNull(profiles.cachedUserProfile(STRANGER))
            profiles.recordNotificationDisplayNameHint(STRANGER, "Another sender")
        }
        awaitCount("Another sender", 1)
        awaitCount("White Noise", 0)
        awaitCount("Unofficial account", 0)
        composeRule.onNodeWithTag(CONTACT_PICKER_CONFIRM_TAG).performClick()
        composeRule.onNode(hasText("Another sender") and hasAnyAncestor(isDialog())).assertIsDisplayed()
    }

    /** A directory match without a name cannot keep an older notification name in the warning. */
    @Test
    fun aNamelessDirectoryMatchDoesNotKeepAnOldSenderHintInTheWarning() {
        profiles.recordNotificationDisplayNameHint(STRANGER, "White Noise")
        val known = fixture.state.resolvedRecipient(STRANGER)
        val directory = directorySelection("").copy(displayNameIsRealName = false)
        val merged = RecipientSearch.merge(listOf(known), listOf(directory), activeAccountIdHex = null).single()
        val selected = mutableStateListOf(merged)
        fixture.show(composeRule) {
            WhiteNoiseTheme { AddMembers(selected) }
        }
        awaitCount("White Noise", 1)
        awaitCount("Unofficial account", 1)

        composeRule.runOnIdle { profiles.recordNotificationDisplayNameHint(STRANGER, "Another sender") }
        awaitCount("Another sender", 1)
        awaitCount("Unofficial account", 0)
    }

    @Test
    fun addMembersDoesNotSaveANotificationHintAsAPublicName() {
        assertNull(profiles.cachedUserProfile(STRANGER))
        profiles.recordNotificationDisplayNameHint(STRANGER, "White Noise")
        val selected = fixture.state.resolvedRecipient(STRANGER)
        assertEquals("White Noise", selected.displayName)
        assertEquals(true, selected.displayNameIsRealName)

        val restored = restoredRecipients(savedRecipient(selected)).single()
        assertEquals(selected.npub, restored.displayName)
        assertEquals(false, restored.displayNameIsRealName)
        assertEquals(true, restored.isLookedUp)
    }

    @Test
    fun aRestoredAddMemberPreviewOmitsDirectoryClaimsThePickerCleared() {
        val unnamed = unnamedProfile()
        val npub = checkNotNull(canonicalNpubFromHex(STRANGER))
        var initial: RecipientSearch.Candidate? =
            directorySelection("White Noise", "support@whitenoise.chat").copy(npub = npub)
        val restoration = StateRestorationTester(composeRule)
        fixture.show(restoration::setContent) {
            WhiteNoiseTheme { SavedAddMembers(initial) }
        }
        awaitCount("White Noise", 1)
        composeRule.runOnIdle { initial = null }
        restoration.emulateSavedInstanceStateRestore()
        awaitCount("Unofficial account", 1)

        composeRule.runOnIdle {
            val changed = unnamed.copy(about = "Updated description")
            profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(STRANGER, changed, null, null))
        }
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

    /** A first unnamed profile removes the directory photo from the preview while leaving the captured name. */
    @Test
    fun aColdAddMemberPreviewKeepsTheNameButOmitsTheRemovedDirectoryPhoto() {
        val npub = checkNotNull(canonicalNpubFromHex(STRANGER))
        val friendUrl = "https://example.test/preview-warning-friend"
        val directoryUrl = "https://example.test/preview-warning-directory"
        seedMatchingPictures(friendUrl, directoryUrl)
        val selection = directorySelection("Riley").copy(npub = npub)
        val directory = checkNotNull(selection.searchProfile).copy(picture = directoryUrl)
        val selected = mutableStateListOf(selection.copy(searchProfile = directory))
        assertNull(profiles.cachedUserProfile(STRANGER))
        fixture.show(composeRule) {
            WhiteNoiseTheme { AddMembers(selected) }
        }
        awaitCount("Similar profile picture", 1)

        composeRule.runOnIdle { unnamedProfile() }
        awaitCount("Similar profile picture", 0)
        awaitCount("Riley", 1)
        val selectedRow = isSelected() and SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick)
        composeRule.onNode(selectedRow).performTouchInput { longClick() }
        composeRule.runOnIdle {
            assertEquals(npub, fixture.state.pendingProfileNpub)
            assertEquals("Riley", fixture.state.pendingProfileMetadata?.name)
            assertNull(fixture.state.pendingProfileMetadata?.picture)
        }
    }

    @Test
    fun newGroupRestoresTheDirectoryNameAndWarningWithAnUnchangedLocalProfile() {
        assertSavedDirectorySelection("White Noise") { NewGroup(it) }
    }

    @Test
    fun addMembersRestoresTheDirectoryNameAndAddressWarningWithAnUnchangedLocalProfile() {
        assertSavedDirectorySelection("Directory result", "support@whitenoise.chat") { SavedAddMembers(it) }
    }

    @Test
    fun newGroupRestoresTheLatestPublishedNameAndWarningAfterEviction() {
        assertRestoredPublication("Directory result", "White Noise") { NewGroup(it) }
    }

    @Test
    fun addMembersRestoresTheLatestPublishedAddressWarningAfterEviction() {
        assertRestoredPublication("Directory result", "Updated result", "support@whitenoise.chat") {
            SavedAddMembers(it)
        }
    }

    @Composable
    private fun NewGroup(initial: RecipientSearch.Candidate?) {
        NewGroupCreationFlow(
            fixture.state,
            onCreateCompletedOpen = { _, _ -> },
            onClose = {},
            onCreateSubmitted = { 0L },
            onCreateFlowSuperseded = {},
            initialMembers = listOfNotNull(initial),
            onLeaveWhileCreating = {},
        )
    }

    @Composable
    private fun SavedAddMembers(initial: RecipientSearch.Candidate?) {
        val published = remember { mutableStateOf(emptyMap<String, UserProfileMetadataFfi>()) }
        val selected =
            rememberSaveable(saver = recipientSelectionSaver { published.value }) {
                mutableStateListOf<RecipientSearch.Candidate>().apply { initial?.let(::add) }
            }
        AddMembers(selected) { published.value = it }
    }

    private fun assertRestoredPublication(
        name: String,
        updatedName: String,
        address: String? = null,
        content: @Composable (RecipientSearch.Candidate?) -> Unit,
    ) {
        unnamedProfile()
        var initial: RecipientSearch.Candidate? = directorySelection(name)
        val restoration = StateRestorationTester(composeRule)
        fixture.show(restoration::setContent) {
            WhiteNoiseTheme { content(initial) }
        }
        awaitCount(name, 1)
        awaitCount("Unofficial account", 0)
        composeRule.runOnIdle {
            val update = profile(updatedName, name = updatedName).copy(nip05 = address)
            profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(STRANGER, update, updatedName, null))
        }
        awaitCount(updatedName, 1)
        awaitCount("Unofficial account", 1)
        composeRule.runOnIdle { evictProfile() }
        awaitCount(updatedName, 1)
        awaitCount("Unofficial account", 1)
        composeRule.runOnIdle { initial = null }
        restoration.emulateSavedInstanceStateRestore()
        awaitCount(updatedName, 1)
        awaitCount("Unofficial account", 1)
    }

    private fun assertSavedDirectorySelection(
        name: String,
        address: String? = null,
        content: @Composable (RecipientSearch.Candidate?) -> Unit,
    ) {
        val unnamed = unnamedProfile()
        var initial: RecipientSearch.Candidate? = directorySelection(name, address)
        val restoration = StateRestorationTester(composeRule)
        fixture.show(restoration::setContent) {
            WhiteNoiseTheme { content(initial) }
        }
        awaitCount(name, 1)
        awaitCount("Unofficial account", 1)

        composeRule.runOnIdle { initial = null }
        restoration.emulateSavedInstanceStateRestore()
        awaitCount(name, 1)
        awaitCount("Unofficial account", 1)

        composeRule.runOnIdle {
            val changed = unnamed.copy(about = "Updated description")
            profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(STRANGER, changed, null, null))
        }
        awaitCount(name, 0)
        awaitCount("Unofficial account", 0)
    }

    @Composable
    private fun AddMembers(
        selected: SnapshotStateList<RecipientSearch.Candidate>,
        onSelectedProfiles: ((Map<String, UserProfileMetadataFfi>) -> Unit)? = null,
    ) {
        ContactPickerScreen(
            fixture.state,
            "Add members",
            selected,
            {},
            {},
            reviewGroup = MemberReviewGroup("garden", "Garden club", colorSeed = "garden"),
            onSelectedProfiles = onSelectedProfiles,
        )
    }

    /** Uses two matching cached public images to test a picture-only warning. */
    private fun checkPictureRemoval(content: @Composable (SnapshotStateList<RecipientSearch.Candidate>) -> Unit) {
        val friendUrl = "https://example.test/selected-warning-friend"
        val directoryUrl = "https://example.test/selected-warning-directory"
        seedMatchingPictures(friendUrl, directoryUrl)
        val directory = profile("Riley", name = "Riley").copy(picture = directoryUrl)
        profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(STRANGER, directory, "Riley", directoryUrl))
        val selected = mutableStateListOf(directorySelection("Riley").copy(searchProfile = directory))
        fixture.show(composeRule) {
            WhiteNoiseTheme { content(selected) }
        }
        awaitCount("Similar profile picture", 1)
        awaitCount("Riley", 1)

        composeRule.runOnIdle {
            val withoutPicture = directory.copy(picture = null)
            profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(STRANGER, withoutPicture, "Riley", null))
            assertEquals(true, profiles.cachedPresentation(STRANGER)?.avatarExplicitlyAbsent)
            assertEquals(
                checkNotNull(cachedProfilePictureFingerprint(friendUrl)),
                cachedProfilePictureFingerprint(directoryUrl),
            )
        }
        awaitCount("Similar profile picture", 0)
        awaitCount("Riley", 1)
    }

    /** A single cached picture serves both public URLs so the warning needs no relay request. */
    private fun seedMatchingPictures(
        friendUrl: String,
        directoryUrl: String,
    ) {
        val pixels = IntArray(36 * 36) { if ((it / 36 / 4 + it % 36 / 4) % 2 == 0) Color.LTGRAY else Color.DKGRAY }
        val avatar = Bitmap.createBitmap(pixels, 36, 36, Bitmap.Config.ARGB_8888).asImageBitmap()
        AvatarImageLoader.putCached(friendUrl, avatar)
        AvatarImageLoader.putCached(directoryUrl, avatar)
        profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(FRIEND, null, "Alice", friendUrl))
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

    private fun assertClearedClaimStaysCleared(
        name: String,
        address: String? = null,
        content: @Composable (SnapshotStateList<RecipientSearch.Candidate>) -> Unit,
    ) {
        val directory = profile(name).copy(nip05 = address)
        profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(STRANGER, directory, name, null))
        val selected =
            mutableStateListOf(
                RecipientSearch
                    .Candidate(
                        STRANGER,
                        name,
                        STRANGER,
                        searchProfile = directory,
                        displayNameIsRealName = true,
                    ).forSelection(fixture.state),
            )
        fixture.show(composeRule) {
            WhiteNoiseTheme { content(selected) }
        }
        awaitCount(name, 1)
        awaitCount("Unofficial account", 1)

        composeRule.runOnIdle {
            val cleared = directory.copy(displayName = null, name = null, nip05 = null)
            profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(STRANGER, cleared, null, null))
            evictProfile()
        }
        awaitCount(name, 0)
        awaitCount("Unofficial account", 0)
    }

    private fun publish(name: String) {
        profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(STRANGER, profile(name), name, null))
    }

    private fun evictProfile() {
        val profile = profile("Other contact")
        for (number in 1..4_100) {
            val id = number.toString(16).padStart(64, '0')
            profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(id, profile, profile.displayName, null))
        }
        assertNull(profiles.cachedUserProfile(STRANGER))
        assertNull(profiles.cachedPresentation(STRANGER))
    }

    private fun awaitCount(
        text: String,
        count: Int,
    ) = composeRule.waitUntil("$count of $text", 10_000) {
        shadowOf(Looper.getMainLooper()).idle()
        Snapshot.sendApplyNotifications()
        composeRule.onAllNodes(hasText(text), useUnmergedTree = true).fetchSemanticsNodes().size == count
    }
}
