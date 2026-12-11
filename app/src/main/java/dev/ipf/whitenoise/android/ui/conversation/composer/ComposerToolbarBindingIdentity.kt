@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.unit.LayoutDirection
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.VoiceRecordingController
import dev.ipf.whitenoise.android.core.agent.AgentCommandSet
import dev.ipf.whitenoise.android.state.ComposerShortcut
import dev.ipf.whitenoise.android.state.ComposerShortcutSide
import dev.ipf.whitenoise.android.state.ComposerToolbarSettings
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

/** Re-checked live activation guards shared across composer toolbar slots and the Plus menu. */
internal data class ComposerToolbarGuards(
    val canReceiveContent: () -> Boolean,
    val canEditDraft: () -> Boolean,
    val canComposeAction: () -> Boolean,
    val canActivate: () -> Boolean,
) {
    /** Guards a Plus-menu attachment action; non-microphone pickers stay available while dictation owns the draft. */
    fun plusMenuAttachmentAction(
        action: (() -> Unit)?,
        transactionActive: Boolean,
        draftEditsOpen: Boolean,
        allowedDuringDictation: Boolean = true,
    ): (() -> Unit)? =
        action
            ?.takeUnless { transactionActive && !(draftEditsOpen && allowedDuringDictation) }
            ?.let { target ->
                val guard = if (allowedDuringDictation) canComposeAction else canActivate
                { if (guard()) target() }
            }

    /** Binds Plus-menu attachment guards to one composer frame's transaction state. */
    fun plusMenu(
        actions: Map<ComposerShortcut, () -> Unit>,
        hidden: Set<ComposerShortcut>,
        transactionActive: Boolean,
        draftEditsOpen: Boolean,
    ): ComposerPlusMenuActions = ComposerPlusMenuActions(this, actions, hidden, transactionActive, draftEditsOpen)
}

/** Binds Plus-menu attachment guards to one composer frame's transaction state. */
internal class ComposerPlusMenuActions(
    private val guards: ComposerToolbarGuards,
    private val actions: Map<ComposerShortcut, () -> Unit>,
    private val hidden: Set<ComposerShortcut>,
    private val transactionActive: Boolean,
    private val draftEditsOpen: Boolean,
) {
    /** Returns a guarded row callback for an unpinned attachment [shortcut], or null when unavailable. */
    fun hidden(shortcut: ComposerShortcut): (() -> Unit)? =
        guards.plusMenuAttachmentAction(
            action = actions[shortcut].takeIf { shortcut in hidden },
            transactionActive = transactionActive,
            draftEditsOpen = draftEditsOpen,
            allowedDuringDictation = shortcut in composerDictationAttachmentShortcuts,
        )

    /** Returns a guarded row callback for a non-microphone Plus-menu action such as GIF search. */
    fun dictationSafe(action: (() -> Unit)?): (() -> Unit)? =
        guards.plusMenuAttachmentAction(
            action = action,
            transactionActive = transactionActive,
            draftEditsOpen = draftEditsOpen,
            allowedDuringDictation = true,
        )
}

/** Builds remembered live receive, draft-edit, and full activation guards for one composer session. */
@Composable
@Suppress("LongParameterList")
internal fun rememberComposerToolbarGuards(
    draftOverlays: ComposerDraftOverlays,
    appState: WhiteNoiseAppState?,
    toolbarRuntime: Int?,
    voiceRecordingController: VoiceRecordingController?,
    voiceReview: VoiceRecordingReview?,
    dictationController: ConversationDictationController?,
    dictationAccountRef: String?,
    dictationGroupIdHex: String?,
    attachmentSendInFlight: () -> Boolean,
): ComposerToolbarGuards {
    val latestSendInFlight by rememberUpdatedState(attachmentSendInFlight)
    return remember(
        draftOverlays,
        appState,
        toolbarRuntime,
        voiceRecordingController,
        voiceReview,
        dictationController,
        dictationAccountRef,
        dictationGroupIdHex,
    ) {
        val canReceiveContent: () -> Boolean = {
            draftOverlays.isCurrent &&
                appState?.runtimeGeneration == toolbarRuntime &&
                appState?.appLock?.screenVisible != true &&
                appState?.signOutInProgress != true &&
                appState?.wipeInProgress != true
        }
        val canEditDraft: () -> Boolean = {
            canReceiveContent() &&
                voiceRecordingController?.isRecording != true &&
                voiceReview?.clip == null
        }
        val canComposeAction: () -> Boolean = {
            canEditDraft() && !latestSendInFlight()
        }
        val canActivate: () -> Boolean = {
            canComposeAction() &&
                dictationController.composerToolbarOpen(dictationAccountRef, dictationGroupIdHex)
        }
        ComposerToolbarGuards(canReceiveContent, canEditDraft, canComposeAction, canActivate)
    }
}

