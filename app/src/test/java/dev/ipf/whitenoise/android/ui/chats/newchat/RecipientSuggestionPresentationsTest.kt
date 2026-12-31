package dev.ipf.whitenoise.android.ui.chats.newchat

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.PicturePermission
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.core.canonicalNpubFromHex
import dev.ipf.whitenoise.android.state.AccountSwitchProfileSeed
import dev.ipf.whitenoise.android.state.ProfilePresentation
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.applyLocalArchiveUpdate
import dev.ipf.whitenoise.android.state.invalidateMemberCacheForGroup
import dev.ipf.whitenoise.android.state.presentedRow
import dev.ipf.whitenoise.android.ui.chats.newchat.RecipientSuggestionsFixture.Companion.LOADED
import dev.ipf.whitenoise.android.ui.chats.newchat.RecipientSuggestionsFixture.Companion.OLDER
import dev.ipf.whitenoise.android.ui.chats.newchat.RecipientSuggestionsFixture.Companion.OTHER_HEX
import dev.ipf.whitenoise.android.ui.common.LocalFollowsNow
import dev.ipf.whitenoise.android.ui.common.LocalPeoplePictures
import dev.ipf.whitenoise.android.ui.common.rememberPeoplePictures
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.PEER_A
import dev.ipf.whitenoise.android.ui.share.PEER_B
import dev.ipf.whitenoise.android.ui.share.awaitTextDisplayed
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.share.member
import dev.ipf.whitenoise.android.ui.share.profile
import kotlinx.coroutines.awaitCancellation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

/** Local names and pictures survive beyond the loaded chat window without warming the shared profile cache. */
@RunWith(RobolectricTestRunner::class)
class RecipientSuggestionPresentationsTest {
    @get:Rule val composeRule = createComposeRule()
    private val fixture = RecipientSuggestionsFixture()
    private var suggestions = emptyList<RecipientSearch.Candidate>()
    private lateinit var suggestionPictures: PicturePermission

    /** Stops the controller and state scopes a test started. */
    @After
    fun releaseFixtureOwners() = fixture.close()

    /** Older suggestions hydrate local names without queuing a relay refresh for every unseen contact. */
    @Test
    fun anOlderSuggestionHydratesItsNameWithoutUsingRelays() {
        val requests = mutableSetOf<String>()
        val state = fixture.suggestionsState(profileRefresh = { requests += it })
        collect(state)

        composeRule.waitUntil(WAIT_MS) {
            suggestions.any { it.accountIdHex == PEER_B && it.displayName == "Older peer" }
        }
        composeRule.runOnIdle { assertFalse(PEER_B in requests) }
    }

    /** A selected suggestion stops using its frozen nickname once the contact's private name is cleared. */
    @Test
    fun selectedSuggestionDropsAClearedNickname() {
        val nickname = "Private name"
        val state = fixture.suggestionsState(olderProfile = null)
        composeRule.runOnUiThread { state.setContactNickname(PEER_B, nickname) }
        collect(state)

        composeRule.waitUntil(WAIT_MS) { suggestions.any { it.accountIdHex == PEER_B && it.displayName == nickname } }
        composeRule.runOnIdle {
            val selected = suggestions.single { it.accountIdHex == PEER_B }
            state.setContactNickname(PEER_B, "")
            val updated = groupPickerPerson(state, selected).candidate
            assertFalse(updated.displayName == nickname)
            assertFalse(updated.displayNameIsRealName)
        }
    }

