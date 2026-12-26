package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.neverEqualPolicy
import androidx.compose.runtime.setValue

/**
 * The chat lists whose rows and records say whether a chat withholds its pictures (#6279): the one [attachedTo] an
 * account, and those a picker shows for another account.
 */
internal class AnsweringChatLists(
    private val attachedTo: (String?) -> ChatsController?,
) {
    private val attached = mutableStateOf(Unit, neverEqualPolicy())
    private var pickerLists by mutableStateOf<List<ChatsController>>(emptyList())

    /** Tells every reader of [forAccount] that another list may be attached now. */
    fun attachedListChanged() {
        attached.value = Unit
    }

    /** Lets [list], which a picker shows for another account, answer for that account's chats while it is [shown]. */
    fun showInPicker(
        list: ChatsController,
        shown: Boolean,
    ) {
        pickerLists = if (shown) pickerLists + list else pickerLists - list
    }

    /** The list that answers for the chats of [accountRef]. A caller in a snapshot learns when another takes over. */
    fun forAccount(accountRef: String?): ChatsController? {
        attached.value
        return attachedTo(accountRef) ?: pickerLists.firstOrNull { it.boundAccountRef == accountRef }
    }
}
