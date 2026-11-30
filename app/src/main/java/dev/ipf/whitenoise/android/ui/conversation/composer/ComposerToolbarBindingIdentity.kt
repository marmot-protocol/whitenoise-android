@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import dev.ipf.whitenoise.android.state.ComposerShortcut
import dev.ipf.whitenoise.android.state.ComposerShortcutSide
import dev.ipf.whitenoise.android.state.ComposerToolbarSettings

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
    canActivate: () -> Boolean,
    canEditDraft: () -> Boolean,
    onVoiceBounds: (Rect?) -> Unit,
    voiceLauncherVisible: Boolean,
    translate: ComposerTranslateToggle?,
    agent: (@Composable (Modifier) -> Unit)? = null,
): ComposerToolbarBindings {
    val guardedActions =
        remember(attachmentActions, canActivate) {
            attachmentActions.mapValues { (_, action) -> { if (canActivate()) action() } }
        }
    return remember(
        onRouteOrigin,
        toolbar,
        guardedActions,
        transactionActive,
        draftEditsOpen,
        menuOffersDraftEdits,
        onCustomize,
        canActivate,
        canEditDraft,
        onVoiceBounds,
        voiceLauncherVisible,
        translate,
        agent,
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
            canActivate = canActivate,
            canEditDraft = canEditDraft,
            onVoiceBounds = onVoiceBounds,
            voiceLauncherVisible = voiceLauncherVisible,
            translate = translate,
            agent = agent,
        )
    }
}

/** Splits the admitted bindings into the physical start and end groups, each keeping only its own side's shortcuts. */
internal fun ComposerToolbarBindings.splitBySide(physicalStart: ComposerShortcutSide) =
    copy(shortcuts = shortcuts.filter { settings.side(it) == physicalStart }) to
        copy(shortcuts = shortcuts.filter { settings.side(it) != physicalStart })
