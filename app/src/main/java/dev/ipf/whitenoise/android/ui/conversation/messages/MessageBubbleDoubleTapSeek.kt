@file:Suppress("MatchingDeclarationName") // Link coordination and its row observer form one gesture contract.

package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.whitenoise.android.ui.common.isSecondaryMousePress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Kind of an ordinary text message that can own an edit or reaction shortcut. */
private const val DOUBLE_TAP_TEXT_KIND = 9uL

/** Only ordinary, addressable text bubbles support the edit and quick reaction gestures. */
internal fun AppMessageRecordFfi.supportsTextShortcut(): Boolean {
    val ordinaryText = kind == DOUBLE_TAP_TEXT_KIND && sticker == null
    return ordinaryText && messageIdHex.isNotBlank()
}

/** Defers link activation only while read-aloud owns the conversation. */
internal class TtsLinkTapCoordinator(
    private val scope: CoroutineScope,
    private val isReadAloudActive: () -> Boolean,
    private val doubleTapTimeoutMillis: Long,
) {
    private var pendingActivation: Job? = null
    private var pointerActivationArmed = false

    fun beginPointerActivation() {
        pointerActivationArmed = isReadAloudActive()
    }

    fun endPointerActivation() {
        pointerActivationArmed = false
    }

    fun activate(action: () -> Unit) {
        val defer = pointerActivationArmed && isReadAloudActive()
        pointerActivationArmed = false
        if (!defer) {
            action()
            return
        }
        pendingActivation?.cancel()
        pendingActivation =
            scope.launch {
                delay(doubleTapTimeoutMillis)
                action()
                pendingActivation = null
            }
    }

    fun cancelPendingActivation() {
        pointerActivationArmed = false
        pendingActivation?.cancel()
        pendingActivation = null
    }
}

/**
 * Observes unconsumed taps after child controls have had their turn. This keeps
 * links, mentions, media controls, scrolling, and reply swipes authoritative;
 * only nearby taps on the same row may seek, edit or react.
 */
@Composable
@Suppress("ComplexCondition", "CyclomaticComplexMethod", "LongMethod")
internal fun Modifier.observeMessageTextDoubleTap(
    enabled: Boolean,
    allowConsumedTapAt: (Offset) -> Boolean,
    onPointerDown: (Offset) -> Unit,
    onPointerFinished: () -> Unit,
    onDoubleTap: (Offset) -> Unit,
    owner: Any? = null,
    secondaryClickOpensActions: Boolean = false,
): Modifier {
    val currentAllowConsumedTapAt = rememberUpdatedState(allowConsumedTapAt)
    val currentOnPointerDown = rememberUpdatedState(onPointerDown)
    val currentOnPointerFinished = rememberUpdatedState(onPointerFinished)
    val currentOnDoubleTap = rememberUpdatedState(onDoubleTap)
    val currentEnabled = rememberUpdatedState(enabled)
    // Callback refresh is state-backed, so sentence recomposition does not
    // restart gesture recognition or leave a stale closure behind. The node also
    // stays mounted while disabled, so toggling availability never restructures
    // the row's modifier chain beneath an active hold.
    // Discard a half-completed gesture when the same row is rebound to another owner.
    return pointerInput(owner, secondaryClickOpensActions) {
        var previousTapAt = 0L
        var previousTapPosition: Offset? = null
        awaitEachGesture {
            val down =
                awaitFirstDown(
                    requireUnconsumed = false,
                    pass = PointerEventPass.Final,
                )
            if (!currentEnabled.value || (secondaryClickOpensActions && currentEvent.isSecondaryMousePress(down))) {
                // Secondary clicks belong to message actions, even when they land on a link.
                previousTapAt = 0L
                previousTapPosition = null
                return@awaitEachGesture
            }
            val allowConsumedTap = currentAllowConsumedTapAt.value(down.position)
            currentOnPointerDown.value(down.position)
            var movedTooFar = false
            var consumed = down.isConsumed
            var upAt = 0L
            var upPosition: Offset? = null
            while (upPosition == null) {
                val event = awaitPointerEvent(pass = PointerEventPass.Final)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                consumed = consumed || change.isConsumed
                if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                    movedTooFar = true
                }
                if (!change.pressed) {
                    upAt = change.uptimeMillis
                    upPosition = change.position
                }
            }
            val observedUp = upPosition
            currentOnPointerFinished.value()
            if (
                observedUp == null ||
                movedTooFar ||
                (consumed && !allowConsumedTap)
            ) {
                previousTapAt = 0L
                previousTapPosition = null
                return@awaitEachGesture
            }
            val elapsed = upAt - previousTapAt
            val previousPosition = previousTapPosition
            val closeEnough =
                previousPosition != null &&
                    (observedUp - previousPosition).getDistance() <= viewConfiguration.touchSlop
            if (
                closeEnough &&
                elapsed in viewConfiguration.doubleTapMinTimeMillis..viewConfiguration.doubleTapTimeoutMillis
            ) {
                previousTapAt = 0L
                previousTapPosition = null
                currentOnDoubleTap.value(observedUp)
            } else {
                previousTapAt = upAt
                previousTapPosition = observedUp
            }
            // The observer never consumes pointer changes. Consumed child
            // gestures are ignored except links, whose activation is
            // deliberately deferred so the second tap can become a seek.
        }
    }
}

/** Active playback owns seeking. Only two ordinary text taps may edit or toggle a reaction. */
internal fun MessageBubbleReadAloud.handleTextDoubleTap(
    press: Offset,
    actions: MessageBubbleActions,
    canEdit: Boolean,
    reaction: String?,
    runtime: Int,
    hitText: () -> Boolean,
) {
    when {
        (reaction == null && !canEdit) || ownsActiveReadAloud() -> seekSpeakAloudAt(press)
        !hitText() -> Unit
        reaction != null -> actions.reactToDoubleTap(reaction, runtime)
        else -> actions.beginEdit()
    }
}
