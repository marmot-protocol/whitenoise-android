package dev.ipf.whitenoise.android.ui.common

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Coordinates terminal actions on a Material modal bottom sheet without double-invocation.
 * User taps through [close] dispatch immediately while [SheetState.hide] runs concurrently,
 * whereas [closeWhenReady] waits for an active busy veto before hiding and committing.
 */
@OptIn(ExperimentalMaterial3Api::class)
internal class SheetTerminalMotion(
    private val sheet: SheetState,
    private val scope: CoroutineScope,
) {
    private var active = true
    private var accepted by mutableStateOf(false)

    val acceptsInput: Boolean get() = active && !accepted

    /** A pending result loses authority as soon as Close wins or Material starts hiding the sheet. */
    val acceptsPendingResult: Boolean get() = acceptsInput && sheet.targetValue != SheetValue.Hidden

    private var job: Job? = null

    /**
     * Dispatches [action] immediately on tap (at most once) while starting Material's hide transition
     * concurrently, unless the sheet vetoes hiding via its confirmation callback.
     */
    fun close(action: () -> Unit) {
        if (!active || accepted) return
        accepted = true
        var dispatched = false
        var rejected = false
        val hideJob =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    if (needsHide()) sheet.hide()
                } finally {
                    if (!dispatched && active && isSettledHidden()) {
                        dispatched = true
                        action()
                    } else if (!dispatched) {
                        // A veto or cancelled hide before dispatch leaves the current owner retryable.
                        rejected = true
                        accepted = false
                    }
                }
            }
        job = hideJob
        val shouldDispatch = !dispatched && !rejected && active
        if (shouldDispatch && hideJob.isActive) {
            dispatched = true
            action()
        }
    }

    /** Returns whether the sheet still needs Material's [SheetState.hide] call to reach Hidden. */
    private fun needsHide(): Boolean = sheet.currentValue != SheetValue.Hidden || sheet.targetValue != SheetValue.Hidden

    /** Returns whether the sheet has settled cleanly into [SheetValue.Hidden]. */
    private fun isSettledHidden(): Boolean = !sheet.isVisible && sheet.targetValue == SheetValue.Hidden

    /** Waits for the caller's composed busy veto to clear before Material hide. */
    fun closeWhenReady(
        ready: () -> Boolean,
        action: () -> Unit,
    ) {
        if (!active || accepted) return
        accepted = true
        job =
            scope.launch {
                var completed = false
                try {
                    snapshotFlow { ready() }.first { it }
                    if (sheet.currentValue != SheetValue.Hidden || sheet.targetValue != SheetValue.Hidden) sheet.hide()
                    if (active && !sheet.isVisible && sheet.targetValue == SheetValue.Hidden) {
                        completed = true
                        action()
                    }
                } finally {
                    // A veto or cancelled hide never commits the result and leaves a current owner retryable.
                    if (!completed) accepted = false
                }
            }
    }

    /** Dispatches [action] with [value] immediately on tap while hiding the sheet concurrently. */
    fun <T> close(
        value: T,
        action: (T) -> Unit,
    ) = close { action(value) }

    /** Cancels any in-flight hide coroutine when the owning sheet leaves composition. */
    fun dispose() {
        active = false
        job?.cancel()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun rememberSheetTerminalMotion(
    sheet: SheetState,
    ownerKey: Any? = sheet,
): SheetTerminalMotion {
    val scope = rememberCoroutineScope()
    val terminal = remember(sheet, ownerKey) { SheetTerminalMotion(sheet, scope) }
    DisposableEffect(terminal) { onDispose { terminal.dispose() } }
    return terminal
}
