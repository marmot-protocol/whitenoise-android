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
 * account and group, so an edit can never appear in another. A controller rebuilt for a new language takes them over.
 */
internal class ConversationUnsavedEdits {
    private var editedMessageId by mutableStateOf<String?>(null)
    private var messageRevision: TextFieldValue? = null

    /** The sent message being edited. Cancelling, sending or moving to another message drops the typed revision. */
    var messageId: String?
        get() = editedMessageId
        set(value) {
            if (value != editedMessageId) messageRevision = null
            editedMessageId = value
        }

    /** The open Edit Group form, or null while that editor is closed, so closing it drops what was typed. */
    var group by mutableStateOf<GroupEditDraft?>(null)

    /** Takes over the edits of [previous], the controller this one replaces for the same open conversation. */
    fun continueFrom(previous: ConversationUnsavedEdits) {
        editedMessageId = previous.editedMessageId
        messageRevision = previous.messageRevision
        group = previous.group
    }

    /** Keeps what the composer shows for the edit of [id], unless that edit has already ended. */
    fun keepMessageRevision(
        id: String,
        value: TextFieldValue,
    ) {
        if (id == editedMessageId) messageRevision = value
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

/** Opens Edit Group, or returns the edit already open, so a remounted editor keeps its text. */
internal fun ConversationController.openGroupEdit(): GroupEditDraft {
    val draft = unsavedEdits.group ?: GroupEditDraft(group)
    unsavedEdits.group = draft
    return draft
}
