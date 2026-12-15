package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember

/** The inline picker and its actions belong to the draft that opened them. */
internal class ComposerDraftOverlays {
    val emojiPickerOpen = mutableStateOf(false)
    val emojiPickerRequested = mutableStateOf(false)
    val emojiSearchActive = mutableStateOf(false)
    val keyboardRestorePending = mutableStateOf(false)
    var isCurrent = true
        private set

    /** Only the active draft can move the transcript when search opens or closes. */
    fun updateEmojiSearch(
        active: Boolean,
        onBottomInputChanged: () -> Unit,
    ) {
        emojiSearchActive.value = active
        if (isCurrent) onBottomInputChanged()
    }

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
