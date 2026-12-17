package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.state.AttachmentTransferState
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.NativeAttachmentProgress
import dev.ipf.whitenoise.android.state.attachmentNativeProgress
import kotlinx.coroutines.flow.emptyFlow

/**
 * Whether a file card needs a live native transfer subscription (#4902). Undelivered own sends have no native
 * target yet, cards waiting on their first-frame local cache probe defer subscription so already-downloaded files
 * never open one, and cards already [AttachmentTransferState.Available] close their feed until a later eviction
 * moves them back out of Available.
 */
internal fun fileCardObservesNativeProgress(
    firstFrameCacheResolved: Boolean,
    hostTransferState: AttachmentTransferState,
    awaitingDelivery: Boolean,
): Boolean = firstFrameCacheResolved && !awaitingDelivery && hostTransferState != AttachmentTransferState.Available

/** Observes native transfer progress for a file card only while [observing] holds. */
@Composable
internal fun rememberFileCardNativeProgress(
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    observing: Boolean,
): NativeAttachmentProgress? {
    val pillKey = "$messageIdHex#$attachmentIndex"
    val observed by remember(controller, pillKey, reference.ciphertextSha256, reference.sourceEpoch, observing) {
        if (observing) controller.attachmentNativeProgress(messageIdHex, attachmentIndex) else emptyFlow()
    }.collectAsStateWithLifecycle(initialValue = null)
    // A collected sample outlives its flow, so drop it as soon as observation stops.
    return observed.takeIf { observing }
}
