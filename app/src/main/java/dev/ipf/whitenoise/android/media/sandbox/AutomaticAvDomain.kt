package dev.ipf.whitenoise.android.media.sandbox

import dev.ipf.whitenoise.android.media.MediaTrustDomain

/** Restricts a batch to inputs fixed by one principal that can already access every byte in that batch. */
@ConsistentCopyVisibility
internal data class AutomaticAvDomain private constructor(
    private val scope: MediaTrustDomain,
    private val principal: String,
) {
    override fun toString(): String = "AutomaticAvDomain"

    companion object {
        /** Bind to the signed sender so a membership change cannot mix different authors' bytes. */
        fun received(
            scope: MediaTrustDomain,
            sender: String,
        ): AutomaticAvDomain? {
            val isHex = sender.all { it in '0'..'9' || it in 'a'..'f' }
            return if (scope is MediaTrustDomain.Conversation && sender.length == PUBKEY_HEX_LENGTH && isHex) {
                AutomaticAvDomain(scope, sender)
            } else {
                null
            }
        }

        /** Restrict local voice notes to the authenticated account's own recordings in one conversation. */
        fun voiceReview(
            account: String?,
            conversation: String,
        ): AutomaticAvDomain? {
            val scope = MediaTrustDomain.conversation(account, conversation)
            return (scope as? MediaTrustDomain.Conversation)?.let { AutomaticAvDomain(it, VOICE_REVIEW) }
        }

        private const val PUBKEY_HEX_LENGTH = 64
        private const val VOICE_REVIEW = "private-voice-review"
    }
}
