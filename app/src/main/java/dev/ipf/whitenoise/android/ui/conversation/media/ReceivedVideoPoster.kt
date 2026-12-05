package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.sandbox.AutomaticAvDomain
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaProbe
import dev.ipf.whitenoise.android.state.ConversationController
import java.io.File

/** Only member-pinned, materialized attachments may share a conversation's automatic A/V worker. */
internal fun receivedVideoTrustDomain(
    controller: ConversationController,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
    sender: String,
): AutomaticAvDomain? =
    if (!mine && reference.sourceEpoch > 0uL && reference.ciphertextSha256.length == SHA256_HEX_LENGTH) {
        AutomaticAvDomain.received(controller.mediaTrustDomain, sender)
    } else {
        null
    }

/** Decode the already selected cached source while the caller holds its file-use lease. */
internal fun probeVideoPoster(
    file: File,
    needsPoster: Boolean,
    domain: AutomaticAvDomain?,
): MediaProbe? = IsolatedMediaDecoder.probe(file, MediaPipeline.THUMBNAIL_MAX_EDGE_PX, needsPoster, domain)

private const val SHA256_HEX_LENGTH = 64
