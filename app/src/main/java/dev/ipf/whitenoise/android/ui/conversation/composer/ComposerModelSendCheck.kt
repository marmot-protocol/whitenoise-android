package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Composable
import dev.ipf.whitenoise.android.translation.ComposerTranslationState

/** Preview eligibility belongs to the exact outgoing draft checked in this composition. */
internal data class ComposerModelSendCheck(
    val outgoing: String,
    val allowed: Boolean,
) {
    /** A keyboard action can arrive before recomposition. Text admission rechecks that new outgoing content. */
    fun blocks(
        text: String,
        hasAttachments: Boolean,
    ): Boolean = if (text == outgoing) !allowed else hasAttachments
}

/** Evaluates the active draft or translated text for model-aware Send. */
@Composable
internal fun composerModelSendCheck(
    allows: (@Composable (String) -> Boolean)?,
    textState: ComposerTextState,
    translation: ComposerTranslationState?,
): ComposerModelSendCheck? {
    if (allows == null) return null
    val draft = textState.valueState.value.text
    val outgoing = translation?.outgoingFor(draft) ?: draft
    return ComposerModelSendCheck(outgoing, allows(outgoing))
}
