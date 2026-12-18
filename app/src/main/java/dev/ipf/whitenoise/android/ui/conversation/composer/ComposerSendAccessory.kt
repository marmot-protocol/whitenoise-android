@file:Suppress("FunctionNaming") // Composables use the framework's naming convention.

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.translation.ComposerTranslationPreview
import dev.ipf.whitenoise.android.translation.ComposerTranslationState
import dev.ipf.whitenoise.android.ui.conversation.agent.ComposerAgentRecipientLabel
import dev.ipf.whitenoise.android.ui.conversation.agent.ComposerAgentRecipientPreview
import dev.ipf.whitenoise.android.ui.conversation.agent.LocalComposerAgentMention

/** Supplies the preview from the same translation and editor text that Send uses. */
@Composable
internal fun composerRecipientPreview(
    preview: (@Composable (String) -> ComposerAgentRecipientPreview?)?,
    textState: ComposerTextState,
    translation: ComposerTranslationState?,
): ComposerAgentRecipientPreview? {
    if (preview == null) return null
    val outgoing = translation.outgoingForSubmission(textState.valueState.value.text, heldOutgoing = null)
    return if (outgoing != null) {
        preview(outgoing)
    } else {
        ComposerAgentRecipientPreview(null, emptyList(), false) { false }
    }
}

/** Refuses Send before a current preview has settled and lets a failed or stale read try again. */
internal fun ComposerAgentRecipientPreview?.allowsSubmission(outgoing: String): Boolean {
    if (this == null || canSend(outgoing)) return true
    refresh()
    return false
}

/** Lays out the translation and addressed recipients below the reply or attachment preview. */
internal fun sendAccessoryContent(
    leading: (@Composable () -> Unit)?,
    translation: ComposerTranslationState?,
    textState: ComposerTextState,
    sendCheck: ComposerModelSendHolder,
    dictating: Boolean,
): (@Composable () -> Unit)? {
    if (translation == null && (dictating || !sendCheck.hasRecipientPreview)) return leading
    return {
        Column {
            leading?.invoke()
            if (translation != null) {
                ComposerTranslationPreview(
                    translation,
                    textState.valueState.value.text,
                    Modifier.padding(start = 12.dp, end = 8.dp, bottom = 4.dp),
                    dictating = dictating,
                )
            }
            if (!dictating) ComposerRecipientAccessory(sendCheck)
        }
    }
}

/** Only the recipient label reads each preview, leaving the leading accessory independent of typing. */
@Composable
private fun ComposerRecipientAccessory(sendCheck: ComposerModelSendHolder) {
    sendCheck.recipientPreview?.let { ComposerAgentRecipientLabel(it) }
}

/** Updates the badge inside its toolbar slot only when the effective mention changes. */
@Composable
internal fun rememberComposerAgentMentionSlot(
    slot: ComposerAgentSlot?,
    sendCheck: ComposerModelSendHolder,
): ComposerAgentSlot? =
    remember(slot, sendCheck) {
        slot?.let { render ->
            { modifier, enabled, canActivate ->
                CompositionLocalProvider(LocalComposerAgentMention provides sendCheck.agentMention) {
                    render(modifier, enabled, canActivate)
                }
            }
        }
    }
