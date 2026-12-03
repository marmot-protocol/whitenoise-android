package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.ProvidedValue
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.agent.LocalAgentDraftInsert
import dev.ipf.whitenoise.android.ui.conversation.agent.rememberAgentDraftInsert
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import dev.ipf.whitenoise.android.ui.conversation.composer.conversationDictationDraftWriter

/**
 * The writer that saves the conversation's composer draft, for typing and for text put in by other surfaces. A
 * dictation that finished after [dictationRevision] was shown does not overwrite it.
 */
@Composable
internal fun rememberComposerDraftWriter(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    dictationRevision: Int,
    autoFocusConsumed: MutableState<Boolean>,
): (TextFieldValue, Boolean) -> Unit {
    val accountRef = controller.boundAccountRef
    return conversationDictationDraftWriter(
        dictation = appState.conversationDictation,
        accountRef = accountRef,
        groupIdHex = controller.group.groupIdHex,
        presentationRevision = dictationRevision,
        write = { value, textChanged ->
            // A local edit is not a newly restored navigation-entry draft.
            autoFocusConsumed.value = true
            appState.setDraft(accountRef, controller.group.groupIdHex, value, textChanged)
        },
    )
}

/** Lets agent question cards put an option's label in [state], saving the draft through [saveDraft]. */
@Composable
internal fun provideAgentDraftInsert(
    state: ComposerTextState,
    saveDraft: (TextFieldValue, Boolean) -> Unit,
): ProvidedValue<((String) -> Unit)?> = LocalAgentDraftInsert provides rememberAgentDraftInsert(state, saveDraft)
