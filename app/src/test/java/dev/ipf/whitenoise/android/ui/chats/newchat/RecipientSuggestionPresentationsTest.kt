package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.PicturePermission
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.AccountSwitchProfileSeed
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.applyLocalArchiveUpdate
import dev.ipf.whitenoise.android.state.presentedRow
import dev.ipf.whitenoise.android.ui.chats.newchat.RecipientSuggestionsFixture.Companion.LOADED
import dev.ipf.whitenoise.android.ui.chats.newchat.RecipientSuggestionsFixture.Companion.OLDER
import dev.ipf.whitenoise.android.ui.common.LocalPeoplePictures
import dev.ipf.whitenoise.android.ui.common.rememberPeoplePictures
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.PEER_B
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.share.member
import dev.ipf.whitenoise.android.ui.share.profile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Base64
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

    /** A checked New group suggestion keeps its older chat's picture permission. */
    @Test
    fun newGroupKeepsThePickedOlderPictureUntilArchive() = pickedOlderPicture(newGroup = true)

    /** Share user keeps the same picture permission when the picked row moves above Contacts. */
    @Test
    fun shareUserKeepsThePickedOlderPictureUntilArchive() = pickedOlderPicture()

    /** Add members keeps the same permission when the checked row uses the public group review identity. */
    @Test
    fun addMembersKeepsThePickedOlderPictureUntilArchive() {
        val group = MemberReviewGroup(LOADED, "Active group", colorSeed = LOADED)
        pickedOlderPicture(reviewGroup = group)
    }

    private fun pickedOlderPicture(
        newGroup: Boolean = false,
        reviewGroup: MemberReviewGroup? = null,
    ) {
        val name = "Older peer"
        val url = "https://example.test/checked-older.png"
        val metadata = profile(displayName = name, name = name).copy(picture = url)
        val archived = AtomicBoolean(false)
        val state =
            fixture.suggestionsState(olderProfile = metadata) {
                listOf(presentedRow(LOADED), fixture.olderRow("Older group", archived.get()))
            }
        val selected = mutableStateListOf(RecipientSearch.Candidate(PEER_B, name, ""))
        AvatarImageLoader.clear()
        AvatarImageLoader.attachProfileImageFetcher { _, _ -> Base64.getDecoder().decode(PICTURE_PNG) }
        try {
            composeRule.runOnUiThread {
                state.profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(PEER_B, metadata, name, url))
            }
            composeRule.setUiOtherContent {
                CompositionLocalProvider(LocalPeoplePictures provides rememberPeoplePictures(state)) {
                    if (newGroup) {
                        NewGroupRecipientPickerScreen(state, selected, {}, {})
                    } else {
                        val title = if (reviewGroup == null) "Share user" else "Add members"
                        ContactPickerScreen(state, title, selected, {}, {}, reviewGroup = reviewGroup)
                    }
                }
            }
            composeRule.onNodeWithText(name).assertExists()
            composeRule.waitUntil(WAIT_MS) { AvatarImageLoader.peek(url) != null }
            composeRule.onNodeWithText("O", useUnmergedTree = true).assertDoesNotExist()
            composeRule.runOnIdle {
                archived.set(true)
                fixture.controllers.single().applyLocalArchiveUpdate(group(OLDER).copy(archived = true))
            }
            composeRule.onNodeWithText(name).assertExists()
            composeRule.onNodeWithText("O", useUnmergedTree = true).assertExists()
        } finally {
            AvatarImageLoader.clear()
            AvatarImageLoader.resetProfileImageFetcherForTests()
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
