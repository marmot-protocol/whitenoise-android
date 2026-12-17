package dev.ipf.whitenoise.android.ui.navigation

import dev.ipf.whitenoise.android.ui.conversation.landsAsSearchResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Profile last-message jumps reuse search-result availability, Retry and landing behavior (#4892). */
class ProfileLastMessageNavigationTest {
    @Test fun noFocusOpensPlainly() {
        assertEquals(ConversationOpenContext(), profileConversationOpenContext(focusMessageId = null))
    }

    @Test fun focusIsCanonicalizedWithAFreshRequestId() {
        val first = profileConversationOpenContext("  ABCDEF0123  ")
        val second = profileConversationOpenContext("abcdef0123")

        assertEquals("abcdef0123", first.focusMessageId)
        assertTrue(first.focusFromSearch)
        assertTrue(landsAsSearchResult(first.focusMessageId, first.focusFromSearch, first.ttsFocusSessionId))
        assertFalse(first.chatListOpen)
        assertTrue(first.focusMessageRequestId > 0L)
        assertTrue(second.focusMessageRequestId > first.focusMessageRequestId)
    }

    /** Only the roster case — same conversation under open details — reveals and offers a return. */
    @Test fun revealOnlyForSameChatJumpWithDetailsOpen() {
        val target = conversation("account", "group")
        assertEquals(
            ProfileLastMessageReveal(revealTranscript = true, returnToGroupDetails = true),
            profileLastMessageReveal(target, target, detailsOpen = true, focusMessageId = "m1"),
        )
        // A bubble profile opens with details closed: nothing to reveal, no return invented.
        assertFalse(
            profileLastMessageReveal(target, target, detailsOpen = false, focusMessageId = "m1")
                .revealTranscript,
        )
        // Plain profile opens carry no focus id.
        assertFalse(
            profileLastMessageReveal(target, target, detailsOpen = true, focusMessageId = null)
                .returnToGroupDetails,
        )
        // Another group, another account, or no conversation open yet: a fresh transcript lands.
        assertFalse(
            profileLastMessageReveal(
                conversation("account", "other-group"),
                target,
                detailsOpen = true,
                focusMessageId = "m1",
            ).revealTranscript,
        )
        assertFalse(
            profileLastMessageReveal(
                conversation("other-account", "group"),
                target,
                detailsOpen = true,
                focusMessageId = "m1",
            ).revealTranscript,
        )
        assertFalse(
            profileLastMessageReveal(
                current = null,
                target = target,
                detailsOpen = true,
                focusMessageId = "m1",
            ).revealTranscript,
        )
    }

    private fun conversation(
        accountRef: String,
        groupIdHex: String,
    ) = ShellRoute.Conversation(accountRef = accountRef, groupIdHex = groupIdHex, open = ConversationOpenContext())
}
