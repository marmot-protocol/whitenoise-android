package dev.ipf.whitenoise.android.ui.group

import androidx.compose.runtime.MutableState
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.openGroupEdit

/** Edit Group is open exactly while [controller] holds its draft, so neither can return without the other. */
internal class GroupEditorOpenState(
    private val controller: ConversationController,
) : MutableState<Boolean> {
    override var value: Boolean
        get() = controller.unsavedEdits.group != null
        set(open) {
            if (open) controller.openGroupEdit() else controller.unsavedEdits.group = null
        }

    /** Whether the editor is open, for destructuring. */
    override fun component1(): Boolean = value

    /** Opens or closes the editor, for destructuring. */
    override fun component2(): (Boolean) -> Unit = { value = it }
}

/**
 * Whether this person is known not to have [canEdit] rights, which closes Edit Group. A controller seeded from the
 * chat list names no admins until its group state arrives, and that must not close an edit it continues.
 */
internal fun ConversationController.refusesGroupEdit(canEdit: Boolean): Boolean = !canEdit && group.admins.isNotEmpty()
