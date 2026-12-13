package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.core.RemoteGiphyMedia
import dev.ipf.whitenoise.android.media.RemoteGiphyAutoLoadSession
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.shouldAutoDownloadRemoteGiphy
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import dev.ipf.whitenoise.android.ui.conversation.media.GiphySearchSheet

/** Owns the transient picker and returns its launcher only while this conversation can send GIFs. */
@Composable
internal fun rememberConversationGiphyPicker(
    controller: ConversationController,
    attachmentOrigin: String,
    composerGate: ComposerGate,
    presentationAvailable: Boolean,
    onAccepted: () -> Unit,
): (() -> Unit)? {
    var open by remember(attachmentOrigin) { mutableStateOf(false) }
    val available =
        composerGate == ComposerGate.COMPOSER &&
            controller.ownsRetainedForegroundPresentation &&
            controller.canSendMessages &&
            controller.editingMessageId == null &&
            presentationAvailable
    LaunchedEffect(available) {
        if (!available) open = false
    }
    if (open && available) {
        GiphySearchSheet(
            apiKey = BuildConfig.WHITENOISE_GIPHY_API_KEY,
            onDismiss = { open = false },
            onSend = { wireText ->
                if (open) {
                    open = false
                    sendPickedGiphy(controller, wireText, onAccepted)
                }
            },
        )
    }
    return if (BuildConfig.WHITENOISE_GIPHY_API_KEY.isNotBlank() && available) ({ open = true }) else null
}

/** Observes per-account remote GIPHY consent and session approvals so retained rows react to changes. */
@Composable
@Suppress("UNUSED_VARIABLE") // The reads below exist only to subscribe to the flows.
internal fun rememberRemoteGiphyAutoLoadAllowed(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    mediaUrl: String,
): Boolean {
    // Reading both flow values subscribes this row to consent and session-approval changes; the rule reads live state.
    val consentChoices =
        appState.remoteGiphyAutoLoadPreferences.state
            .collectAsStateWithLifecycle()
            .value
    val sessionRevision = RemoteGiphyAutoLoadSession.revision.collectAsStateWithLifecycle().value
    return remoteGiphyAutomaticAllowed(controller, mediaUrl)
}

/**
 * Privacy rule for unrequested GIPHY loads: the account's remote auto-load consent, or a URL approved in this
 * chat this session that the image auto-download policy also allows. [mediaUrl] null means no session approval.
 */
internal fun remoteGiphyAutomaticAllowed(
    controller: ConversationController,
    mediaUrl: String?,
): Boolean {
    val sessionApproved =
        mediaUrl != null &&
            RemoteGiphyAutoLoadSession.isApproved(controller.boundAccountRef, controller.group.groupIdHex, mediaUrl)
    return controller.appState.shouldAutoDownloadRemoteGiphy(controller.boundAccountRef) ||
        (sessionApproved && controller.appState.shouldAutoDownloadMedia(MediaAutoDownloadType.Image))
}

/** Records session reuse for [url] only while [controller] still owns foreground presentation. */
internal fun approveSessionGiphyIfOwned(
    controller: ConversationController,
    url: String,
) {
    if (controller.ownsRetainedForegroundPresentation) {
        RemoteGiphyAutoLoadSession.approve(controller.boundAccountRef, controller.group.groupIdHex, url)
    }
}

/**
 * Sends the picked GIPHY envelope in [controller] on the app mutation scope after re-checking ownership and send
 * state, approving its URL for this chat first.
 */
private fun sendPickedGiphy(
    controller: ConversationController,
    wireText: String,
    onAccepted: () -> Unit,
) {
    controller.appState.launchMutation {
        if (controller.ownsRetainedForegroundPresentation &&
            controller.canSendMessages &&
            controller.editingMessageId == null
        ) {
            RemoteGiphyMedia.parse(wireText)?.let {
                RemoteGiphyAutoLoadSession.approve(
                    controller.boundAccountRef,
                    controller.group.groupIdHex,
                    it.url,
                )
            }
            controller.send(wireText, onAccepted = onAccepted, consumeReply = false)
        }
    }
}
