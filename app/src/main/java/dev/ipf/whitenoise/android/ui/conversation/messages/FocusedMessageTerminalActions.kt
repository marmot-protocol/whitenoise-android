package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.ui.geometry.Rect

internal fun FocusedMessageAction.withTerminalCallbacks(
    close: (() -> Unit) -> Unit,
    handoffPreview: (() -> Rect?)? = null,
    onHandoff: (() -> Unit)? = null,
): FocusedMessageAction =
    if (!dismissBeforeActivation) {
        this
    } else {
        val dispatch: (() -> Unit) -> Unit = { fallback ->
            val handoff = handoffBeforeDismiss
            if (handoff != null && handoff(handoffPreview?.invoke())) {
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
