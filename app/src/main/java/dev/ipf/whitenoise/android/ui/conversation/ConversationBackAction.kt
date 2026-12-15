package dev.ipf.whitenoise.android.ui.conversation

internal enum class ConversationBackAction {
    CLEAR_TEXT_SELECTION,
    CLEAR_MESSAGE_SELECTION,
    CLOSE_SEARCH,
    DISMISS_COMPOSER,
    NAVIGATE_UP,
}

internal fun conversationBackAction(
    textSelectionActive: Boolean,
    messageSelectionActive: Boolean,
    searchOpen: Boolean,
    composerFocused: Boolean,
    imeIsOpen: Boolean,
    composerDismissInProgress: Boolean,
): ConversationBackAction =
    when {
        textSelectionActive -> ConversationBackAction.CLEAR_TEXT_SELECTION
        messageSelectionActive -> ConversationBackAction.CLEAR_MESSAGE_SELECTION
        searchOpen -> ConversationBackAction.CLOSE_SEARCH
        composerDismissInProgress -> ConversationBackAction.NAVIGATE_UP
        composerFocused || imeIsOpen -> ConversationBackAction.DISMISS_COMPOSER
        else -> ConversationBackAction.NAVIGATE_UP
    }

/**
 * Wait until the IME inset reaches its animation target and holds there,
 * without issuing per-frame scroll writes.
 *
 * A paused drag may hold the inset below its target indefinitely. Count only
 * consecutive frames at the same target. Foreground callers cancel on close.
 * A menu restoring a hidden keyboard can see the previous hide finish first,
 * so it requires a positive target and bounds this wait with its own timeout.
 */
internal suspend fun awaitImeInsetAtTarget(
    stableFramesRequired: Int = 2,
    requireOpen: Boolean = false,
    readInset: () -> Int,
    readTargetInset: () -> Int,
    awaitFrame: suspend () -> Unit,
) {
    var stableFrames = 0
    var previousTarget: Int? = null
    while (true) {
        awaitFrame()
        val target = readTargetInset()
        if (previousTarget != target) stableFrames = 0
        previousTarget = target
        val reached = (!requireOpen || target > 0) && readInset() == target
        stableFrames = if (reached) stableFrames + 1 else 0
        if (stableFrames >= stableFramesRequired.coerceAtLeast(1)) return
    }
}

internal enum class ComposerPreImeBackAction {
    IGNORE,
    CONSUME,
    DISMISS,
}

internal fun composerPreImeBackAction(
    enabled: Boolean,
    isBackKey: Boolean,
    isKeyDown: Boolean,
): ComposerPreImeBackAction =
    when {
        !enabled || !isBackKey -> ComposerPreImeBackAction.IGNORE
        isKeyDown -> ComposerPreImeBackAction.DISMISS
        else -> ComposerPreImeBackAction.CONSUME
    }
