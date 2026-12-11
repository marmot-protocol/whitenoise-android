package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.ui.geometry.Rect

internal fun FocusedMessageAction.withTerminalCallbacks(close: (() -> Unit) -> Unit): FocusedMessageAction =
    withTerminalCallbacks(close = close, handoffPreview = { null }, onHandoff = null)

internal fun FocusedMessageAction.withTerminalCallbacks(
    close: (() -> Unit) -> Unit,
    handoffPreview: () -> Rect?,
    onHandoff: (() -> Unit)?,
): FocusedMessageAction =
    if (!dismissBeforeActivation) {
        this
    } else {
        val dispatch: (() -> Unit) -> Unit = { fallback ->
            val handoff = handoffBeforeDismiss
            if (handoff != null && handoff(handoffPreview())) {
                onHandoff?.invoke() ?: close {}
            } else {
                close(fallback)
            }
        }
        copy(
            onClick = { dispatch(onClick) },
            onClickAt =
                onClickAt?.let { activate ->
                    { origin -> dispatch { activate(origin) } }
                },
        )
    }
