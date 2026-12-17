package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.Nip05Address

/** Native text states stay with the account-scoped owner across read/edit presentation changes. */
@Stable
internal class ProfileEditFields(
    initial: ProfileEditDraft,
) {
    val name = TextFieldState(initial.displayName)
    val address = TextFieldState(initial.nip05)
    val lightning = TextFieldState(initial.lud16)
    val about = TextFieldState(initial.about)

    /** Use the original field for editing. Read mode exposes only the domain of a root address. */
    @Composable
    fun displayAddress(editing: Boolean): TextFieldState {
        if (editing) return address
        val raw = address.text.toString()
        val shown = Nip05Address.forDisplay(raw)
        return if (shown == raw) address else remember(shown) { TextFieldState(shown) }
    }

    /** Applies an explicit load, cancellation or accepted-save baseline; typing never passes through this method. */
    fun restore(draft: ProfileEditDraft) {
        if (name.text.toString() != draft.displayName) name.setTextAndPlaceCursorAtEnd(draft.displayName)
        if (address.text.toString() != draft.nip05) address.setTextAndPlaceCursorAtEnd(draft.nip05)
        if (lightning.text.toString() != draft.lud16) lightning.setTextAndPlaceCursorAtEnd(draft.lud16)
        if (about.text.toString() != draft.about) about.setTextAndPlaceCursorAtEnd(draft.about)
    }
}
