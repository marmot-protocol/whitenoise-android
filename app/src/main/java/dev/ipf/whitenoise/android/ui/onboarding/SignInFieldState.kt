package dev.ipf.whitenoise.android.ui.onboarding

import android.content.Context
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import dev.ipf.whitenoise.android.ui.common.clearSensitiveClipboard
import dev.ipf.whitenoise.android.ui.onboarding.remotesigner.BunkerClipboardPaste

/** Holds the secure field and its transient paste record while pairing temporarily replaces Sign In. */
internal class SignInFieldState(
    initialText: String = "",
) {
    val key = TextFieldState(initialText)
    private var lastReportedText = initialText

    /** Captured on explicit paste and retained only for the current field value. */
    var clipboardPaste: BunkerClipboardPaste? = null

    /** Reports each current user edit once, whether it arrives from the field observer or an immediate submit. */
    fun consumeEdit(value: String): Boolean {
        if (key.text.toString() != value) return false
        clipboardPaste = clipboardPaste?.takeIf { it.matchesLink(value) }
        if (lastReportedText == value) return false
        lastReportedText = value
        return true
    }

    /** Synchronizes the owner's draft without reporting the replacement as a user edit. */
    fun replaceText(value: String) {
        lastReportedText = value
        clipboardPaste = null
        key.setTextAndPlaceCursorAtEnd(value)
    }
}

/** Clears onboarding credentials after an accepted import and returns the status the form should display. */
internal fun finishOnboardingIdentityImport(
    context: Context,
    field: SignInFieldState,
    step: SignInStep,
): Int? {
    clearSensitiveClipboard(context)
    field.replaceText("")
    return if (step == SignInStep.SavedNotOpened) SignInStep.SavedNotOpened.messageRes else null
}
