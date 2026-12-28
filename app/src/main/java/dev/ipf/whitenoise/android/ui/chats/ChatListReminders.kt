@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.declineDiagnosticsInvitation
import dev.ipf.whitenoise.android.state.diagnosticsInvitation
import dev.ipf.whitenoise.android.state.signUpProfileDelivery
import kotlinx.coroutines.delay

internal const val DIAGNOSTICS_INVITATION_TAG = "chats.diagnostics_invitation"
internal const val DIAGNOSTICS_INVITATION_REVIEW_TAG = "chats.diagnostics_invitation.review"
internal const val DIAGNOSTICS_INVITATION_DECLINE_TAG = "chats.diagnostics_invitation.decline"

/**
 * The chat list shows at most one reminder card. A profile that sign-up couldn't publish comes first, then saving a
 * new key; the deferred diagnostics question follows once those are settled, so a new account is never asked two
 * things at once.
 */
@Composable
internal fun ChatListReminders(
    appState: WhiteNoiseAppState,
    controller: ChatsController,
    visible: Boolean,
    onSaveKey: (() -> Unit)?,
    onWelcome: ((WelcomeAction) -> Unit)? = null,
) {
    if (!visible) return
    val unpublished = appState.signUpProfileDelivery.notice(appState.activeAccount?.accountIdHex)
    if (unpublished != null) {
        SignUpProfileReminder(appState, unpublished, onEditProfile = { onWelcome?.invoke(WelcomeAction.EditProfile) })
        return
    }
    val hasConversations =
        controller.boundAccountRef == appState.activeAccountRef &&
            (controller.items.isNotEmpty() || controller.archivedItems.isNotEmpty())
    val keyReminder =
        onSaveKey != null && appState.privateKeyReminders.shows(appState.activeAccount, hasConversations)
    if (keyReminder) {
        PrivateKeyReminder(appState, controller, visible = true, onSaveKey = onSaveKey)
    } else {
        DiagnosticsInvitationReminder(appState, hasConversations)
    }
}

/**
 * Asks a new install about diagnostics once a conversation exists or after a few minutes of use, instead of during
 * sign up. Review opens the diagnostics sheet; No thanks declines both choices and deletes the logs kept so far.
 */
@Composable
internal fun DiagnosticsInvitationReminder(
    appState: WhiteNoiseAppState,
    hasConversations: Boolean,
) {
    val invitation = appState.diagnosticsInvitation
    val askable by produceState(
        invitation.askable(hasConversations),
        invitation.pending,
        invitation.readyAtMs,
        hasConversations,
    ) {
        value = invitation.askable(hasConversations)
        if (!value) {
            val wait = invitation.askDelayRemainingMs() ?: return@produceState
            delay(wait)
            value = invitation.askable(hasConversations)
        }
    }
    var declining by remember { mutableStateOf(false) }
    val ready = appState.activeAccountRef != null && appState.diagnostics.snapshot != null
    if (!askable || !ready || invitation.openRequested) return
    DiagnosticsInvitationBanner(
        enabled = !declining,
        onReview = { invitation.openRequested = true },
        onDecline = {
            declining = true
            appState.launchMutation {
                try {
                    appState.declineDiagnosticsInvitation()
                } finally {
                    declining = false
                }
            }
        },
    )
}

/** The diagnostics question in the shared chat-list reminder card. */
@Composable
internal fun DiagnosticsInvitationBanner(
    onReview: () -> Unit,
    onDecline: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    ChatListReminderCard(
        title = stringResource(R.string.diagnostics_invitation_title),
        body = stringResource(R.string.diagnostics_invitation_body),
        dismissLabel = stringResource(R.string.diagnostics_invitation_decline),
        actionLabel = stringResource(R.string.diagnostics_invitation_review),
        onDismiss = onDecline,
        onAction = onReview,
        modifier = modifier,
        tag = DIAGNOSTICS_INVITATION_TAG,
        dismissTag = DIAGNOSTICS_INVITATION_DECLINE_TAG,
        actionTag = DIAGNOSTICS_INVITATION_REVIEW_TAG,
        enabled = enabled,
    )
}
