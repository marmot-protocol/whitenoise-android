package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.Composable
import androidx.compose.ui.window.SecureFlagPolicy
import dev.ipf.whitenoise.android.state.ToastMessage
import dev.ipf.whitenoise.android.ui.common.NativeFeedbackDialog

/** Keeps the native profile/group result visible above the secure full-screen window, including safe-report Copy. */
@Suppress("FunctionNaming")
@Composable
internal fun PersonProfileFeedbackDialog(
    feedback: ToastMessage,
    onDismiss: () -> Unit,
    securePolicy: SecureFlagPolicy = SecureFlagPolicy.Inherit,
) = NativeFeedbackDialog(
    feedback = feedback,
    onDismiss = onDismiss,
    tagPrefix = "person-profile-feedback",
    securePolicy = securePolicy,
)

/** Mirrors only newly delivered native feedback; previously visible global notices are not replayed. */
internal fun personProfileFeedback(
    previous: ToastMessage?,
    current: ToastMessage?,
): ToastMessage? = current?.takeIf { it !== previous }