/** Remembered customization callback that dismisses overlays and keyboard before opening Composer settings. */
@Composable
@Suppress("LongParameterList")
internal fun rememberComposerCustomizeCallback(
    onCustomizeToolbar: (() -> Unit)?,
    hasPreference: Boolean,
    canActivate: () -> Boolean,
    draftOverlays: ComposerDraftOverlays,
    attachmentSheetState: ComposerAttachmentSheetState,
    platformTextToolbar: TextToolbar,
    focusManager: FocusManager,
    keyboardController: SoftwareKeyboardController?,
): (() -> Unit)? {
    val latestOpen by rememberUpdatedState(onCustomizeToolbar)
    val latestKeyboard by rememberUpdatedState(keyboardController)
    val available = onCustomizeToolbar != null && hasPreference
    return remember(available, canActivate, draftOverlays, attachmentSheetState, platformTextToolbar, focusManager) {
        if (!available) {
            null
        } else {
            {
                if (canActivate()) {
                    attachmentSheetState.dismiss()
                    platformTextToolbar.hide()
                    focusManager.clearFocus(force = true)
                    latestKeyboard?.hide()
                    draftOverlays.emojiPickerRequested.value = false
                    draftOverlays.emojiPickerOpen.value = false
                    latestOpen?.invoke()
                }
            }
        }
    }
}

/** Builds the live map of available attachment shortcuts from the composer's nullable callbacks. */
@Suppress("LongParameterList")
internal fun composerAttachmentActions(
    onCaptureFromCamera: (() -> Unit)?,
    onPickFromGallery: (() -> Unit)?,
    onPickDocument: (() -> Unit)?,
    onShareLocation: (() -> Unit)?,
    onShareUser: (() -> Unit)?,
    onShareContact: (() -> Unit)?,
    onCreatePoll: (() -> Unit)?,
    onOpenStickers: (() -> Unit)?,
): Map<ComposerShortcut, () -> Unit> =
    buildMap {
        onCaptureFromCamera?.let { put(ComposerShortcut.Camera, it) }
        onPickFromGallery?.let { put(ComposerShortcut.Gallery, it) }
        onPickDocument?.let { put(ComposerShortcut.Files, it) }
        onShareLocation?.let { put(ComposerShortcut.Location, it) }
        onShareUser?.let { put(ComposerShortcut.Person, it) }
        onShareContact?.let { put(ComposerShortcut.Contact, it) }
        onCreatePoll?.let { put(ComposerShortcut.Poll, it) }
        onOpenStickers?.let { put(ComposerShortcut.Sticker, it) }
    }

/** Resolved visible toolbar shortcuts and Plus-menu hidden actions for one composer frame. */
internal data class ComposerToolbarInventory(
    val liveShortcuts: List<ComposerShortcut>,
    val hiddenAttachments: Set<ComposerShortcut>,
    val hiddenMenuShortcuts: Set<ComposerShortcut>,
)

/** Capability flags for resolving which shortcuts appear in the toolbar vs. the Plus overflow menu. */
internal data class ComposerToolbarCapabilities(
    val hasSendingIdentity: Boolean,
    val hasDictation: Boolean,
    val hasTranslation: Boolean,
    val hasAgent: Boolean,
    val agentCommands: List<AgentCommandSet>,
    val hasVoiceNote: Boolean,
    val editing: Boolean,
    val hasGifSearch: Boolean,
)

