@file:Suppress("MatchingDeclarationName") // The picker composable and its small presentation state share one file.

package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import dev.ipf.whitenoise.android.ui.common.LocalControlHandoffEndpointCurrent
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import dev.ipf.whitenoise.android.ui.conversation.media.GiphySearchSheet

/** Route-presentation state governing when [GiphySearchSheet] may open or stay mounted. */
internal data class GiphyPickerPresentation(
    val transcriptRoutedAway: Boolean = false,
    val freezeRoutePresentation: Boolean = false,
)

/**
 * Whether the composer may show the GIPHY launcher in the attachment menu or toolbar. Uses [composerGate] rather
 * than `canSendMessages` or route-transition freeze so Search GIFs renders on frame 1 alongside sibling actions
 * instead of popping in after roster verification, block-mirror hydration, or route settle (#5860).
 */
internal fun giphyPickerLauncherAvailable(
    apiKeyConfigured: Boolean,
    composerGate: ComposerGate,
    ownsForegroundPresentation: Boolean,
    editing: Boolean,
    windowAllowsSend: Boolean,
): Boolean =
    apiKeyConfigured &&
        composerGate == ComposerGate.COMPOSER &&
        ownsForegroundPresentation &&
        !editing &&
        windowAllowsSend

/** Owns the transient picker and returns its launcher whenever this conversation's composer can offer GIF search. */
@Composable
internal fun rememberConversationGiphyPicker(
    controller: ConversationController,
    attachmentOrigin: String,
    composerGate: ComposerGate,
    presentation: GiphyPickerPresentation,
    onAccepted: () -> Unit,
    apiKey: String = BuildConfig.WHITENOISE_GIPHY_API_KEY,
): (() -> Unit)? {
    var open by remember(attachmentOrigin) { mutableStateOf(false) }
    var nextSendToken by remember(attachmentOrigin) { mutableIntStateOf(0) }
    var activeSendToken by remember(attachmentOrigin) { mutableIntStateOf(0) }
    val routeTarget = LocalControlHandoffEndpointCurrent.current
    val launcherAvailable =
        giphyPickerLauncherAvailable(
            apiKeyConfigured = apiKey.isNotBlank(),
            composerGate = composerGate,
            ownsForegroundPresentation = controller.ownsRetainedForegroundPresentation,
            editing = controller.editingMessageId != null,
            windowAllowsSend = controller.window.allowsSend,
        )
    val sheetAvailable =
        launcherAvailable && routeTarget && !presentation.transcriptRoutedAway && !presentation.freezeRoutePresentation
    LaunchedEffect(launcherAvailable, routeTarget, presentation) {
        if (!sheetAvailable) {
            open = false
            activeSendToken = 0
        }
    }
    if (open && sheetAvailable) {
        GiphySearchSheet(
            apiKey = apiKey,
            onDismiss = {
                open = false
                activeSendToken = 0
            },
            onSend = { wireText ->
                if (open && activeSendToken == 0) {
                    val token = ++nextSendToken
                    activeSendToken = token
                    sendPickedGiphy(
                        controller = controller,
                        wireText = wireText,
                        onAccepted = {
                            if (activeSendToken == token) {
                                activeSendToken = 0
                                open = false
                            }
                            onAccepted()
                        },
                        onSettled = { if (activeSendToken == token) activeSendToken = 0 },
                    )
                }
            },
        )
    }
    return if (launcherAvailable) {
        { if (routeTarget && !presentation.transcriptRoutedAway) open = true }
    } else {
        null
    }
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
 * Sends the picked GIPHY envelope in [controller] on the app mutation scope after re-checking ownership, edit, and
 * window-send state, approving its URL for this chat only when [ConversationController.send] accepts the message.
 */
internal fun sendPickedGiphy(
    controller: ConversationController,
    wireText: String,
    onAccepted: () -> Unit,
    onSettled: () -> Unit = {},
) {
    controller.appState.launchMutation {
        try {
            if (!controller.ownsRetainedForegroundPresentation ||
                controller.editingMessageId != null ||
                !controller.window.allowsSend
            ) {
                return@launchMutation
            }
            controller.send(
                wireText,
                onAccepted = {
                    RemoteGiphyMedia.parse(wireText)?.let {
                        approveSessionGiphyIfOwned(controller, it.url)
                    }
                    onAccepted()
                },
                consumeReply = false,
                allowEdit = false,
            )
        } finally {
            onSettled()
        }
    }
}
