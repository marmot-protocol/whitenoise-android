package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.core.MentionComposer
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.share.member
import dev.ipf.whitenoise.android.ui.share.profile
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Mention candidates show and filter by the viewer's private nickname for a member, not the public name. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationMentionPickerStateCoverageTest {
    @get:Rule val composeRule = createComposeRule()

    /** A member's private nickname is the candidate's label and the text the picker filters on. */
    @Test
    fun mentionCandidatesUseThePrivateNicknameForLabelsAndFiltering() {
        val appState =
            emptyAppState(profiles = mutableMapOf(PEER to profile("Public Peer"), OTHER to profile("Other Person")))
        val controller = ConversationController(appState, group("01".repeat(16)))
        controller.members = listOf(member(ACCOUNT_HEX, local = true), member(PEER, false), member(OTHER, false))
        appState.setContactNickname(PEER, "Private Peer")
        // Candidates need a displayable npub, which a runtime-less app state reads from its cache.
        appState.profiles.npubs.put(PEER, "npub1peer")
        appState.profiles.npubs.put(OTHER, "npub1other")
        lateinit var state: ConversationMentionPickerState

        composeRule.setContent { state = rememberConversationMentionPickerState(controller, appState, false) }

        composeRule.runOnIdle {
            assertEquals("Private Peer", state.candidates.single { it.accountIdHex == PEER }.displayName)
            assertEquals(listOf(PEER), MentionComposer.filter("private", state.candidates).map { it.accountIdHex })
        }
    }

    private companion object {
        val PEER = "b0".repeat(32)
        val OTHER = "c0".repeat(32)
    }
}
