package dev.ipf.whitenoise.android.state

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.whitenoise.android.core.OutgoingSecretDetector
import dev.ipf.whitenoise.android.translation.ComposerTranslationEdit

/** A composer that can show the text of one message edit. */
internal interface MessageRevisionEditor {
    /** The edited message whose text the field holds, or null while it holds the ordinary draft. */
    val editOwnerId: String?
    val currentValue: TextFieldValue

    /** Advances with every text change, so a late write can tell that the text moved on. */
    val contentGeneration: Long

    /** Replaces the text and cursor of the field. */
    fun updateValue(value: TextFieldValue)

    /** Restore the prior draft unless the typed revision should remain because its target disappeared. */
    fun finishEdit(keepRevision: Boolean = false)
}

/**
 * Text typed in one conversation's editors that has not been sent or saved. It lives in memory with the conversation
 * controller, which App Lock and Activity recreation keep while they take the screen away. One controller serves one
 * account and group, so an edit can never appear in another. The edited translation is the one part that belongs to the
 * chat's draft instead, in [translations], and so outlasts this controller.
 */
internal class ConversationUnsavedEdits(
    translations: () -> ComposerTranslationDraft = ::ComposerTranslationDraft,
    private val onTranslationChanged: () -> Unit = {},
    /** Whether the chat knows that this message was deleted, so text for it can no longer be saved. */
    val isMessageDeleted: (messageId: String) -> Boolean = { false },
    private val captureDraftText: () -> (() -> Boolean) = { { true } },
    private val onMessageEditEnded: (EndedEdit) -> Unit = {},
) {
    /** A deleted edit can have its current revision in the draft before speech recovery runs. */
    data class EndedEdit(
        val messageId: String,
        val removed: Boolean,
        val copiedToDraft: Boolean,
    )

    /** An in-flight send hides its quote. A complete timeline must still be able to retire it. */
    var pendingReply: ReplySnapshot? = null

    private var editedMessageId by mutableStateOf<String?>(null)
    private var messageRevision: TextFieldValue? = null
    private var originalText: String? = null
    private var priorTextCurrent: (() -> Boolean)? = null
    private var messageEditor: MessageRevisionEditor? = null

    /** The sent message being edited. Cancelling, sending or moving to another message drops the typed revision. */
    var messageId: String?
        get() = editedMessageId
        set(value) {
            changeEdit(value)
        }

    /** Capture the removal reason before the optimistic token and editor handoff are forgotten. */
    fun closeRemovedEdit(copiedToDraft: Boolean) = changeEdit(null, removed = true, copiedToDraft = copiedToDraft)

    private fun changeEdit(
        value: String?,
        removed: Boolean = false,
        copiedToDraft: Boolean = false,
    ) {
        val previous = editedMessageId
        if (value == previous) return
        messageRevision = null
        originalText = null
        priorTextCurrent = value?.let { captureDraftText() }
        editedMessageId = value
        if (previous != null) onMessageEditEnded(EndedEdit(previous, removed, copiedToDraft))
    }

    /** The open Edit Group form, or null while that editor is closed, so closing it drops what was typed. */
    var group by mutableStateOf<GroupEditDraft?>(null)

    /** The edited translation with this chat's draft. Resolved on first use, once the controller has its account. */
    val translations: ComposerTranslationDraft by lazy(LazyThreadSafetyMode.NONE, translations)

    /** The outgoing translation the person changed by hand, or null while Send uses the engine's own text. */
    var translation: ComposerTranslationEdit?
        get() = translations.edit
        set(value) {
            translations.edit = value
        }

    /** Shows [edit] as the outgoing translation the person asked for, or the engine's own text when it is null. */
    fun changeTranslation(edit: ComposerTranslationEdit?) {
        translations.change(edit)
        onTranslationChanged()
    }

    /** Takes private keys out of the edited translation, as the secret warning does for the draft. */
    fun stripTranslationSecrets() {
        translation = translation?.let { it.copy(text = OutgoingSecretDetector.stripSecrets(it.text)) }
    }

    /**
     * Makes [editor] the composer whose text is kept, and returns what was typed so far in the edit of [id]. The
     * composer it replaces can still be reached by a send that settles late, which must not touch this edit.
     */
    fun continueMessageRevision(
        id: String,
        editor: MessageRevisionEditor,
        original: String,
    ): TextFieldValue? {
        if (editedMessageId == id && originalText == null) originalText = original
        messageEditor = editor
        return messageRevision(id)
    }

    /** Keeps what [editor] shows for the edit of [id], unless that edit ended or another composer continued it. */
    fun keepMessageRevision(
        id: String,
        editor: MessageRevisionEditor,
        value: TextFieldValue,
    ) {
        if (id == editedMessageId && editor === messageEditor) messageRevision = value
    }

    /** Only changed text can replace the draft, and never after an external share or a newer draft write. */
    fun detachedRevision(
        id: String,
        draftEmpty: Boolean,
    ): TextFieldValue? {
        // Settling an earlier send can advance the generation without writing any replacement text.
        if (!draftEmpty && priorTextCurrent?.invoke() != true) return null
        return messageRevision(id)?.takeUnless { it.text == originalText }
    }

    /** What was typed so far in the edit of [id], without the composing region of the closed input connection. */
    fun messageRevision(id: String): TextFieldValue? {
        val revision = messageRevision.takeIf { id == editedMessageId }
        return revision?.copy(composition = null)
    }

    /** The composer showing the open edit of [id], or null once that edit ended or before its text is in the field. */
    fun openMessageEditor(id: String): MessageRevisionEditor? {
        val editor = messageEditor.takeIf { id == editedMessageId }
        return editor?.takeIf { it.editOwnerId == id }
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
