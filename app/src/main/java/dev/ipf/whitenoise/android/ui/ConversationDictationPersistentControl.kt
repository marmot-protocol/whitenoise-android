package dev.ipf.whitenoise.android.ui

import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.requiresCompletionControls

/** Keeps exactly one dictation control visible without duplicating the origin composer. */
internal fun shouldShowConversationDictationPersistentControl(
    state: ConversationDictationState,
    originVisible: Boolean,
    appLockScreenVisible: Boolean,
    recoveryHandedToComposer: Boolean = false,
): Boolean =
    !appLockScreenVisible &&
        !originVisible &&
        state.requiresCompletionControls(recoveryHandedToComposer) &&
        when (state) {
            is ConversationDictationState.Starting,
            is ConversationDictationState.CheckingProvider,
            is ConversationDictationState.Listening,
            is ConversationDictationState.Processing,
            is ConversationDictationState.ProviderActivityRequired,
            is ConversationDictationState.ProviderActivityActive,
            is ConversationDictationState.Failed,
            -> true
            ConversationDictationState.Idle,
            is ConversationDictationState.ProviderSelectionRequired,
            is ConversationDictationState.DisclosureRequired,
            is ConversationDictationState.PermissionRequired,
            -> false
        }
