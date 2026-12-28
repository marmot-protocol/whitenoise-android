package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.core.MentionComposer
import dev.ipf.whitenoise.android.core.agent.AgentCommandSet
import dev.ipf.whitenoise.android.translation.ComposerTranslationState
import dev.ipf.whitenoise.android.translation.ComposerTranslationSync
import dev.ipf.whitenoise.android.ui.ComposerEmojiLibrary
import dev.ipf.whitenoise.android.ui.ConversationEmojiPicker
import dev.ipf.whitenoise.android.ui.InstalledEmojiPicker
import dev.ipf.whitenoise.android.ui.conversation.ComposerSendMotion
import dev.ipf.whitenoise.android.ui.navigation.composerFabContent
import dev.ipf.whitenoise.android.ui.navigation.floatingDictationAnchor

/** Deletes the active selection or preceding code point from [textState] and applies the repaired draft. */
internal fun deleteComposerDraft(
    textState: ComposerTextState,
    repairAndApply: (TextFieldValue, TextFieldValue) -> Unit,
) {
    val current = textState.valueState.value
    deleteComposerSelectionOrPreviousCodePoint(current)?.let { repairAndApply(current, it) }
}

/** Keeps typing, caret movement and shortcode repair in the editor's restart scope. */
@Composable
@Suppress("FunctionNaming")
internal fun ComposerDraftEditor(
    textState: ComposerTextState,
    installedEmoji: InstalledEmojiPicker?,
    conversationEmoji: ConversationEmojiPicker?,
    sendMotion: ComposerSendMotion?,
    content: @Composable (TextFieldValue, Long, ComposerEmoji) -> Unit,
) {
    val field = textState.valueState.value
    val generation = textState.contentGeneration
    val emoji = rememberComposerEmoji(field.text, installedEmoji, conversationEmoji)
    SideEffect {
        val flight = sendMotion?.flight
        if (flight != null && flight.inputGeneration != textState.contentGeneration) sendMotion.clear()
    }
    content(field, generation, emoji)
}

/**
 * Subscribes the translation preview owner to draft changes without invalidating composer controls. The text of a
 * sent message being edited is not the draft, so it never reaches the translation.
 */
@Composable
@Suppress("FunctionNaming")
internal fun ComposerDraftTranslationSync(
    translation: ComposerTranslationState,
    textState: ComposerTextState,
    dictating: Boolean,
) {
    if (textState.editOwnerId != null) return
    ComposerTranslationSync(translation, textState.valueState.value.text, dictating)
}

/** Keeps draft and caret-driven suggestions outside the composer chrome's restart scope. */
@Composable
@Suppress("FunctionNaming")
internal fun ComposerSuggestions(
    textState: ComposerTextState,
    agentCommandState: ComposerAgentCommandState,
    matchesEditSession: Boolean,
    allowAgentCommands: Boolean,
    expansionMode: ComposerExpansionMode,
    mentionPickerEnabled: Boolean,
    mentionCandidates: List<MentionComposer.Candidate>,
    agentCommands: List<AgentCommandSet>,
    installedEmoji: InstalledEmojiPicker?,
    conversationEmoji: ConversationEmojiPicker?,
    onValuePick: (TextFieldValue) -> Unit,
    onDismissOtherInput: () -> Unit,
    onCommandInserted: () -> Unit,
) {
    val field = textState.valueState.value
    SideEffect { agentCommandState.syncDraft(field.text) }
    // A replaced edit target has not applied its prefill yet. Its old caret cannot offer suggestions.
    if (!matchesEditSession || expansionMode != ComposerExpansionMode.Automatic) {
        SideEffect { if (agentCommandState.listOpen) agentCommandState.listOpen = false }
        return
    }
    val mentionQuery = activeMentionQueryForField(mentionPickerEnabled, field)
    val mentionMatches =
        remember(mentionQuery?.query, mentionCandidates) {
            if (mentionQuery == null) emptyList() else MentionComposer.filter(mentionQuery.query, mentionCandidates)
        }
    val openQuery = mentionQuery?.takeIf { mentionMatches.isNotEmpty() }
    val catalog = remember(agentCommands) { ComposerCommandCatalog(agentCommands) }
    // In a group a pick also mentions the agent; a DM's agent reads every message without one.
    val mentions = mentionCandidates.takeIf { mentionPickerEnabled }
    val commandList =
        activeAgentCommandList(allowAgentCommands, openQuery != null, catalog, field, agentCommandState, mentions)
    SideEffect {
        val nextOpen = commandList != null
        if (agentCommandState.listOpen != nextOpen) agentCommandState.listOpen = nextOpen
    }
    val suggestionSlot = Modifier.layoutId(COMPOSER_SUGGESTIONS_SLOT).composerFabContent()
    val panelPresent = commandList != null || openQuery != null
    ComposerSuggestionReveal(present = panelPresent, modifier = suggestionSlot) {
        if (commandList != null) {
            AgentCommandSuggestions(
                commandList.matches,
                commandList.grouped,
                { set, command ->
                    agentCommandState.close()
                    onValuePick(commandList.pick(textState.valueState.value.text, set, command, mentions.orEmpty()))
                    onDismissOtherInput()
                    onCommandInserted()
                },
                Modifier.floatingDictationAnchor(),
                alreadySanitized = true,
            )
        } else if (openQuery != null) {
            MentionPicker(
                modifier = Modifier.floatingDictationAnchor(),
                candidates = mentionMatches,
                onPick = { candidate ->
                    val insertion = MentionComposer.insertMention(textState.valueState.value.text, openQuery, candidate)
                    onValuePick(TextFieldValue(text = insertion.text, selection = TextRange(insertion.selection)))
                    onDismissOtherInput()
                },
            )
        }
    }
    if (!panelPresent) {
        ComposerEmojiLibrary(installedEmoji, conversationEmoji) {
            EmojiShortcodeSuggestions(modifier = suggestionSlot, field = field, onPick = onValuePick)
        }
    }
}

private fun activeMentionQueryForField(
    enabled: Boolean,
    field: TextFieldValue,
): MentionComposer.ActiveQuery? =
    if (enabled && field.selection.collapsed) {
        MentionComposer.activeMentionQuery(field.text, field.selection.start)
    } else {
        null
    }

/** Gives an open mention picker precedence unless the Commands shortcut explicitly opened the list. */
private fun activeAgentCommandList(
    allowAgentCommands: Boolean,
    mentionOpen: Boolean,
    catalog: ComposerCommandCatalog,
    field: TextFieldValue,
    agentCommandState: ComposerAgentCommandState,
    mentionCandidates: List<MentionComposer.Candidate>?,
): ComposerAgentCommandList? =
    if (allowAgentCommands && (!mentionOpen || agentCommandState.openedOver != null)) {
        composerSanitizedAgentCommandList(
            catalog,
            field,
            agentCommandState.openedOver,
            agentCommandState.dismissedOver,
            mentionCandidates,
        )
    } else {
        null
    }
