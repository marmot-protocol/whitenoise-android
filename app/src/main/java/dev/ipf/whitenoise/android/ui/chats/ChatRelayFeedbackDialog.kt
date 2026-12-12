package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.Composable
import androidx.compose.ui.window.SecureFlagPolicy
import dev.ipf.whitenoise.android.state.ToastMessage
import dev.ipf.whitenoise.android.ui.common.NativeFeedbackDialog

/** Keeps the native relay mutation result visible above the secure full-screen window, including safe-report Copy. */
@Suppress("FunctionNaming")
@Composable
internal fun ChatRelayFeedbackDialog(
    feedback: ToastMessage,
    onDismiss: () -> Unit,
    securePolicy: SecureFlagPolicy = SecureFlagPolicy.Inherit,
) = NativeFeedbackDialog(
    feedback = feedback,
    onDismiss = onDismiss,
    tagPrefix = "chat-relay-feedback",
    securePolicy = securePolicy,
)
