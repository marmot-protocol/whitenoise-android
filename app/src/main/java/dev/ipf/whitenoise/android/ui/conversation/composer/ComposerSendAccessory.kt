@file:Suppress("FunctionNaming") // Composables use the framework's naming convention.

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.translation.ComposerTranslationPreview
import dev.ipf.whitenoise.android.translation.ComposerTranslationState
import dev.ipf.whitenoise.android.translation.rememberComposerTranslation
import dev.ipf.whitenoise.android.ui.conversation.agent.ComposerAgentRecipientPreview
import dev.ipf.whitenoise.android.ui.conversation.agent.LocalComposerAgentMention

/** Translate mode for this draft. A translation edited by hand is kept with the draft's other unsent text. */
@Composable
internal fun ComposerTextState.rememberTranslation(
    appState: WhiteNoiseAppState?,
    account: String?,
    group: String?,
    replyingTo: AppMessageRecordFfi?,
): ComposerTranslationState? {
    if (appState == null) return null
    return rememberComposerTranslation(appState, account, group, replyingTo?.messageIdHex, unsavedEdits)
}

/** True while the composer holds nothing to send as text. An edited translation counts even without its original. */
internal fun ComposerTranslationState?.nothingWritten(draft: String): Boolean = draft.isBlank() && this?.edit == null

/** Supplies the preview from the same translation and editor text that Send uses. */
@Composable
internal fun composerRecipientPreview(
    preview: (@Composable (String) -> ComposerAgentRecipientPreview?)?,
    textState: ComposerTextState,
    translation: ComposerTranslationState?,
): ComposerAgentRecipientPreview? {
    if (preview == null) return null
    val outgoing = translation.outgoingForSubmission(textState.valueState.value.text)
    return if (outgoing != null) {
        preview(outgoing)
    } else {
        ComposerAgentRecipientPreview(null, null) { false }
    }
}

/** Puts the translation below the reply or attachment preview. [onTranslationFocused] runs when it takes the cursor. */
internal fun sendAccessoryContent(
    leading: (@Composable () -> Unit)?,
    translation: ComposerTranslationState?,
    textState: ComposerTextState,
    dictating: Boolean,
    onTranslationFocused: () -> Unit,
): (@Composable () -> Unit)? {
    if (translation == null) return leading
    return {
        Column {
            leading?.invoke()
            ComposerTranslationPreview(
                translation,
                textState.valueState.value.text,
                Modifier.padding(start = 12.dp, end = 8.dp, bottom = 4.dp),
                dictating = dictating,
                onFocused = onTranslationFocused,
            )
        }
    }
}

/** Updates the badge inside its toolbar slot only when the addressed agents change. */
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
