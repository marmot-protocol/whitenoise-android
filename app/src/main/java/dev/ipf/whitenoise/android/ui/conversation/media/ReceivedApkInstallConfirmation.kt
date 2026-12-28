@file:Suppress("MatchingDeclarationName") // The warning owns its small state holder type.

package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.AttachmentCachePublication
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.requestAttachmentInstallerHandoff
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import kotlinx.coroutines.CompletableDeferred

/** Whether the install warning for one received APK is showing; only the reader's own tap opens it. */
@Stable
internal class ReceivedApkInstallConfirmationState(
    val messageIdHex: String,
    val attachmentIndex: Int,
) {
    var visible by mutableStateOf(false)
}

/** One install warning per file card. */
@Composable
internal fun rememberReceivedApkInstallConfirmation(
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
): ReceivedApkInstallConfirmationState =
    remember(controller, messageIdHex, attachmentIndex) {
        ReceivedApkInstallConfirmationState(messageIdHex, attachmentIndex)
    }

/**
 * Warns before a received APK goes to the system installer. The sender chose the file and its name, and an installed
 * app runs outside White Noise, so the reader confirms they trust the sender before the durable installer handoff
 * starts. Cancel leaves the file in the chat, where Save still works.
 */
@Suppress("FunctionNaming")
@Composable
internal fun ReceivedApkInstallConfirmation(
    state: ReceivedApkInstallConfirmationState,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    reference: MediaAttachmentReferenceFfi,
    senderDisplayName: String,
) {
    if (!state.visible) return
    val couldntOpenMessage = stringResource(R.string.media_couldnt_open)
    ReceivedApkInstallWarningDialog(
        ownerKey = "${state.messageIdHex}#${state.attachmentIndex}",
        fileName = reference.displayName.ifBlank { safeDocumentDisplayName(reference.fileName) },
        senderDisplayName = senderDisplayName,
        onConfirm = {
            state.visible = false
            controller.requestAttachmentInstallerHandoff(
                state.messageIdHex,
                state.attachmentIndex,
                reference.sourceEpoch,
                onPersistenceFailure = { appState.present(couldntOpenMessage, copyable = true) },
            )
        },
        onDismiss = { state.visible = false },
    )
}

/**
 * The attachment opener for screens outside a chat, such as Shared Media and the attachment library: an Android
 * package goes on to the installer only after the reader confirms the same install warning a chat shows. A chat's
 * received APK takes the durable handoff behind [ReceivedApkInstallConfirmation] instead.
 */
@Composable
internal fun rememberInstallWarningAttachmentOpener(senderDisplayName: String? = null): AttachmentOpener {
    val open = rememberAttachmentOpener()
    val sender by rememberUpdatedState(senderDisplayName)
    var pending by remember { mutableStateOf<Pair<String, CompletableDeferred<Boolean>>?>(null) }
    pending?.let { (fileName, answer) ->
        ReceivedApkInstallWarningDialog(
            // Each request gets its own dialog, even when two files share a name.
            ownerKey = "$fileName#${System.identityHashCode(answer)}",
            fileName = fileName,
            senderDisplayName = sender,
            onConfirm = { answer.complete(true) },
            onDismiss = { answer.complete(false) },
        )
    }
    return remember(open) {
        { source, mediaType, fileName, persistence, dispatchGuard ->
            if (!BuildConfig.SELF_UPDATE_ENABLED || !isAndroidPackageOpenCandidate(mediaType, fileName)) {
                open(source, mediaType, fileName, persistence, dispatchGuard)
            } else {
                val answer = CompletableDeferred<Boolean>()
                val removeFenceListener =
                    dispatchGuard?.removalFence?.let { fence ->
                        AttachmentCachePublication.addMessageFenceListener {
                            if (!fence.isCurrent()) answer.complete(false)
                        }
                    }
                // One warning at a time: an unanswered earlier open is declined rather than left waiting.
                pending?.second?.complete(false)
                pending = fileName to answer
                val confirmed =
                    try {
                        if (dispatchGuard?.allowsDispatch() == false) {
                            false
                        } else {
                            answer.await() && dispatchGuard?.allowsDispatch() != false
                        }
                    } finally {
                        removeFenceListener?.invoke()
                        if (pending?.second === answer) pending = null
                    }
                if (confirmed) {
                    open(source, mediaType, fileName, persistence, dispatchGuard)
                } else {
                    // A declined warning leaves the reader where they were, with nothing to report.
                    source.releaseHandoffIfUndispatched()
                    OpenAttachmentResult.DestinationNotVisible
                }
            }
        }
    }
}

/** The install warning itself: who sent the app (when known), its sanitized name, and Continue or Cancel. */
@Suppress("FunctionNaming")
@Composable
internal fun ReceivedApkInstallWarningDialog(
    ownerKey: String,
    fileName: String,
    senderDisplayName: String?,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    ConfirmDialog(
        ownerKey = ownerKey,
        icon = { Icon(painterResource(R.drawable.ic_warning), contentDescription = null) },
        title = stringResource(R.string.media_apk_install_confirm_title),
        message =
            senderDisplayName?.let { stringResource(R.string.media_apk_install_confirm_message, it) }
                ?: stringResource(R.string.media_apk_install_confirm_message_unknown_sender),
        identity = {
            Text(
                safeDocumentDisplayName(fileName),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        confirmLabel = stringResource(R.string.media_apk_install_confirm_action),
        confirmTag = RECEIVED_APK_INSTALL_CONFIRM_TAG,
        cancelTag = RECEIVED_APK_INSTALL_CANCEL_TAG,
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    )
}

internal const val RECEIVED_APK_INSTALL_CONFIRM_TAG = "received-apk.install.confirm"
internal const val RECEIVED_APK_INSTALL_CANCEL_TAG = "received-apk.install.cancel"