    /** A cached miss cannot hide metadata persisted before the next passive picker visit. */
    @Test
    fun passiveSuggestionUsesNewlyStoredProfileAfterACachedMiss() {
        val name = "Zelda peer"
        val url = "https://example.test/older-after-miss.png"
        val metadata = profile(name).copy(picture = url)
        val localProfiles = ConcurrentHashMap<String, UserProfileMetadataFfi>()
        val requests = ConcurrentLinkedQueue<String>()
        val state =
            fixture.suggestionsState(
                profileRefresh = { requests.add(it) },
                olderProfile = null,
                localProfiles = localProfiles,
            )
        composeRule.runOnUiThread { state.profiles.ensureProfileMaterialized(PEER_B) }
        composeRule.waitUntil(WAIT_MS) { state.profiles.hasCachedPresentation(PEER_B) }
        assertEquals(null, state.profiles.cachedUserProfile(PEER_B))
        localProfiles[PEER_B] = metadata
        AvatarImageLoader.clear()
        AvatarImageLoader.attachProfileImageFetcher { _, _ -> Base64.getDecoder().decode(PICTURE_PNG) }
        try {
            val selected = mutableStateListOf<RecipientSearch.Candidate>()
            composeRule.setUiOtherContent { ContactPickerScreen(state, "Share user", selected, {}, {}) }
            composeRule.awaitTextDisplayed(name)
            composeRule.waitUntil(WAIT_MS) { AvatarImageLoader.peek(url) != null }
            val initials = composeRule.onNodeWithText("Z", useUnmergedTree = true)
            initials.assertDoesNotExist()
            composeRule.runOnIdle {
                state.profiles.applyAccountSwitchProfileSeed(
                    AccountSwitchProfileSeed(PEER_B, metadata.copy(picture = null), name, null),
                )
            }
            initials.assertExists()
            assertTrue(requests.isEmpty())
        } finally {
            AvatarImageLoader.clear()
            AvatarImageLoader.resetProfileImageFetcherForTests()
        }
    }

    /** A published profile change stays visible even if the shared cache evicts it before the screen recomposes. */
    @Test
    fun passiveSuggestionKeepsTheRemovalAfterSharedCacheEviction() {
        val url = "https://example.test/older-before-removal.png"
        val state = fixture.suggestionsState(olderProfile = profile("Older peer").copy(picture = url))
        collect(state)
        composeRule.waitUntil(WAIT_MS) { suggestions.any { it.accountIdHex == PEER_B && it.localChatAvatarUrl == url } }
        val updated = profile("Renamed peer")
        composeRule.runOnIdle {
            val seed = AccountSwitchProfileSeed(PEER_B, updated, updated.displayName, null)
            state.profiles.applyAccountSwitchProfileSeed(seed)
            evictPeerPresentation(state)
        }
        composeRule.runOnIdle {
            val person = suggestions.single { it.accountIdHex == PEER_B }
            assertEquals("Renamed peer", person.displayName)
            assertEquals(null, person.localChatAvatarUrl)
            assertEquals(null, state.localSuggestedAvatar(person))
        }
    }

    /** New message shows the person's canonical key while their local name is still being read. */
    @Test
    fun newMessageShowsAnIdentityWhileTheLocalReadWaits() = assertColdIdentity(newGroup = false)

    /** New group shows the same identity while its older suggestion is still being read. */
    @Test
    fun newGroupShowsAnIdentityWhileTheLocalReadWaits() = assertColdIdentity(newGroup = true)

    private fun assertColdIdentity(newGroup: Boolean) {
        val requests = ConcurrentLinkedQueue<String>()
        val readStarted = AtomicBoolean(false)
        val state =
            fixture.suggestionsState(
                olderProfile = null,
                profileDisplayName = { id ->
                    if (id == PEER_B) {
                        readStarted.set(true)
                        awaitCancellation()
                    }
                    null
                },
                profileRefresh = { requests.add(it) },
            )
        val selected = mutableStateListOf<RecipientSearch.Candidate>()
        composeRule.setUiOtherContent {
            if (newGroup) {
                NewGroupRecipientPickerScreen(state, selected, {}, {})
            } else {
                NewMessageScreen(state, {}, {}, { _, _ -> })
            }
        }
        composeRule.waitUntil(WAIT_MS) { readStarted.get() }
        val listTag = if (newGroup) "new_group.list" else "new_message.list"
        composeRule.onNodeWithTag(listTag).performScrollToKey(PEER_B)
        val label = checkNotNull(canonicalNpubFromHex(PEER_B)?.shortRecipientKey())
        composeRule.awaitTextDisplayed(label)
        assertFalse("The passive suggestion requested a profile refresh: $requests", PEER_B in requests)
    }

