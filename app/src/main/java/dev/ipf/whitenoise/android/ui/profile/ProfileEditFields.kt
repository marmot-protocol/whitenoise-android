package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.core.Nip05Address
import dev.ipf.whitenoise.android.state.ProfileSaveOwner
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

/**
 * Native text states stay with the account-scoped owner across read/edit presentation changes, together with the
 * [loaded] profile they started from. A field that differs from that profile was typed by the user.
 */
@Stable
internal class ProfileEditFields(
    loaded: ProfileEditDraft?,
) {
    val name = TextFieldState(loaded?.displayName.orEmpty())
    val address = TextFieldState(loaded?.nip05.orEmpty())
    val lightning = TextFieldState(loaded?.lud16.orEmpty())
    val about = TextFieldState(loaded?.about.orEmpty())

    /** The profile last read or published, or null before the first read settles. */
    var loaded by mutableStateOf(loaded)
        private set

    /** The profile that Cancel returns to and typed text is told apart from. */
    var baseline: ProfileEditDraft
        get() = loaded ?: ProfileEditDraft()
        set(value) {
            loaded = value
        }

    /** Snapshots the current text with the supplied images, which are kept in a separate draft. */
    fun shown(
        picture: String = baseline.picture,
        banner: String = baseline.banner,
    ): ProfileEditDraft =
        ProfileEditDraft(
            displayName = name.text.toString(),
            about = about.text.toString(),
            picture = picture,
            banner = banner,
            nip05 = address.text.toString(),
            lud16 = lightning.text.toString(),
        )

    /** Makes [refreshed] the baseline. Typed fields keep their text, and the ones left alone show the new values. */
    fun rebase(refreshed: ProfileEditDraft) {
        restore(shown().mergeUntouchedFields(baseline, refreshed))
        baseline = refreshed
    }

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

/**
 * The profile editor's text for [saveOwner], starting from [cached]. App Lock and recreation restore it with
 * the profile it started from, so a later read still tells typed fields from untouched ones. [cached] is used
 * then only if the editor had read no profile, because it can be older than the last one read. [initialDraft]
 * can seed a fresh editor with a rejected save while [cached] remains the comparison baseline.
 */
@Composable
internal fun rememberProfileEditFields(
    appState: WhiteNoiseAppState,
    saveOwner: ProfileSaveOwner?,
    cached: ProfileEditDraft?,
    initialDraft: ProfileEditDraft,
): ProfileEditFields =
    rememberSaveable(appState, saveOwner, saver = profileEditFieldsSaver(saveOwner?.accountId, cached)) {
        ProfileEditFields(cached).apply { restore(initialDraft) }
    }

/** Restores Edit for the saved account and resets it when the live owner changes. */
@Composable
internal fun rememberProfileEditMode(
    appState: WhiteNoiseAppState,
    saveOwner: ProfileSaveOwner?,
    accountId: String?,
    opensInEditMode: Boolean,
): MutableState<Boolean> =
    rememberSaveable(appState, saveOwner, saver = profileEditModeSaver(accountId)) {
        mutableStateOf(opensInEditMode)
    }

/** Rejects the entire saved state when the account differs so the new editor can initialize. */
private fun profileEditModeSaver(accountId: String?): Saver<MutableState<Boolean>, Any> =
    Saver(
        save = { editing -> accountId?.let { arrayListOf(it, editing.value) } },
        restore = { value ->
            val saved = value as? List<*>
            val editing = saved?.takeIf { accountId != null && it.firstOrNull() == accountId }?.getOrNull(1) as? Boolean
            editing?.let { mutableStateOf(it) }
        },
    )

/**
 * Saves the text with its account, so a page restored under another account starts from that account's profile. Text
 * over [MAX_SAVED_CHARACTERS] is not saved, because Android stops an app whose saved state is too large.
 */
private fun profileEditFieldsSaver(
    accountId: String?,
    cached: ProfileEditDraft?,
): Saver<ProfileEditFields, Any> =
    Saver(
        save = { fields ->
            val typed = listOf(fields.name, fields.about, fields.address, fields.lightning).map { it.text.toString() }
            accountId?.let {
                val saved = listOf(it) + typed + fields.loaded?.toSaved().orEmpty()
                ArrayList(saved).takeIf { saved.sumOf(String::length) <= MAX_SAVED_CHARACTERS }
            }
        },
        restore = { value ->
            val saved = (value as List<*>).map { it as String }
            if (accountId == null || saved.first() != accountId) {
                null
            } else {
                val fields = ProfileEditFields(savedDraft(saved.drop(1 + TYPED_FIELDS)))
                val typed = saved.drop(1).iterator()
                listOf(fields.name, fields.about, fields.address, fields.lightning).forEach { field ->
                    field.setTextAndPlaceCursorAtEnd(typed.next())
                }
                if (fields.loaded == null) cached?.let(fields::rebase)
                fields
            }
        },
    )

private const val TYPED_FIELDS = 4
private const val MAX_SAVED_CHARACTERS = 65_536

/** The draft as a flat list that Android can save. */
private fun ProfileEditDraft.toSaved(): List<String> = listOf(displayName, about, picture, banner, nip05, lud16)

/** Reads back what [toSaved] wrote, or null when no profile had been read. */
private fun savedDraft(saved: List<String>): ProfileEditDraft? {
    if (saved.isEmpty()) return null
    val text = saved.iterator()
    return ProfileEditDraft(
        displayName = text.next(),
        about = text.next(),
        picture = text.next(),
        banner = text.next(),
        nip05 = text.next(),
        lud16 = text.next(),
    )
}
