package dev.ipf.whitenoise.android.share

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.PersonalInviteLink
import dev.ipf.whitenoise.android.core.WhiteNoiseUrls
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.runCatchingCancellable

/**
 * Carries the sender's profile link in both the share and its QR, with a key that can still be pasted.
 */
internal fun inviteContent(
    senderName: String?,
    senderNpub: String?,
): WhiteNoiseInviteContent {
    val name = senderName?.trim()?.takeIf(String::isNotEmpty)
    val npub = senderNpub?.trim()
    val inviteUrl = npub?.let(PersonalInviteLink::url)
    return if (name != null && npub != null && inviteUrl != null) {
        WhiteNoiseInviteContent(
            AppText.Resource(R.string.invite_message_personal, listOf(name, npub, inviteUrl)),
            inviteUrl,
        )
    } else {
        WhiteNoiseInviteContent(AppText.Resource(R.string.invite_message), WhiteNoiseUrls.DOWNLOAD)
    }
}

internal data class WhiteNoiseInviteContent(
    val text: AppText.Resource,
    val qrUrl: String,
)

/** Localized share-sheet title and the active account's invite text, resolved in composition. */
internal data class WhiteNoiseInvite(
    val title: String,
    val message: String,
    val qrUrl: String,
)

/** The active account's invite, shared from every invite entry point. */
@Composable
internal fun activeAccountInvite(appState: WhiteNoiseAppState): WhiteNoiseInvite {
    val accountIdHex = appState.activeAccount?.accountIdHex
    val (text, qrUrl) =
        inviteContent(
            senderName = accountIdHex?.let(appState::networkDisplayNameOrNull),
            senderNpub = accountIdHex?.let(appState::npubForDisplay),
        )
    return WhiteNoiseInvite(
        title = stringResource(R.string.invite_to_white_noise),
        message = stringResource(text.resId, *text.args.toTypedArray()),
        qrUrl = qrUrl,
    )
}

/**
 * Shares a branded QR card with the invite text, falling back to the text alone when the card cannot be
 * staged or shared. Callers keep their own busy guards; [isCurrent] rejects a late share after their screen or account
 * changed.
 */
internal suspend fun WhiteNoiseAppState.shareAppInvite(
    context: Context,
    invite: WhiteNoiseInvite,
    operationCode: String,
    isCurrent: () -> Boolean,
) {
    val (title, message, qrUrl) = invite
    val pictureResult =
        runCatchingCancellable {
            val staged = QrShareCardRenderer.stage(context, QrShareCardSpec(title, qrUrl))
            if (isCurrent()) {
                launchOutboundShare(context, outboundShareIntent(message, listOf(staged.stream)), title).getOrThrow()
                noteNotificationMoment()
            }
        }
    if (pictureResult.isFailure && isCurrent()) {
        shareAppInviteText(context, invite, operationCode)
    }
}

/** Shares the localized text invite, recording the notification moment once the chooser opens. */
internal fun WhiteNoiseAppState.shareAppInviteText(
    context: Context,
    invite: WhiteNoiseInvite,
    operationCode: String,
) {
    launchInviteShare(context, invite.message, invite.title)
        .onSuccess { noteNotificationMoment() }
        .onFailure { presentOutboundShareFailure(operationCode, it) }
}
