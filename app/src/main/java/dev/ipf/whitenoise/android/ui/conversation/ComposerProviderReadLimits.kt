package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.ui.conversation.media.PROVIDER_FIRST_BYTE_TIMEOUT_MULTIPLIER

/**
 * How long a composer pick, or a photo of an accepted early send, waits for its provider to open the file and send the
 * first byte. A cloud provider can download the whole file before it answers, so this is several idle limits, while a
 * stream that stops after it has started keeps [idleMs]. A read that opens the pick more than once shares this wait
 * over all of its opens. Removing the pick frees Send at once and an accepted send no longer holds it, so the longer
 * wait never locks it.
 */
internal fun composerFirstByteTimeoutMs(idleMs: Long): Long = idleMs * PROVIDER_FIRST_BYTE_TIMEOUT_MULTIPLIER

/** The composer's attachment reader, whose draft opens wait the composer's first-byte limit. */
internal fun ConversationMediaDraftState.composerAttachmentReader(domain: (String?) -> MediaTrustDomain) =
    ConversationAttachmentReader(
        appState,
        context,
        domain = domain,
        providerReadTimeoutMs = providerReadTimeoutMs,
        draftFirstByteTimeoutMs = providerFirstByteTimeoutMs,
    )
