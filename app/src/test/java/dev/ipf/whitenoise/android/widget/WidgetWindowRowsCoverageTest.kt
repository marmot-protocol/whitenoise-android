package dev.ipf.whitenoise.android.widget

import dev.ipf.marmotkit.ChatListAnchorOutcomeFfi
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.marmotkit.ChatListWindowSnapshotFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.whitenoise.android.state.presentedRow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetWindowRowsCoverageTest {
    /** The native Unread view returns matching rows in one snapshot, including manual reminders. */
    @Test
    fun unreadUsesOneBoundedNativeSnapshot() =
        runTest {
            val olderUnread = presentedRow("older-unread").let { it.copy(row = it.row.copy(hasUnread = true)) }
            val marked = presentedRow("marked").let { it.copy(row = it.row.copy(manuallyMarkedUnread = true)) }
            val windows = mutableListOf<Pair<ChatListViewFfi, UInt>>()
            val rows =
                widgetWindowRows("account", unreadOnly = true, accountDisplayTitle = "Profile") { view, limit ->
                    windows += view to limit
                    snapshot(view, listOf(olderUnread, marked), hasMoreAfter = true)
                }
            assertEquals(listOf(ChatListViewFfi.UNREAD to MAX_WIDGET_ROWS.toUInt()), windows)
            assertEquals(listOf("older-unread", "marked"), rows.map { it.group })
            assertTrue(rows.all { it.unread && it.preview == null && it.accountDisplayTitle == "Profile" })
        }

    /** Recent uses the same bound on the unfiltered Chats view. */
    @Test
    fun recentUsesOneBoundedNativeSnapshot() =
        runTest {
            val recent = List(MAX_WIDGET_ROWS) { presentedRow("recent-$it") }
            val windows = mutableListOf<Pair<ChatListViewFfi, UInt>>()
            val rows =
                widgetWindowRows("account", unreadOnly = false) { view, limit ->
                    windows += view to limit
                    snapshot(view, recent, hasMoreAfter = true)
                }
            assertEquals(listOf(ChatListViewFfi.CHATS to MAX_WIDGET_ROWS.toUInt()), windows)
            assertEquals(recent.map { it.row.groupIdHex }, rows.map { it.group })
            assertTrue(rows.none { it.unread })
        }

    @Test
    fun allAccountsIncludesUnreadBeyondTheEighthAccount() =
        runTest {
            val accounts = (1..9).map { "account-$it" }.toSet()
            val queried = mutableListOf<String>()
            val choice = ConversationWidgetChoice("account-1", allAccounts = true, unreadOnly = true)
            val rows =
                widgetAccountRows(choice, accounts) {
                    queried.add(it)
                    if (it == "account-9") listOf(ConversationWidgetRow(it, "older", "Unread", true)) else emptyList()
                }
            assertEquals(accounts.toList(), queried)
            assertEquals(listOf("account-9"), rows.map { it.account })
        }

    @Test
    fun allAccountsRetainsOnlyTheMostRecentWidgetCapacityAcrossAccounts() =
        runTest {
            val accounts = (1..10).map { "account-$it" }.toSet()
            val rows =
                widgetAccountRows(ConversationWidgetChoice("account-1", allAccounts = true), accounts) { account ->
                    val activity = account.substringAfter('-').toULong()
                    listOf(ConversationWidgetRow(account, "same-id", account, false, activity = activity))
                }
            assertEquals(MAX_WIDGET_ROWS, rows.size)
            assertEquals((10 downTo 3).map { "account-$it" }, rows.map { it.account })
        }
}

/** Supplies the initial frame without exposing anchor or paging commands. */
private fun snapshot(
    view: ChatListViewFfi,
    rows: List<PresentedChatRowFfi>,
    hasMoreAfter: Boolean,
) = ChatListWindowSnapshotFfi(
    subscriptionGeneration = "widget-test",
    sequence = 1uL,
    view = view,
    rows = rows,
    hasMoreBefore = false,
    hasMoreAfter = hasMoreAfter,
    anchor = ChatListAnchorOutcomeFfi.Top,
)
