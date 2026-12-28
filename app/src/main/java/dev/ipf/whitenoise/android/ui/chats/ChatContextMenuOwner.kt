package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow

/** One account/runtime presentation owns unique openings, including the pointer that opened each menu. */
internal class ChatContextMenuOwner {
    var token: Any? by mutableStateOf(null)
        private set
    var pointerHeld by mutableStateOf(false)
        private set
    var touchX: Float? by mutableStateOf(null)
        private set
    private var disposed = false
    private var activeOpening = false
    val isActive: Boolean get() = !disposed

    /** Every opening receives a fresh identity; a disposed route cannot start another one. */
    fun open(held: Boolean): Any? {
        if (disposed) return null
        val next = Any()
        activeOpening = true
        pointerHeld = held
        token = next
        return next
    }

    /** A real press updates the held opening. An accessible action starts its own opening. */
    fun openAt(
        touchX: Float?,
        heldToken: Any?,
    ) {
        if (disposed) return
        if (!isCurrent(heldToken)) open(held = false)
        this.touchX = touchX
    }

    /** Identity comparison rejects a closed opening and every older opening, even for the same row. */
    fun isCurrent(candidate: Any?): Boolean = activeOpening && isLatest(candidate)

    /** A range gesture may outlive its closed menu, but cannot outlive a replacement opening or route. */
    fun isLatest(candidate: Any?): Boolean = !disposed && candidate != null && token === candidate

    /** Only the pointer belonging to this opening can hand focus to its popup. */
    fun release(candidate: Any?) {
        if (isCurrent(candidate)) pointerHeld = false
    }

    /** Retain the display key for exit animation while immediately revoking command and dismissal ownership. */
    fun dismiss(candidate: Any?) {
        if (isCurrent(candidate)) {
            activeOpening = false
            pointerHeld = false
        }
    }

    /**
     * Hands the menu over when the list stops accepting input. That cancels the hold that opened it, so no release
     * follows and the menu would otherwise stay unusable under a finger that rests on a moving list.
     */
    @Composable
    @NonRestartableComposable
    fun CancelledHoldEffect(acceptsInput: () -> Boolean) {
        LaunchedEffect(this, acceptsInput) {
            snapshotFlow { pointerHeld && !acceptsInput() }.collect { cancelled -> if (cancelled) pointerHeld = false }
        }
    }

    /** Dismisses the current opening when its row leaves the viewport after the pointer is released. */
    @Composable
    @NonRestartableComposable
    fun AnchorViewportEffect(
        listState: LazyListState,
        anchorState: MutableState<String?>,
    ) {
        LaunchedEffect(listState, anchorState.value, token, pointerHeld) {
            val anchorId = anchorState.value ?: return@LaunchedEffect
            val opening = token
            // Lazy reuse can retain a composed anchor after it leaves the viewport.
            snapshotFlow {
                listState.layoutInfo.visibleItemsInfo.any { visible ->
                    visible.key == anchorId &&
                        visible.offset + visible.size > listState.layoutInfo.viewportStartOffset &&
                        visible.offset < listState.layoutInfo.viewportEndOffset
                }
            }.collect { anchorVisible ->
                if (!anchorVisible && !pointerHeld && isCurrent(opening)) {
                    anchorState.value = null
                    dismiss(opening)
                }
            }
        }
    }

    /** Teardown permanently revokes every captured callback, including after account/route recreation. */
    fun dispose() {
        disposed = true
        activeOpening = false
        pointerHeld = false
        token = null
    }
}
