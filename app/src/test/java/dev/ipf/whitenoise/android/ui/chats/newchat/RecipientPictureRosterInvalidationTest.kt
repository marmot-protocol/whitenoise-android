package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.whitenoise.android.core.PicturePermission
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.foldGroupRecordForTest
import dev.ipf.whitenoise.android.state.presentedRow
import dev.ipf.whitenoise.android.state.replacePresentedChatRows
import dev.ipf.whitenoise.android.ui.chats.newchat.RecipientSuggestionsFixture.Companion.LOADED
import dev.ipf.whitenoise.android.ui.chats.newchat.RecipientSuggestionsFixture.Companion.OLDER
import dev.ipf.whitenoise.android.ui.share.PEER_A
import dev.ipf.whitenoise.android.ui.share.PEER_B
import dev.ipf.whitenoise.android.ui.share.group
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Rechecks queued picker picture permission when a direct chat's known roster is invalidated. */
@RunWith(RobolectricTestRunner::class)
class RecipientPictureRosterInvalidationTest {
    @get:Rule val composeRule = createComposeRule()
    private val fixture = RecipientSuggestionsFixture()
    private lateinit var suggestionPictures: PicturePermission

    /** Stops the controller and state scopes a test started. */
    @After
    fun releaseFixtureOwners() = fixture.close()

    /** A retained direct peer loses roster permission before the picker can recompose. */
    @Test
    fun queuedRetainedDirectPictureStopsAfterRosterInvalidation() {
        val retained = presentedRow(LOADED)
        val direct =
            retained.copy(
                row = retained.row.copy(groupName = "", conversationKind = ChatConversationKindFfi.DIRECT),
                presentation = retained.presentation.copy(peerId = PEER_A),
            )
        val roster = CompletableDeferred<List<AppGroupMemberRecordFfi>>()
        val state = fixture.suggestionsState(retainedRoster = roster::await)
        val controller = fixture.controllers.single()
        controller.replacePresentedChatRows(listOf(direct))
        collect(state)

        composeRule.runOnIdle {
            val permission = suggestionPictures
            assertTrue(permission.allows(PEER_A))
            assertTrue(controller.hasMemberSnapshot(LOADED))
            controller.foldGroupRecordForTest(group(LOADED).copy(name = ""))
            assertFalse(controller.hasMemberSnapshot(LOADED))
            assertFalse("a stale native peer cannot stand in for the invalidated roster", permission.allows(PEER_A))
            controller.applyLocalGroupDetails(group(LOADED).copy(name = ""), fixture.roster(PEER_C))
            assertFalse("the replacement roster omits the native peer", permission.allows(PEER_A))
            assertTrue("the current roster can still grant permission", permission.allows(PEER_C))
        }
    }

    /** Off-window direct evidence stays invalidated when the retained window replaces its rows. */
    @Test
    fun queuedOlderDirectPictureStopsAfterRosterInvalidation() {
        val retained = presentedRow(LOADED)
        val older = fixture.olderRow("", archived = false)
        val direct = older.copy(presentation = older.presentation.copy(peerId = PEER_B))
        val state = fixture.suggestionsState(olderName = "", presented = { listOf(retained, direct) })
        val controller = fixture.controllers.single()
        collect(state)
        composeRule.waitUntil(WAIT_MS) { controller.hasMemberSnapshot(OLDER) && suggestionPictures.allows(PEER_B) }

        composeRule.runOnIdle {
            val permission = suggestionPictures
            assertFalse(controller.containsGroup(OLDER))
            controller.foldGroupRecordForTest(group(OLDER).copy(name = ""))
            assertFalse(controller.hasMemberSnapshot(OLDER))
            assertFalse("an invalidated older roster cannot fall back to its native peer", permission.allows(PEER_B))
            controller.replacePresentedChatRows(listOf(retained))
            assertFalse("refreshing the window does not reauthorize the older peer", permission.allows(PEER_B))
            controller.applyLocalGroupDetails(group(OLDER).copy(name = ""), fixture.roster(PEER_B))
            assertTrue("a fresh older roster can authorize the same peer", permission.allows(PEER_B))
        }
    }

    /** A membership update revokes a retained direct peer while its first roster read is held. */
    @Test
    fun queuedRetainedDirectPictureStopsDuringFirstRosterRead() {
        val retained = presentedRow(LOADED)
        val direct =
            retained.copy(
                row = retained.row.copy(groupName = "", conversationKind = ChatConversationKindFfi.DIRECT),
                presentation = retained.presentation.copy(peerId = PEER_A),
            )
        val rosterRequested = CompletableDeferred<Unit>()
        val roster = CompletableDeferred<List<AppGroupMemberRecordFfi>>()
        val state =
            fixture.suggestionsState(
                seedRetainedRoster = false,
                retainedRoster = {
                    rosterRequested.complete(Unit)
                    roster.await()
                },
            )
        val controller = fixture.controllers.single()
        controller.replacePresentedChatRows(listOf(direct))
        collect(state)
        composeRule.waitUntil(WAIT_MS) { rosterRequested.isCompleted }

        composeRule.runOnIdle {
            val permission = suggestionPictures
            assertFalse(controller.hasMemberSnapshot(LOADED))
            assertTrue(permission.allows(PEER_A))
            controller.foldGroupRecordForTest(group(LOADED).copy(name = ""))
            assertFalse("a group update revokes the retained peer during the first read", permission.allows(PEER_A))
            controller.applyLocalGroupDetails(group(LOADED).copy(name = ""), fixture.roster(PEER_A))
            assertTrue("a fresh retained roster can authorize the same peer", permission.allows(PEER_A))
        }
    }

    /** A membership update revokes an off-window direct peer while its first roster read is held. */
    @Test
    fun queuedOlderDirectPictureStopsDuringFirstRosterRead() {
        val rosterRequested = CompletableDeferred<Unit>()
        val roster = CompletableDeferred<List<AppGroupMemberRecordFfi>>()
        val older = fixture.olderRow("", archived = false)
        val direct = older.copy(presentation = older.presentation.copy(peerId = PEER_B))
        val state =
            fixture.suggestionsState(
                olderName = "",
                olderRoster = {
                    rosterRequested.complete(Unit)
                    roster.await()
                },
                presented = { listOf(presentedRow(LOADED), direct) },
            )
        val controller = fixture.controllers.single()
        collect(state)
        composeRule.waitUntil(WAIT_MS) { rosterRequested.isCompleted }

        composeRule.runOnIdle {
            val permission = suggestionPictures
            assertFalse(controller.containsGroup(OLDER))
            assertFalse(controller.hasMemberSnapshot(OLDER))
            assertTrue(permission.allows(PEER_B))
            controller.foldGroupRecordForTest(group(OLDER).copy(name = ""))
            assertFalse("a group update revokes the older peer during the first read", permission.allows(PEER_B))
            controller.applyLocalGroupDetails(group(OLDER).copy(name = ""), fixture.roster(PEER_B))
            assertTrue("a fresh older roster can authorize the same peer", permission.allows(PEER_B))
        }
    }

    /** Captures the same permission object the picker passes to image requests. */
    private fun collect(state: WhiteNoiseAppState) {
        composeRule.setContent {
            suggestionPictures = rememberRecipientSuggestions(state, state.activeAccount?.accountIdHex).pictures
        }
        composeRule.waitForIdle()
    }

    private companion object {
        const val WAIT_MS = 5_000L
        val PEER_C = "d7".repeat(32)
    }
}
