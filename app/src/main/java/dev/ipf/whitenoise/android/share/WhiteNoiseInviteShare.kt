package dev.ipf.whitenoise.android.share

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.WhiteNoiseUrls
import dev.ipf.whitenoise.android.core.isCanonicalNpub
import dev.ipf.whitenoise.android.media.captureSharedPlaintextWrite
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.runCatchingCancellable

/**
 * Names the sender and carries their npub so an invited friend can message them right after installing. Without a
 * visible name or a complete npub the generic invite stays, since a half-personal invite cannot be acted on.
 */
internal fun inviteMessageText(
    senderName: String?,
    senderNpub: String?,
): AppText.Resource {
    val name = senderName?.trim()?.takeIf(String::isNotEmpty)
    val npub = senderNpub?.trim()?.takeIf(::isCanonicalNpub)
    return if (name != null && npub != null) {
        AppText.Resource(R.string.invite_message_personal, listOf(name, npub))
    } else {
        AppText.Resource(R.string.invite_message)
    }
}

/** Localized share-sheet title and the active account's invite text, resolved in composition. */
internal data class WhiteNoiseInvite(
    val title: String,
    val message: String,
)

/** The active account's invite, shared from every invite entry point. */
@Composable
internal fun activeAccountInvite(appState: WhiteNoiseAppState): WhiteNoiseInvite {
    val accountIdHex = appState.activeAccount?.accountIdHex
    val text =
        inviteMessageText(
            senderName = accountIdHex?.let(appState::networkDisplayNameOrNull),
            senderNpub = accountIdHex?.let(appState::npubForDisplay),
        )
    return WhiteNoiseInvite(
        title = stringResource(R.string.invite_to_white_noise),
        message = stringResource(text.resId, *text.args.toTypedArray()),
    )
}

/**
 * Shares a branded download QR card with the invite text, falling back to the text alone when the card cannot be
 * staged or shared. Callers keep their own busy guards; [isCurrent] rejects a late share after their screen or account
 * changed.
 */
internal suspend fun WhiteNoiseAppState.shareAppInvite(
    context: Context,
    invite: WhiteNoiseInvite,
    operationCode: String,
    isCurrent: () -> Boolean,
) {
    val (title, message) = invite
    val pictureResult =
        runCatchingCancellable {
            val staged = QrShareCardRenderer.stage(context, QrShareCardSpec(title, WhiteNoiseUrls.DOWNLOAD))
            var handedOff = false
            try {
                if (isCurrent()) {
                    val intent = outboundShareIntent(message, listOf(staged.stream))
                    launchOutboundShare(context, intent, title).getOrThrow()
                    handedOff = true
                    noteNotificationMoment()
                }
            } finally {
                if (!handedOff) runCatching { staged.file.delete() }
            }
        }
    if (pictureResult.isFailure && isCurrent()) {
        shareAppInviteText(context, invite, operationCode)
    }
}

/**
 * Stages an account-scoped profile QR card under the shared-plaintext wipe fence and launches the share sheet,
 * deleting the staged file immediately if the screen lost ownership or launch failed.
 */
@Suppress("LongParameterList")
internal suspend fun WhiteNoiseAppState.shareProfileCard(
    context: Context,
    accountRef: String,
    spec: QrShareCardSpec,
    fallbackText: String,
    title: String,
    isCurrent: () -> Boolean,
) {
    val writePermit = captureSharedPlaintextWrite(accountRef)
    val staged = QrShareCardRenderer.stage(context, spec, accountRef = accountRef, writePermit = writePermit)
    var handedOff = false
    try {
        if (isCurrent()) {
            launchOutboundShare(context, outboundShareIntent(fallbackText, listOf(staged.stream)), title).getOrThrow()
            handedOff = true
        }
    } finally {
        if (!handedOff) runCatching { staged.file.delete() }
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
