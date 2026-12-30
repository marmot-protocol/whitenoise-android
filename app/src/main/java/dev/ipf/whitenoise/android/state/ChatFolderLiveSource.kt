package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select

/** Folder presentation switches sources without retiring account-owned mutations or reconnecting the account. */
internal class ChatFolderLiveSource {
    /** Whether the selected folder needs every chat, set by the shell from the folder's sort and query. */
    val complete = MutableStateFlow(false)

    /**
     * How many shown screens count folders over every chat, such as Settings → Chat folders while the account has a
     * folder MarmotKit cannot query natively (#6387). Each holds one while it is shown.
     */
    val countDemand = MutableStateFlow(0)

    /** Whether the list should read every chat now: the selected folder or a counting screen asks for it. */
    val wantsComplete: Boolean
        get() = complete.value || countDemand.value > 0

    /**
     * The selected folder's native query. Its windows open and close beside the plain ones without reopening them,
     * so its chats load beyond the plain windows (#3652).
     */
    val folder = MutableStateFlow<ChatFolderQuery?>(null)

    /** Retires the current receive pair promptly, awaiting cancellation before the owner closes its handles. */
    suspend fun receiveUntilChanged(
        expected: Boolean,
        receive: suspend () -> Unit,
    ): Boolean =
        coroutineScope {
            val stream =
                async {
                    receive()
                    false
                }
            val changed =
                async {
                    combine(complete, countDemand) { selected, counting -> selected || counting > 0 }
                        .first { it != expected }
                    true
                }
            try {
                select {
                    changed.onAwait { it }
                    stream.onAwait { it }
                }
            } finally {
                stream.cancel()
                changed.cancel()
            }
        }
}

/** Alternate folder ordering needs every native row; bounded recent windows remain the default. */
internal suspend fun ChatListLiveSubscriptions.openFolderSource(
    account: String,
    complete: Boolean,
): ChatListWindowSet =
    if (complete) {
        ChatListWindowSet.openComplete(account, requireNotNull(openPresentedChatList))
    } else {
        ChatListWindowSet.open(account, openPresentedChatList, openWindow = openChatListWindow)
    }
