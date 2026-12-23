package dev.ipf.whitenoise.android.state

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.AppGroupRecordFfi

/**
 * Text typed in one conversation's editors that has not been sent or saved. It lives in memory with the conversation
 * controller, which App Lock and Activity recreation keep while they take the screen away. One controller serves one
 * account and group, so an edit can never appear in another.
 */
internal class ConversationUnsavedEdits {
    private var editedMessageId by mutableStateOf<String?>(null)
    private var messageRevision: TextFieldValue? = null
    private var messageEditor: Any? = null

    /** The sent message being edited. Cancelling, sending or moving to another message drops the typed revision. */
    var messageId: String?
        get() = editedMessageId
        set(value) {
            if (value != editedMessageId) messageRevision = null
            editedMessageId = value
        }

    /** The open Edit Group form, or null while that editor is closed, so closing it drops what was typed. */
    var group by mutableStateOf<GroupEditDraft?>(null)

    /**
     * Makes [editor] the composer whose text is kept, and returns what was typed so far in the edit of [id]. The
     * composer it replaces can still be reached by a send that settles late, which must not touch this edit.
     */
    fun continueMessageRevision(
        id: String,
        editor: Any,
    ): TextFieldValue? {
        messageEditor = editor
        return messageRevision(id)
    }

    /** Keeps what [editor] shows for the edit of [id], unless that edit ended or another composer continued it. */
    fun keepMessageRevision(
        id: String,
        editor: Any,
        value: TextFieldValue,
    ) {
        if (id == editedMessageId && editor === messageEditor) messageRevision = value
    }

    /** What was typed so far in the edit of [id], without the composing region of the closed input connection. */
    fun messageRevision(id: String): TextFieldValue? {
        val revision = messageRevision.takeIf { id == editedMessageId }
        return revision?.copy(composition = null)
    }
}

/**
 * The Edit Group fields and the values the editor opened with. It copies [opened] once, so another admin's change
 * neither replaces an edit in progress nor makes an untouched field look edited (#512, #3704).
 */
internal class GroupEditDraft(
    opened: AppGroupRecordFfi,
) {
    val openedName: String = opened.name
    val openedDescription: String = opened.description
    val name = TextFieldState(openedName, initialSelection = TextRange.Zero)
    val description = TextFieldState(openedDescription)
}

/**
 * Opens Edit Group, or returns the edit already open, so a remounted editor keeps its text. After a save that failed
 * it opens with the text of that save.
 */
internal fun ConversationController.openGroupEdit(): GroupEditDraft {
    val unsaved = appState.attachedChatList.pendingGroupEdits
    val draft =
        unsavedEdits.group
            ?: unsaved.takeUnsaved(conversationAccountIdHex, group.groupIdHex)
            ?: GroupEditDraft(group)
    unsavedEdits.group = draft
    return draft
}
