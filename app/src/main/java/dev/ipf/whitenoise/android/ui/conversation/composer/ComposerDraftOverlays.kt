package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** The inline picker and its actions belong to the draft that opened them. */
internal class ComposerDraftOverlays {
    val emojiPickerOpen = mutableStateOf(false)
    val emojiPickerRequested = mutableStateOf(false)
    val emojiSearchActive = mutableStateOf(false)
    val keyboardRestorePending = mutableStateOf(false)
    var isCurrent = true
        private set

    /** Rejects callbacks retained past a draft switch or composer disposal. */
    fun guard(action: () -> Unit): () -> Unit = { if (isCurrent) action() }

    /** Retires actions before closing the hoisted menu. */
    fun retire(sheet: ComposerAttachmentSheetState) {
        isCurrent = false
        sheet.dismiss()
    }
}

/** Starts independent input overlays for each draft owner and closes its menu when it retires. */
@Composable
internal fun rememberComposerDraftOverlays(
    draftKey: Any?,
    accountRef: String?,
    groupId: String?,
    sheet: ComposerAttachmentSheetState,
): ComposerDraftOverlays {
    val overlays = remember(draftKey, accountRef, groupId, sheet) { ComposerDraftOverlays() }
    DisposableEffect(overlays) {
        onDispose { overlays.retire(sheet) }
    }
    return overlays
}

/** Hands off open composer overlays and raises the keyboard when `/` opens the command list. */
@Suppress("LongParameterList")
internal fun openComposerCommandsInput(
    emojiPickerOpen: Boolean,
    targetImePaneHeight: Dp,
    onDismissAttachments: () -> Unit,
    onRestoreKeyboardFromEmojiPane: () -> Unit,
    onMarkImePending: () -> Unit,
    focus: FocusRequester,
    keyboardController: SoftwareKeyboardController?,
) {
    onDismissAttachments()
    if (emojiPickerOpen) {
        onRestoreKeyboardFromEmojiPane()
    } else {
        if (targetImePaneHeight <= 0.dp) onMarkImePending()
        runCatching { focus.requestFocus() }
        keyboardController?.show()
    }
}

/** True when `/` should hold draft insertion and palette reveal until the rising software keyboard starts moving. */
@Suppress("LongParameterList")
internal fun shouldDeferCommandsOpenUntilImeRise(
    motionEnabled: Boolean,
    emojiPickerOpen: Boolean,
    liveImePaneHeight: Dp,
    targetImePaneHeight: Dp,
    keyboardControllerAvailable: Boolean,
    hardwareKeyboardActive: Boolean,
    opening: Boolean,
): Boolean {
    val canDefer = opening && motionEnabled
    val keyboardClosed = liveImePaneHeight <= 0.dp && targetImePaneHeight <= 0.dp
    val softwareImeExpected = keyboardControllerAvailable && !hardwareKeyboardActive && !emojiPickerOpen
    return canDefer && keyboardClosed && softwareImeExpected
}
