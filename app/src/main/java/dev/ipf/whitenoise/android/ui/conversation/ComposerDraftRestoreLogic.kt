package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.state.ComposerDraftSnapshot
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.shouldFocusComposerOnDraftRestore
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import dev.ipf.whitenoise.android.ui.conversation.composer.composerDraftOwnerKey
import dev.ipf.whitenoise.android.ui.conversation.composer.rememberComposerShareRevision
import dev.ipf.whitenoise.android.ui.conversation.composer.rememberConversationComposerTextState

/**
 * Reads the persisted draft only when ownership or an external hydration revision changes,
 * using [Snapshot.withoutReadObservation] so per-keystroke draft writes never subscribe the
 * enclosing screen composition scope.
 */
@Composable
internal fun rememberRestoredDraftSnapshot(
    appState: WhiteNoiseAppState,
    draftAccountRef: String?,
    groupIdHex: String,
    externalRevision: Any?,
): ComposerDraftSnapshot? =
    remember(appState, composerDraftOwnerKey(draftAccountRef, groupIdHex), externalRevision) {
        Snapshot.withoutReadObservation {
            appState.draftSnapshotFor(draftAccountRef, groupIdHex)
        }
    }

/**
 * Captures the composer's entry edit revision, once per [entryKey] and [composerTextState], without
 * subscribing the enclosing screen scope to later per-keystroke increments of
 * [ComposerTextState.userTextEditRevision].
 */
@Composable
internal fun rememberUserTextEditRevisionOnEntry(
    entryKey: Any?,
    composerTextState: ComposerTextState,
): Long =
    remember(entryKey, composerTextState) {
        Snapshot.withoutReadObservation { composerTextState.userTextEditRevision }
    }

/**
 * Restored drafts focus once on genuine conversation entry, not when an
 * in-place dictation completion rehydrates the same composer's persisted text.
 */
internal fun shouldAutoFocusComposerOnDraftRestore(
    snapshot: ComposerDraftSnapshot?,
    dictationRevisionOnEntry: Int,
    currentDictationRevision: Int,
): Boolean =
    dictationRevisionOnEntry == currentDictationRevision &&
        shouldFocusComposerOnDraftRestore(snapshot)

/** Keeps the navigation-entry revision stable while the same conversation composition is remounted. */
@Composable
internal fun rememberComposerDictationRevisionOnEntry(
    groupIdHex: String,
    currentRevision: Int,
): Int = rememberSaveable(groupIdHex) { currentRevision }

/** The draft of the open chat: the text in the composer, the draft restored into it and the dictation revisions. */
internal class ConversationDraft(
    val accountRef: String?,
    val restoredSnapshot: ComposerDraftSnapshot?,
    val dictationRevision: Int,
    val dictationRevisionOnEntry: Int,
    val textState: ComposerTextState,
)

/** Loads the draft of the open chat, and restores it again after a share or an accepted dictation changes it. */
@Composable
internal fun rememberConversationDraft(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
): ConversationDraft {
    val accountRef = controller.boundAccountRef
    val groupIdHex = controller.group.groupIdHex
    LaunchedEffect(accountRef, groupIdHex) { appState.loadDraft(accountRef, groupIdHex) }
    val shareRevision =
        rememberComposerShareRevision(
            externalRevision = appState.inboundShareRevision,
            editingMessageId = { controller.editingMessageId },
        )
    val dictationRevision =
        accountRef?.let { appState.conversationDictation.completionRevision(it, groupIdHex) } ?: 0
    val externalRevision = shareRevision to dictationRevision
    val restoredSnapshot = rememberRestoredDraftSnapshot(appState, accountRef, groupIdHex, externalRevision)
    return ConversationDraft(
        accountRef = accountRef,
        restoredSnapshot = restoredSnapshot,
        dictationRevision = dictationRevision,
        // Capture the entry revision so a later accepted dictation transcript rehydrates text/selection
        // without being mistaken for a restored draft and reopening the IME.
        dictationRevisionOnEntry = rememberComposerDictationRevisionOnEntry(groupIdHex, dictationRevision),
        textState =
            controller.rememberConversationComposerTextState(
                initialDraft = restoredSnapshot?.textFieldValue ?: TextFieldValue(""),
                externalRevision = externalRevision,
            ),
    )
}
