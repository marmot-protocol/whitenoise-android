package dev.ipf.whitenoise.android.widget

import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.marmotkit.ChatListWindowSnapshotFfi
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Read one bounded native snapshot in the widget's selected view. */
internal suspend fun widgetWindowRows(
    account: String,
    unreadOnly: Boolean,
    accountDisplayTitle: String? = null,
    readWindow: suspend (ChatListViewFfi, UInt) -> ChatListWindowSnapshotFfi?,
): List<ConversationWidgetRow> {
    val view = if (unreadOnly) ChatListViewFfi.UNREAD else ChatListViewFfi.CHATS
    return checkNotNull(readWindow(view, MAX_WIDGET_ROWS.toUInt())).rows.map { presented ->
        val row = presented.row
        ConversationWidgetRow(
            account,
            row.groupIdHex,
            ProfileSanitizer.displayName(row.groupName).orEmpty(),
            row.hasUnread || row.manuallyMarkedUnread,
            activity = row.activitySortAt,
            accountDisplayTitle = accountDisplayTitle,
        )
    }
}

/** Account count does not limit inclusion; only the retained display rows are capped. */
internal suspend fun widgetAccountRows(
    choice: ConversationWidgetChoice,
    accounts: Set<String>,
    read: suspend (String) -> List<ConversationWidgetRow>,
): List<ConversationWidgetRow> {
    val selected = if (choice.allAccounts) accounts else setOf(choice.account)
    var rows = emptyList<ConversationWidgetRow>()
    for (account in selected) {
        currentCoroutineContext().ensureActive()
        rows = selectConversationWidgetRows(choice, accounts, true, rows + read(account), MAX_WIDGET_ROWS)
    }
    return rows
}
