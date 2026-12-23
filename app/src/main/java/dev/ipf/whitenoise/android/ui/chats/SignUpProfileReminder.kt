@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.SignUpProfileNotice
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.signUpProfileDelivery

internal const val SIGN_UP_PROFILE_REMINDER_TAG = "chats.sign_up_profile"
internal const val SIGN_UP_PROFILE_REMINDER_ACTION_TAG = "chats.sign_up_profile.action"
internal const val SIGN_UP_PROFILE_REMINDER_NOT_NOW_TAG = "chats.sign_up_profile.not_now"

/**
 * Tells the active account that the photo or text it signed up with was not published. Retry sends it again. When the
 * app stopped before it was published, [onEditProfile] opens the profile instead.
 */
@Composable
internal fun SignUpProfileReminder(
    appState: WhiteNoiseAppState,
    notice: SignUpProfileNotice,
    onEditProfile: () -> Unit,
) {
    val accountIdHex = appState.activeAccount?.accountIdHex ?: return
    val delivery = appState.signUpProfileDelivery
    SignUpProfileReminderBanner(
        notice = notice,
        onAction = {
            if (notice == SignUpProfileNotice.Retry) {
                delivery.retry(accountIdHex)
            } else if (appState.activeAccount?.accountIdHex == accountIdHex) {
                delivery.forget(accountIdHex)
                onEditProfile()
            }
        },
        onNotNow = { delivery.forget(accountIdHex) },
    )
}

/** The unpublished-profile notice in the shared chat-list reminder card. */
@Composable
internal fun SignUpProfileReminderBanner(
    notice: SignUpProfileNotice,
    onAction: () -> Unit,
    onNotNow: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val retry = notice == SignUpProfileNotice.Retry
    ChatListReminderCard(
        title = stringResource(R.string.signup_profile_incomplete_title),
        body = stringResource(if (retry) R.string.signup_publish_failed else R.string.signup_leave_profile_detail),
        dismissLabel = stringResource(R.string.private_key_reminder_not_now),
        actionLabel = stringResource(if (retry) R.string.retry else R.string.first_run_edit_profile),
        onDismiss = onNotNow,
        onAction = onAction,
        modifier = modifier,
        tag = SIGN_UP_PROFILE_REMINDER_TAG,
        dismissTag = SIGN_UP_PROFILE_REMINDER_NOT_NOW_TAG,
        actionTag = SIGN_UP_PROFILE_REMINDER_ACTION_TAG,
    )
}