    /** Shared cache eviction and revision changes do not restart a full visit's local profile reads. */
    @Test
    fun browsingMorePeopleThanTheSharedCacheReadsLocalNamesOnlyOnce() {
        val people = (1..4_100).map { it.toString(16).padStart(64, '0') }
        val roster = listOf(member(ACCOUNT_HEX, local = true)) + people.map { member(it, local = false) }
        val reads = ConcurrentLinkedQueue<String>()
        val state =
            fixture.suggestionsState(
                olderRoster = { roster },
                profileDisplayName = { id ->
                    reads.add(id)
                    "Saved name"
                },
            )
        collect(state)
        try {
            composeRule.waitUntil(20_000) { savedNames() == people.size }
        } catch (timeout: ComposeTimeoutException) {
            val observed = "saw ${savedNames()} names after ${reads.size} local reads"
            throw AssertionError("Expected ${people.size} names, $observed", timeout)
        }
        composeRule.runOnIdle {
            people.forEach { state.profiles.revisions.bump(it) }
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitForIdle()
        assertEquals(people.toSet(), reads.toSet())
        assertEquals(people.size, reads.size)
    }

    private fun savedNames(): Int = suggestions.count { it.displayName == "Saved name" }

    /** A local signer's raw key stays a fallback identity rather than a real display name. */
    @Test
    fun anOlderSuggestionDoesNotUseAnotherLocalAccountsRawKeyAsItsName() {
        val state = fixture.suggestionsState(otherAccountLabel = OTHER_HEX, olderRoster = { fixture.roster(OTHER_HEX) })
        collect(state)
        composeRule.waitUntil(WAIT_MS) { suggestions.any { it.accountIdHex == OTHER_HEX } }
        composeRule.runOnIdle {
            val person = suggestions.single { it.accountIdHex == OTHER_HEX }
            assertFalse(person.displayNameIsRealName)
            assertFalse(person.displayName.equals(OTHER_HEX, ignoreCase = true))
        }
    }

    /** The listed key is copyable before the shared identity cache has the peer's npub. */
    @Test
    fun aListedContactCopiesItsFullCanonicalKeyFromAColdCache() {
        val state = fixture.suggestionsState()
        val selected = mutableStateListOf<RecipientSearch.Candidate>()
        val npub = checkNotNull(canonicalNpubFromHex(PEER_B))
        val label = checkNotNull(npub.shortRecipientKey())
        composeRule.setUiOtherContent { ContactPickerScreen(state, "Share user", selected, {}, {}) }
        composeRule.waitUntil(WAIT_MS) {
            composeRule.onAllNodesWithText(label, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(label, useUnmergedTree = true).performClick()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val copiedKey =
            clipboard.primaryClip
                ?.getItemAt(0)
                ?.text
                ?.toString()
        assertEquals(npub, copiedKey)
        assertTrue(selected.isEmpty())
        assertEquals(null, state.profiles.npubs.get(PEER_B))
    }

    /** Selecting a contact keeps the full key copyable before the shared npub cache loads. */
    @Test
    fun selectingAShareContactKeepsTheCanonicalKeyCopyableFromAColdCache() {
        val state = fixture.suggestionsState()
        val selected = mutableStateListOf<RecipientSearch.Candidate>()
        val npub = checkNotNull(canonicalNpubFromHex(PEER_B))
        val label = checkNotNull(npub.shortRecipientKey())
        composeRule.setUiOtherContent { ContactPickerScreen(state, "Share user", selected, {}, {}) }
        composeRule.awaitTextDisplayed("Older peer")
        composeRule.onNodeWithText("Older peer").performClick()
        composeRule.runOnIdle {
            assertEquals(PEER_B, selected.single().accountIdHex)
            assertEquals(null, state.profiles.npubs.get(PEER_B))
        }
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard.clearPrimaryClip()
        composeRule.onNodeWithText(label, useUnmergedTree = true).performClick()
        val copiedKey =
            clipboard.primaryClip
                ?.getItemAt(0)
                ?.text
                ?.toString()
        assertEquals(npub, copiedKey)
        assertEquals(PEER_B, selected.single().accountIdHex)
    }

    /** Add Members retains an allowed local search picture while selected and under review. */
    @Test
    fun addMembersKeepsAnOnDeviceSearchPictureWhenPicked() = assertPickedSearchPicture(cacheLocalMiss = false)

    /** A completed local miss cannot hide a permitted search picture in Add Members. */
    @Test
    fun addMembersKeepsTheSearchPictureAfterACachedLocalMiss() = assertPickedSearchPicture(cacheLocalMiss = true)

    /** A removed picture must stay gone from the open Add Members dialog and the checked row. */
    @Test
    fun addMembersKeepsAnOlderPictureRemovedAfterSharedCacheEviction() {
        val name = "Zelda peer"
        val url = "https://example.test/older-selected.png"
        val metadata = profile(name).copy(picture = url)
        val state = fixture.suggestionsState(olderProfile = metadata)
        val selected = mutableStateListOf<RecipientSearch.Candidate>()
        val group = MemberReviewGroup(LOADED, "Active group", colorSeed = LOADED)
        AvatarImageLoader.clear()
        AvatarImageLoader.attachProfileImageFetcher { _, _ -> Base64.getDecoder().decode(PICTURE_PNG) }
        try {
            composeRule.setUiOtherContent {
                ContactPickerScreen(state, "Add members", selected, {}, {}, reviewGroup = group)
            }
            composeRule.awaitTextDisplayed(name)
            composeRule.waitUntil(WAIT_MS) { AvatarImageLoader.peek(url) != null }
            composeRule.onNodeWithText(name).performClick()
            composeRule.runOnIdle { assertEquals(url, selected.single().localChatAvatarUrl) }
            val checkedInitials = composeRule.onNodeWithText("Z", useUnmergedTree = true)
            checkedInitials.assertDoesNotExist()
            composeRule.onNodeWithTag(CONTACT_PICKER_CONFIRM_TAG).performClick()
            val dialogInitials = composeRule.onNode(hasText("Z") and hasAnyAncestor(isDialog()), useUnmergedTree = true)
            dialogInitials.assertDoesNotExist()
            composeRule.runOnIdle { removeAndEvictPeerPicture(state, metadata) }
            dialogInitials.assertExists()
            composeRule.runOnIdle {
                state.profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(PEER_B, null, name, null))
            }
            dialogInitials.assertExists()
            composeRule.onNodeWithText("Cancel").performClick()
            checkedInitials.assertExists()
        } finally {
            AvatarImageLoader.clear()
            AvatarImageLoader.resetProfileImageFetcherForTests()
        }
    }

    private fun removeAndEvictPeerPicture(
        state: WhiteNoiseAppState,
        metadata: UserProfileMetadataFfi,
    ) {
        val removed = AccountSwitchProfileSeed(PEER_B, metadata.copy(picture = null), metadata.displayName, null)
        state.profiles.applyAccountSwitchProfileSeed(removed)
        evictPeerPresentation(state)
    }

    private fun evictPeerPresentation(state: WhiteNoiseAppState) {
        for (id in 1..4_100) {
            state.profiles.seedPresentationForTest(id.toString(16).padStart(64, '0'), ProfilePresentation.Empty)
        }
        assertEquals(null, state.profiles.cachedPresentation(PEER_B))
    }

    private fun assertPickedSearchPicture(cacheLocalMiss: Boolean) {
        val name = "Followed person"
        val url = "https://example.test/on-device-follow.png"
        val metadata = profile(name).copy(picture = url)
        val result = searchRow(PEER_B, name, followed = true).copy(profile = metadata)
        val source = RecordingRecipientSearchSource { listOf(result) }
        val state =
            fixture.suggestionsState(
                olderRoster = { fixture.roster(PEER_A) },
                olderProfile = null,
                profileDisplayName = { if (cacheLocalMiss) null else awaitCancellation() },
            )
        val selected = mutableStateListOf<RecipientSearch.Candidate>()
        val group = MemberReviewGroup(LOADED, "Active group", colorSeed = LOADED)
        AvatarImageLoader.clear()
        AvatarImageLoader.attachProfileImageFetcher { _, _ -> Base64.getDecoder().decode(PICTURE_PNG) }
        try {
            composeRule.setUiOtherContent {
                CompositionLocalProvider(
                    LocalFollowsNow provides { it == PEER_B },
                    LocalRecipientSearchSource provides source,
                ) {
                    ContactPickerScreen(state, "Add members", selected, {}, {}, reviewGroup = group)
                }
            }
            composeRule.onNode(hasSetTextAction()).performTextReplacement("Followed")
            val row = hasText(name) and hasSetTextAction().not()
            composeRule.waitUntil(WAIT_MS) { composeRule.onAllNodes(row).fetchSemanticsNodes().isNotEmpty() }
            composeRule.waitUntil(WAIT_MS) { AvatarImageLoader.peek(url) != null }
            if (cacheLocalMiss) {
                composeRule.runOnIdle { state.profiles.ensureProfileMaterialized(PEER_B) }
                composeRule.waitUntil(WAIT_MS) { state.profiles.hasCachedPresentation(PEER_B) }
            }
            composeRule.onNode(row).performClick()
            composeRule.runOnIdle {
                val candidate = selected.single()
                assertFalse(candidate.isLookedUp)
                assertEquals(null, candidate.localChatAvatarUrl)
                assertEquals(url, candidate.searchProfile?.picture)
                assertEquals(cacheLocalMiss, state.profiles.hasCachedPresentation(PEER_B))
                assertEquals(null, state.profiles.cachedUserProfile(PEER_B))
            }
            composeRule.onNodeWithText("F", useUnmergedTree = true).assertDoesNotExist()
            composeRule.onNodeWithTag(CONTACT_PICKER_CONFIRM_TAG).performClick()
            val initials = composeRule.onNode(hasText("F") and hasAnyAncestor(isDialog()), useUnmergedTree = true)
            initials.assertDoesNotExist()
            assertReviewPictureRemoval(state, initials, metadata)
            assertTrue(source.external.isEmpty())
        } finally {
            AvatarImageLoader.clear()
            AvatarImageLoader.resetProfileImageFetcherForTests()
        }
    }

    private fun assertReviewPictureRemoval(
        state: WhiteNoiseAppState,
        initials: SemanticsNodeInteraction,
        metadata: UserProfileMetadataFfi,
    ) {
        composeRule.runOnIdle {
            state.runtimeMirrors.blocks.install(
                BlockListSnapshotFfi(1uL, listOf(BlockedUserFfi(PEER_B, isPrivate = false, createdAtMs = 1L))),
                ACCOUNT_REF,
            )
        }
        initials.assertExists()
        composeRule.runOnIdle {
            state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(2uL, emptyList()), ACCOUNT_REF)
        }
        initials.assertDoesNotExist()
        composeRule.runOnIdle {
            val removed = AccountSwitchProfileSeed(PEER_B, metadata.copy(picture = null), metadata.displayName, null)
            state.profiles.applyAccountSwitchProfileSeed(removed)
        }
        initials.assertExists()
    }

    /** Profile pixels from an older active chat use its own live membership and the active account's block list. */
    @Test
    fun anOlderSuggestionShowsItsStoredPictureUntilBlockedOrArchived() {
        val url = "https://example.test/older.png"
        val state = fixture.suggestionsState(olderProfile = profile("Older peer").copy(picture = url))
        collect(state)
        composeRule.waitUntil(WAIT_MS) {
            suggestions.any { it.accountIdHex == PEER_B && it.localChatAvatarUrl == url }
        }
        composeRule.runOnIdle {
            val permission = suggestionPictures
            assertTrue(permission.allows(PEER_B))
            state.runtimeMirrors.blocks.install(
                BlockListSnapshotFfi(1uL, listOf(BlockedUserFfi(PEER_B, isPrivate = false, createdAtMs = 1L))),
                ACCOUNT_REF,
            )
            assertFalse(permission.allows(PEER_B))
            state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(2uL, emptyList()), ACCOUNT_REF)
            assertTrue(permission.allows(PEER_B))
            fixture.controllers.single().applyLocalArchiveUpdate(group(OLDER).copy(archived = true))
            assertFalse(permission.allows(PEER_B))
        }
    }

