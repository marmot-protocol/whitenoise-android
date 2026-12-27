package dev.ipf.whitenoise.android.ui.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which panes the window shows for the stop the person chose (#6449). */
class ChatPaneStopsTest {
    /** A window without room for two panes shows one, whatever was chosen, so a phone held upright is unchanged. */
    @Test fun aNarrowWindowIgnoresTheChosenStop() {
        ChatPaneStop.entries.forEach { chosen ->
            val open = panes(chosen, room = false, conversationOpen = true)
            assertEquals("open at $chosen", ChatPaneStop.ConversationOnly, open.visible)
            assertFalse(open.listShown)
            val closed = panes(chosen, room = false, conversationOpen = false)
            assertEquals("closed at $chosen", ChatPaneStop.ListOnly, closed.visible)
            assertTrue((open.offered + closed.offered).isEmpty())
        }
    }

    /** With an open chat the window shows what was chosen and offers all three stops. */
    @Test fun aWideWindowShowsTheChosenStop() {
        ChatPaneStop.entries.forEach { chosen ->
            val shown = panes(chosen, room = true, conversationOpen = true)
            assertEquals(chosen, shown.visible)
            assertEquals(ChatPaneStop.entries, shown.offered)
        }
    }

    /** Without an open chat there is nothing to fill the window with, so closing it uncovers the full-width list. */
    @Test fun closingTheChatInChatOnlyShowsTheList() {
        val closed = panes(ChatPaneStop.ConversationOnly, room = true, conversationOpen = false)
        assertEquals(ChatPaneStop.ListOnly, closed.visible)
        assertEquals(listOf(ChatPaneStop.ListOnly, ChatPaneStop.Both), closed.offered)
    }

    /** A half-open foldable keeps a pane on either side of the hinge and has no handle. */
    @Test fun aHalfOpenHingeKeepsBothPanes() {
        ChatPaneStop.entries.forEach { chosen ->
            val folded = chatPanes(chosen, room = true, hinged = true, conversationOpen = true)
            assertEquals(ChatPaneStop.Both, folded.visible)
            assertTrue(folded.offered.isEmpty())
        }
    }

    /** Opening a chat uncovers it only when the list covers it. */
    @Test fun openingAChatLeavesListOnlyAndKeepsTheOtherStops() {
        val expected =
            mapOf(
                ChatPaneStop.ListOnly to ChatPaneStop.ConversationOnly,
                ChatPaneStop.Both to ChatPaneStop.Both,
                ChatPaneStop.ConversationOnly to ChatPaneStop.ConversationOnly,
            )
        expected.forEach { (before, after) ->
            val stops = ChatPaneStops().apply { chosen = before }
            stops.revealConversation()
            assertEquals(after, stops.chosen)
        }
    }

    /** A window that shows the chat anyway, upright or folded half open, does not change the stop of the other one. */
    @Test fun openingAChatWithoutADividerKeepsTheStop() {
        val stops =
            ChatPaneStops().apply {
                chosen = ChatPaneStop.ListOnly
                adjustable = false
            }
        stops.revealConversation()
        assertEquals(ChatPaneStop.ListOnly, stops.chosen)
    }

    /** Runs [chatPanes] for a window without a hinge. */
    private fun panes(
        chosen: ChatPaneStop,
        room: Boolean,
        conversationOpen: Boolean,
    ) = chatPanes(chosen, room, hinged = false, conversationOpen = conversationOpen)
}
