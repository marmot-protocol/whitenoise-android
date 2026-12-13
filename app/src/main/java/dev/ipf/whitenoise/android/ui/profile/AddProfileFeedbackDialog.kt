package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.Composable
import dev.ipf.whitenoise.android.state.ToastMessage
import dev.ipf.whitenoise.android.ui.common.NativeFeedbackDialog

/** Keeps the native create/Amber result visible above the secure full-screen window, including safe-report Copy. */
@Suppress("FunctionNaming")
@Composable
internal fun AddProfileFeedbackDialog(
    feedback: ToastMessage,
    onDismiss: () -> Unit,
) = NativeFeedbackDialog(
    feedback = feedback,
    onDismiss = onDismiss,
    tagPrefix = "add-profile-feedback",
)
