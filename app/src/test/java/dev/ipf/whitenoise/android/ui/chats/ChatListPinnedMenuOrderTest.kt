package dev.ipf.whitenoise.android.ui.chats

import dev.ipf.whitenoise.android.state.chatListItemFromProjection
import dev.ipf.whitenoise.android.state.chatRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatListPinnedMenuOrderTest {
    /** The loaded menu order uses native positions, retaining ties and placing missing positions last. */
    @Test
    fun menuOrderKeepsOnlyLoadedPinsInStablePositionOrder() {
        val missingPosition = chatListItemFromProjection(chatRow("aa").copy(pinned = true))
        val later = chatListItemFromProjection(chatRow("bb").copy(pinned = true, pinnedPosition = 3u))
        val unpinned = chatListItemFromProjection(chatRow("cc").copy(pinnedPosition = 0u))
        val first = chatListItemFromProjection(chatRow("dd").copy(pinned = true, pinnedPosition = 1u))
        val tied = chatListItemFromProjection(chatRow("ee").copy(pinned = true, pinnedPosition = 1u))
        val items = listOf(missingPosition, later, unpinned, first, tied)

        assertEquals(listOf("dd", "ee", "bb", "aa"), chatListPinnedOrder(items))
    }

    /** The menu resolves loaded pins by group ID and excludes unpinned or unloaded rows. */
    @Test
    fun menuIndexMatchesGroupIdsIgnoringCaseAndRequiresALoadedPin() {
        val first = chatListItemFromProjection(chatRow("aa").copy(pinned = true, pinnedPosition = 0u))
        val second = chatListItemFromProjection(chatRow("bb").copy(pinned = true, pinnedPosition = 1u))
        val unloaded = chatListItemFromProjection(chatRow("cc").copy(pinned = true, pinnedPosition = 2u))
        val unpinned = chatListItemFromProjection(chatRow("bb"))
        val uppercaseFirst = first.copy(group = first.group.copy(groupIdHex = "AA"))
        val order = chatListPinnedOrder(listOf(second, uppercaseFirst))

        assertEquals(listOf("aa", "bb"), order)
        assertEquals(0, chatListPinnedIndex(order, uppercaseFirst))
        assertEquals(1, chatListPinnedIndex(order, second))
        assertNull(chatListPinnedIndex(order, unloaded))
        assertNull(chatListPinnedIndex(order, unpinned))
    }
}
