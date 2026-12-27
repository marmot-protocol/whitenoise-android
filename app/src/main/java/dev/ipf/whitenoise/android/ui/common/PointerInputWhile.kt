package dev.ipf.whitenoise.android.ui.common

import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * [pointerInput] that runs [detect] only while [accepts] holds, or always without one.
 *
 * [accepts] reads snapshot state, so a change cancels or restarts the detector as removing or adding the modifier
 * would, without running the composable that applies it.
 */
internal fun Modifier.pointerInputWhile(
    accepts: (() -> Boolean)?,
    key: Any?,
    detect: suspend PointerInputScope.() -> Unit,
): Modifier =
    pointerInput(key, accepts) {
        if (accepts == null) return@pointerInput detect()
        coroutineScope {
            var detector: Job? = null
            snapshotFlow(accepts).collect { accepted ->
                // Joined, so a cancelled gesture has cleaned up before the next one can start.
                detector?.cancelAndJoin()
                // Undispatched, so the detector already waits when the press that started this block arrives.
                detector = if (accepted) launch(start = CoroutineStart.UNDISPATCHED) { detect() } else null
            }
        }
    }