    /** The same queued permission drops a person whose only evidence was just invalidated. */
    @Test
    fun queuedOlderPictureLosesInvalidatedRosterBeforeRecomposition() {
        val state = fixture.suggestionsState()
        collect(state)
        composeRule.waitUntil(WAIT_MS) { suggestionPictures.allows(PEER_B) }
        composeRule.runOnIdle {
            val permission = suggestionPictures
            assertTrue(permission.allows(PEER_B))
            assertTrue(fixture.controllers.single().invalidateMemberCacheForGroup(OLDER))
            assertFalse(permission.allows(PEER_B))
        }
    }

    /** New group setup keeps the checked suggestion's live permission from the picker. */
    @Test
    fun newGroupKeepsThePickedOlderPictureUntilArchive() = pickedOlderPicture(newGroup = true)

    /** Share user keeps the same picture permission when the picked row moves above Contacts. */
    @Test
    fun shareUserKeepsThePickedOlderPictureUntilArchive() = pickedOlderPicture()

    /** Share User's checked row keeps showing initials when the replacement picture data is evicted. */
    @Test
    fun shareUserKeepsThePickedOlderPictureRemovedAfterEviction() = pickedOlderPicture(removePicture = true)

    /** The New Group setup screen keeps an explicit removal from the selection visit. */
    @Test
    fun newGroupSetupKeepsThePickedOlderPictureRemovedAfterEviction() {
        pickedOlderPicture(newGroup = true, removePicture = true)
    }

