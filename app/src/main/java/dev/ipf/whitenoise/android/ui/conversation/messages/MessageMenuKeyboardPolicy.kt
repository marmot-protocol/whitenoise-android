package dev.ipf.whitenoise.android.ui.conversation.messages

import dev.ipf.whitenoise.android.diagnostics.InteractionPerformance
import dev.ipf.whitenoise.android.diagnostics.PerformanceInteraction

internal enum class MessageMenuKeyboardOwner { Composer, Search }

/** One transient restore intent, owned by a single conversation/controller lifetime. */
internal class MessageMenuKeyboardPolicy {
    var pendingRestore = false
        private set
    var resumeRestoreCancelled = false
        private set
    private var owner = MessageMenuKeyboardOwner.Composer
    private var replyAtOpen: String? = null
    private var editAtOpen: String? = null

    /**
     * Captures the keyboard owner and targets; returns whether this menu owns a pending restore. A menu opens
     * when its long press fires, so a `message_menu_open` interaction starts here rather than at the touch.
     */
    fun open(
        imeOpen: Boolean,
        replyTarget: String?,
        editTarget: String?,
        focusOwner: MessageMenuKeyboardOwner = MessageMenuKeyboardOwner.Composer,
        restoreInFlight: Boolean = false,
    ): Boolean {
        InteractionPerformance.begin(PerformanceInteraction.MESSAGE_MENU_OPEN, fromInput = false)
        pendingRestore = imeOpen || restoreInFlight
        owner = focusOwner
        replyAtOpen = replyTarget
        editAtOpen = editTarget
        return pendingRestore
    }

    /** Only a newly established target delegates the raise to Reply/Edit. Removal is a dismissal. */
    fun close(
        replyTarget: String?,
        editTarget: String?,
        selectionMode: Boolean = false,
    ): MessageMenuKeyboardOwner? {
        val takeover =
            (replyTarget != null && replyTarget != replyAtOpen) ||
                (editTarget != null && editTarget != editAtOpen)
        val restore = owner.takeIf { pendingRestore && !takeover && !selectionMode }
        cancel()
        return restore
    }

    /** Marks restoration cancelled for resume and discards the current menu restore intent. */
    fun pause() {
        resumeRestoreCancelled = true
        cancel()
    }

    /** Clears the pause cancellation marker after the resume handler consumes it. */
    fun resumeConsumed() {
        resumeRestoreCancelled = false
    }

    /** Discards the pending restore and captured targets without clearing the resume cancellation marker. */
    fun cancel() {
        pendingRestore = false
        replyAtOpen = null
        editAtOpen = null
    }
}
