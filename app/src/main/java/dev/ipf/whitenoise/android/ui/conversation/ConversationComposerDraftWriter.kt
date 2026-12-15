package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.ProvidedValue
import androidx.compose.runtime.remember
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentDraftInsert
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
    val groupIdHex = controller.group.groupIdHex
    // One writer per owner and revision: the composer takes it as a parameter, so a new one each screen pass would
    // recompose the composer on every incoming message.
    return remember(appState, accountRef, groupIdHex, dictationRevision, autoFocusConsumed) {
        conversationDictationDraftWriter(
            dictation = appState.conversationDictation,
            accountRef = accountRef,
            groupIdHex = groupIdHex,
            presentationRevision = dictationRevision,
            write = { value, textChanged ->
                // A local edit is not a newly restored navigation-entry draft.
                autoFocusConsumed.value = true
                appState.setDraft(accountRef, groupIdHex, value, textChanged)
            },
        )
    }
}

/** Lets agent question cards put an option's label in [state], saving the draft through [saveDraft]. */
@Composable
internal fun provideAgentDraftInsert(
    state: ComposerTextState,
    saveDraft: (TextFieldValue, Boolean) -> Unit,
): ProvidedValue<AgentDraftInsert?> = LocalAgentDraftInsert provides rememberAgentDraftInsert(state, saveDraft)