    /** Add members keeps the same permission when the checked row uses the public group review identity. */
    @Test
    fun addMembersKeepsThePickedOlderPictureUntilArchive() {
        val group = MemberReviewGroup(LOADED, "Active group", colorSeed = LOADED)
        pickedOlderPicture(reviewGroup = group)
    }

    /** A local selected picture is available before the shared profile read, and a cached removal supersedes it. */
    @Test
    fun selectedSuggestionUsesTheLocalPictureUntilTheSharedResult() {
        val url = "https://example.test/selected.png"
        val name = "Older peer"
        val candidate = RecipientSearch.Candidate(PEER_B, name, "", localChatAvatarUrl = url)
        // The candidate already carries its local picture, while the shared presentation read is still pending.
        val state = fixture.suggestionsState(olderProfile = null, profileDisplayName = { awaitCancellation() })
        composeRule.runOnUiThread {
            assertFalse(state.profiles.hasCachedPresentation(PEER_B))
            assertEquals(url, state.selectedSuggestedAvatar(candidate))
            assertFalse(state.profiles.hasCachedPresentation(PEER_B))
            state.profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(PEER_B, profile(name), name, null))
            assertEquals(null, state.selectedSuggestedAvatar(candidate))
        }
    }

    private fun pickedOlderPicture(
        newGroup: Boolean = false,
        reviewGroup: MemberReviewGroup? = null,
        removePicture: Boolean = false,
    ) {
        val name = "Older peer"
        val url = "https://example.test/checked-older.png"
        val metadata = profile(displayName = name, name = name).copy(picture = url)
        val archived = AtomicBoolean(false)
        val localProfiles = ConcurrentHashMap<String, UserProfileMetadataFfi>()
        val state = pickedOlderPictureState(metadata, archived, localProfiles)
        val selected = mutableStateListOf(RecipientSearch.Candidate(PEER_B, name, "", localChatAvatarUrl = url))
        AvatarImageLoader.clear()
        AvatarImageLoader.attachProfileImageFetcher { _, _ -> Base64.getDecoder().decode(PICTURE_PNG) }
        try {
            composeRule.runOnUiThread {
                state.profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(PEER_B, metadata, name, url))
            }
            composeRule.setUiOtherContent {
                CompositionLocalProvider(LocalPeoplePictures provides rememberPeoplePictures(state)) {
                    if (newGroup) {
                        NewGroupCreationFlow(
                            appState = state,
                            onCreateCompletedOpen = { _, _ -> },
                            onClose = {},
                            onCreateSubmitted = { 0L },
                            onCreateFlowSuperseded = {},
                            initialMembers = selected,
                            onLeaveWhileCreating = {},
                        )
                    } else {
                        val title = if (reviewGroup == null) "Share user" else "Add members"
                        ContactPickerScreen(state, title, selected, {}, {}, reviewGroup = reviewGroup)
                    }
                }
            }
            composeRule.onNodeWithText(name).assertExists()
            composeRule.waitUntil(WAIT_MS) { AvatarImageLoader.peek(url) != null }
            if (newGroup) {
                composeRule.onNodeWithTag("new_group.continue").performClick()
                composeRule.waitForIdle()
            }
            val initials =
                if (reviewGroup == null) {
                    composeRule.onNodeWithText("O", useUnmergedTree = true)
                } else {
                    composeRule.onNodeWithTag(CONTACT_PICKER_CONFIRM_TAG).performClick()
                    composeRule.onNode(hasText("O") and hasAnyAncestor(isDialog()), useUnmergedTree = true)
                }
            initials.assertDoesNotExist()
            composeRule.runOnIdle { updatePickedOlderPicture(state, metadata, archived, localProfiles, removePicture) }
            initials.assertExists()
        } finally {
            AvatarImageLoader.clear()
            AvatarImageLoader.resetProfileImageFetcherForTests()
        }
    }

    private fun pickedOlderPictureState(
        metadata: UserProfileMetadataFfi,
        archived: AtomicBoolean,
        localProfiles: MutableMap<String, UserProfileMetadataFfi>,
    ): WhiteNoiseAppState =
        fixture.suggestionsState(
            olderProfile = metadata,
            localProfiles = localProfiles,
            profileDisplayName = { id -> if (id == PEER_B) awaitCancellation() else null },
        ) {
            listOf(presentedRow(LOADED), fixture.olderRow("Older group", archived.get()))
        }

    private fun updatePickedOlderPicture(
        state: WhiteNoiseAppState,
        metadata: UserProfileMetadataFfi,
        archived: AtomicBoolean,
        localProfiles: MutableMap<String, UserProfileMetadataFfi>,
        removePicture: Boolean,
    ) {
        if (removePicture) {
            // Rehydration after eviction may wait, but it cannot return the superseded profile.
            localProfiles.remove(PEER_B)
            removeAndEvictPeerPicture(state, metadata)
        } else {
            archived.set(true)
            fixture.controllers.single().applyLocalArchiveUpdate(group(OLDER).copy(archived = true))
        }
    }

    /** Renders the suggestions as every people picker does. */
    private fun collect(state: WhiteNoiseAppState) {
        composeRule.setContent {
            val result = rememberRecipientSuggestions(state, state.activeAccount?.accountIdHex)
            suggestions = result.candidates
            suggestionPictures = result.pictures
        }
        composeRule.waitForIdle()
    }

    private companion object {
        const val WAIT_MS = 5_000L
        const val PICTURE_PNG =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUB" + "AScY42YAAAAASUVORK5CYII="
    }
}
