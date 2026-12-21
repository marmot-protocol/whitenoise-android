package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.media.PresentationMemoryTrim
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.EmojiSetLibrary
import dev.ipf.whitenoise.android.state.ProfilePresentation
import dev.ipf.whitenoise.android.ui.InstalledEmojiPicker
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import dev.ipf.whitenoise.android.ui.conversation.composer.ConversationMentionPickerState
import dev.ipf.whitenoise.android.ui.conversation.composer.rememberConversationMentionPickerState
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.share.member
import dev.ipf.whitenoise.android.ui.share.profile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Verifies chat-open state holders do not subscribe the host screen to unrelated profile or emoji updates. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationOpenRecompositionIsolationTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun profileUpdatesDoNotRecomposeIdleBatchSelectionOrMentionPickerHost() {
        val appState =
            emptyAppState(profiles = mutableMapOf(PEER to profile("Public Peer"), OTHER to profile("Other Person")))
        val controller = ConversationController(appState, group("01".repeat(16)))
        controller.members = listOf(member(ACCOUNT_HEX, local = true), member(PEER, false), member(OTHER, false))
        appState.profiles.npubs.put(PEER, "npub1peer")
        appState.profiles.npubs.put(OTHER, "npub1other")
        appState.profiles.seedPresentationForTest(PEER, ProfilePresentation("Public Peer", avatarUrl = null))
        appState.profiles.seedPresentationForTest(OTHER, ProfilePresentation("Other Person", avatarUrl = null))
        val selectedMessages = mutableStateMapOf<String, BatchMessageSelection>()
        var hostRecompositions = 0
        lateinit var mentionState: ConversationMentionPickerState

        composeRule.setContent {
            hostRecompositions++
            rememberConversationBatchSelectionUiState(
                selectedMessages = selectedMessages,
                chatId = controller.group.groupIdHex,
                activeAccountRef = controller.boundAccountRef,
                runtimeGeneration = appState.runtimeGeneration,
                composerGate = ComposerGate.COMPOSER,
                restrictLocalActions = false,
                appState = appState,
            )
            mentionState = rememberConversationMentionPickerState(controller, appState, requestProfiles = false)
        }
        composeRule.waitForIdle()
        assertEquals(1, hostRecompositions)
        assertEquals("Public Peer", mentionState.candidates.single { it.accountIdHex == PEER }.displayName)

        composeRule.runOnUiThread {
            appState.setContactNickname(PEER, "Updated Peer")
        }
        composeRule.waitForIdle()

        assertEquals(
            "Host screen must not recompose on background profile revision changes",
            1,
            hostRecompositions,
        )
        assertEquals("Updated Peer", mentionState.candidates.single { it.accountIdHex == PEER }.displayName)
    }

    @Test
    fun emojiSetLibraryCachesInstalledPickerPerOwnerAndInvalidatesCleanly() {
        val library = EmojiSetLibrary()
        val picker = InstalledEmojiPicker(emptyMap()) { null }
        val revision = library.revision
        val epoch = library.cacheEpoch()

        assertNull(library.cachedPicker("acct-a", generation = 1, revision = revision))
        library.putPicker("acct-a", generation = 1, revision = revision, epoch = epoch, picker = picker)
        assertSame(picker, library.cachedPicker("acct-a", generation = 1, revision = revision))
        assertNull(library.cachedPicker("acct-b", generation = 1, revision = revision))
        assertNull(library.cachedPicker("acct-a", generation = 2, revision = revision))

        library.invalidate()
        assertNull(library.cachedPicker("acct-a", generation = 1, revision = revision))
        assertNull(library.cachedPicker("acct-a", generation = 1, revision = library.revision))
        // Stale pre-invalidation epoch cannot repopulate the cache.
        library.putPicker("acct-a", generation = 1, revision = library.revision, epoch = epoch, picker = picker)
        assertNull(library.cachedPicker("acct-a", generation = 1, revision = library.revision))
    }

    @Test
    fun emojiSetLibraryClearsOnAccountSwitchMemoryTrimAndAccountForget() {
        val appState = emptyAppState()
        val library = appState.emojiSetLibrary
        val picker = InstalledEmojiPicker(emptyMap()) { null }
        val rev = library.revision

        val epoch1 = library.cacheEpoch()
        library.putPicker("acct-a", generation = 1, revision = rev, epoch = epoch1, picker = picker)
        composeRule.runOnUiThread { appState.clearCrossAccountCachesForTest() }
        assertNull(library.cachedPicker("acct-a", generation = 1, revision = rev))
        library.putPicker("acct-a", generation = 1, revision = rev, epoch = epoch1, picker = picker)
        assertNull(library.cachedPicker("acct-a", generation = 1, revision = rev))

        val epoch2 = library.cacheEpoch()
        library.putPicker("acct-a", generation = 1, revision = rev, epoch = epoch2, picker = picker)
        composeRule.runOnUiThread { appState.trimPresentationMemory(PresentationMemoryTrim.EMPTY) }
        assertNull(library.cachedPicker("acct-a", generation = 1, revision = rev))

        val epoch3 = library.cacheEpoch()
        library.markDiscovered("acct-a", generation = 1)
        library.putPicker("acct-a", generation = 1, revision = rev, epoch = epoch3, picker = picker)
        library.forgetAccount("acct-a")
        assertNull(library.cachedPicker("acct-a", generation = 1, revision = rev))
        assertFalse(library.hasDiscovered("acct-a", generation = 1))
        library.putPicker("acct-a", generation = 1, revision = rev, epoch = epoch3, picker = picker)
        assertNull(library.cachedPicker("acct-a", generation = 1, revision = rev))
    }

    private companion object {
        val PEER = "b0".repeat(32)
        val OTHER = "c0".repeat(32)
    }
}