/** Resolves available toolbar shortcuts and hidden Plus-menu entries from live composer capabilities. */
internal fun resolveComposerToolbarInventory(
    settings: ComposerToolbarSettings,
    attachmentShortcuts: Set<ComposerShortcut>,
    capabilities: ComposerToolbarCapabilities,
): ComposerToolbarInventory {
    val available =
        buildSet {
            addAll(attachmentShortcuts)
            addAll(composerAlwaysAvailableShortcuts)
            if (capabilities.hasSendingIdentity) add(ComposerShortcut.SendingIdentity)
            if (capabilities.hasDictation) add(ComposerShortcut.Dictation)
            if (capabilities.hasTranslation) add(ComposerShortcut.Translate)
            if (capabilities.hasAgent) add(ComposerShortcut.Agent)
            addAll(composerAgentCommandShortcuts(capabilities.agentCommands, editing = capabilities.editing))
            if (capabilities.hasVoiceNote && !capabilities.editing) add(ComposerShortcut.VoiceNote)
        }
    val selectedShortcuts = settings.displayedShortcuts.filter { it in available }
    val selectedSet = selectedShortcuts.toSet()
    val hiddenAttachments = attachmentShortcuts - selectedSet
    // Unpinned text actions stay reachable from the Plus menu.
    val hiddenMenuShortcuts = hiddenAttachments + (composerMenuTextShortcuts intersect available) - selectedSet
    val hasMoreActions = hiddenMenuShortcuts.isNotEmpty() || capabilities.hasGifSearch
    val liveShortcuts = selectedShortcuts.filter { it != ComposerShortcut.More || hasMoreActions }
    return ComposerToolbarInventory(liveShortcuts, hiddenAttachments, hiddenMenuShortcuts)
}

/**
 * Bindings that keep their identity while every input is equal. The class holds lists and lambdas, so the toolbar
 * compares it by instance; rebuilding it on every composer pass, once per keystroke, defeated skipping.
 * Attachment actions recheck [canActivate] when invoked.
 */
@Composable
@Suppress("LongParameterList") // Mirrors the bindings' own fields.
internal fun rememberComposerToolbarBindings(
    onRouteOrigin: (ComposerShortcut, Rect?) -> Unit,
    toolbar: Pair<ComposerToolbarSettings, List<ComposerShortcut>>,
    attachmentActions: Map<ComposerShortcut, () -> Unit>,
    transactionActive: Boolean,
    draftEditsOpen: Boolean,
    menuOffersDraftEdits: Boolean,
    onCustomize: (() -> Unit)?,
    guards: ComposerToolbarGuards,
    onVoiceBounds: (Rect?) -> Unit,
    voiceLauncherVisible: Boolean,
    translate: ComposerTranslateToggle?,
    agent: ComposerAgentSlot? = null,
    commandsActive: () -> Boolean = { false },
): ComposerToolbarBindings {
    val guardedActions =
        remember(attachmentActions, guards) {
            attachmentActions.mapValues { (shortcut, action) ->
                val guard =
                    when (shortcut) {
                        ComposerShortcut.Commands -> guards.canEditDraft
                        in composerDictationAttachmentShortcuts -> guards.canComposeAction
                        else -> guards.canActivate
                    }
                { if (guard()) action() }
            }
        }
    return remember(
        onRouteOrigin,
        toolbar,
        guardedActions,
        transactionActive,
        draftEditsOpen,
        menuOffersDraftEdits,
        onCustomize,
        guards,
        onVoiceBounds,
        voiceLauncherVisible,
        translate,
        agent,
        commandsActive,
    ) {
        ComposerToolbarBindings(
            onRouteOrigin = onRouteOrigin,
            settings = toolbar.first,
            shortcuts = toolbar.second,
            attachmentActions = guardedActions,
            transactionActive = transactionActive,
            draftEditsOpen = draftEditsOpen,
            menuOffersDraftEdits = menuOffersDraftEdits,
            onCustomize = onCustomize,
            canActivate = guards.canActivate,
            canEditDraft = guards.canEditDraft,
            canComposeAction = guards.canComposeAction,
            onVoiceBounds = onVoiceBounds,
            voiceLauncherVisible = voiceLauncherVisible,
            translate = translate,
            agent = agent,
            commandsActive = commandsActive,
        )
    }
}

/** Whether locked voice recording controls belong on the physical start edge for the saved voice side. */
internal fun composerLockedVoiceAtStart(
    showMicButton: Boolean,
    voiceLocked: Boolean,
    voiceSelected: Boolean,
    settings: ComposerToolbarSettings,
    layoutDirection: LayoutDirection,
): Boolean =
    showMicButton &&
        voiceLocked &&
        voiceSelected &&
        settings.side(ComposerShortcut.VoiceNote) ==
        if (layoutDirection == LayoutDirection.Rtl) ComposerShortcutSide.Right else ComposerShortcutSide.Left

/** Splits the admitted bindings into the physical start and end groups, each keeping only its own side's shortcuts. */
internal fun ComposerToolbarBindings.splitBySide(physicalStart: ComposerShortcutSide) =
    copy(shortcuts = shortcuts.filter { settings.side(it) == physicalStart }) to
        copy(shortcuts = shortcuts.filter { settings.side(it) != physicalStart })
