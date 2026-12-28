package dev.ipf.whitenoise.android.ui.navigation

import dev.ipf.whitenoise.android.ui.conversation.landsAsSearchResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Profile last-message jumps reuse search-result availability, Retry and landing behavior (#4892). */
class ProfileLastMessageNavigationTest {
    /** Covers the regular group-open action when there is no message to reveal. */
    @Test fun noFocusOpensPlainly() {
        assertEquals(
            ConversationOpenContext(),
            profileConversationOpenContext(focusMessageId = null, previousFocusRequestId = 7L),
        )
    }

    /** Reopening an existing direct chat uses the Chats-row reveal while its first history page loads. */
    @Test fun existingDirectChatUsesChatListReveal() {
        assertEquals(
            ConversationOpenContext(chatListOpen = true),
            profileConversationOpenContext(null, previousFocusRequestId = 7L, existingDirectChat = true),
        )
        assertFalse(
            profileConversationOpenContext("message", previousFocusRequestId = 7L, existingDirectChat = true)
                .chatListOpen,
        )
    }

    /** Checks that a profile tap gets a fresh focus request after a search open. */
    @Test fun focusIsCanonicalizedAndContinuesTheOpenContextIdSeries() {
        val first = profileConversationOpenContext("  ABCDEF0123  ", previousFocusRequestId = 4L)
        val second = profileConversationOpenContext("abcdef0123", previousFocusRequestId = first.focusMessageRequestId)

        assertEquals("abcdef0123", first.focusMessageId)
        assertTrue(first.focusFromSearch)
        assertTrue(landsAsSearchResult(first.focusMessageId, first.focusFromSearch, first.ttsFocusSessionId))
        assertFalse(first.chatListOpen)
        assertEquals(5L, first.focusMessageRequestId)
        assertEquals(6L, second.focusMessageRequestId)
    }

    /**
     * A search open and a later profile jump in the same mounted chat must never share a request id:
     * the focus effect keys on it, so a reused id leaves the tap silently doing nothing (#5525 review).
     */
    @Test fun profileJumpNeverReusesAListOfOpenRequestId() {
        // A plain chat-list open leaves id 0; the search-result open for message M takes 1.
        val searchOpen =
            ConversationOpenContext(
                focusMessageId = "m1",
                focusFromSearch = true,
                focusMessageRequestId = 1L,
            )
        val jump =
            profileConversationOpenContext(
                "M1",
                previousFocusRequestId = searchOpen.focusMessageRequestId,
            )

        assertEquals("m1", jump.focusMessageId)
        assertNotEquals(searchOpen.focusMessageRequestId, jump.focusMessageRequestId)
    }

    /** Only the roster case — same conversation under open details — reveals and offers a return. */
    @Test fun revealOnlyForSameChatJumpWithDetailsOpen() {
        val target = conversation("account", "group")
        assertEquals(
            ProfileConversationReveal(revealTranscript = true, returnToGroupDetails = true),
            profileConversationReveal(target, target, detailsOpen = true, focusMessageId = "m1"),
        )
        // A bubble profile opens with details closed: nothing to reveal, no return invented.
        assertFalse(
            profileConversationReveal(target, target, detailsOpen = false, focusMessageId = "m1")
                .revealTranscript,
        )
        // Plain profile opens carry no focus id.
        assertFalse(
            profileConversationReveal(target, target, detailsOpen = true, focusMessageId = null)
                .returnToGroupDetails,
        )
        // Another group, another account, or no conversation open yet: a fresh transcript lands.
        assertFalse(
            profileConversationReveal(
                conversation("account", "other-group"),
                target,
                detailsOpen = true,
                focusMessageId = "m1",
            ).revealTranscript,
        )
        assertFalse(
            profileConversationReveal(
                conversation("other-account", "group"),
                target,
                detailsOpen = true,
                focusMessageId = "m1",
            ).revealTranscript,
        )
        assertFalse(
            profileConversationReveal(
                current = null,
                target = target,
                detailsOpen = true,
                focusMessageId = "m1",
            ).revealTranscript,
        )
    }

    /** A plain Message action must show the current DM's composer even when its details remain mounted. */
    @Test fun existingDirectChatRevealsItsTranscriptWithoutReturningToDetails() {
        val current = conversation("account", "dm")
        val target = current.copy(open = ConversationOpenContext(chatListOpen = true))

        assertEquals(
            ProfileConversationReveal(revealTranscript = true, returnToGroupDetails = false),
            profileConversationReveal(current, target, detailsOpen = true, focusMessageId = null),
        )
        assertFalse(
            profileConversationReveal(
                conversation("other-account", "dm"),
                target,
                detailsOpen = true,
                focusMessageId = null,
            ).revealTranscript,
        )
    }

    /** Creates the minimal conversation row the shell uses to resolve an open action. */
    private fun conversation(
        accountRef: String,
        groupIdHex: String,
    ) = ShellRoute.Conversation(accountRef = accountRef, groupIdHex = groupIdHex, open = ConversationOpenContext())
}
