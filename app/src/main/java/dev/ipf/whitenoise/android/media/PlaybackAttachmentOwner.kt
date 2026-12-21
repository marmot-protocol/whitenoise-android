package dev.ipf.whitenoise.android.media

/** Process-only provenance for a received or confirmed attachment playback copy. */
internal data class PlaybackAttachmentOwner(
    val account: String,
    val groupIdHex: String,
    val messageIdHex: String,
    val sourceMessageIdHex: String,
    val attachmentIndex: Int,
) {
    /** Matches an account reset or one original source slot across display aliases and epochs. */
    fun matches(
        account: String,
        groupIdHex: String?,
        messageIdsHex: Set<String>,
        attachmentIndex: Int?,
    ): Boolean =
        this.account == account &&
            (groupIdHex == null || this.groupIdHex.equals(groupIdHex, true)) &&
            (attachmentIndex == null || this.attachmentIndex == attachmentIndex) &&
            (
                messageIdsHex.isEmpty() ||
                    messageIdsHex.any {
                        it.equals(messageIdHex, true) || it.equals(sourceMessageIdHex, true)
                    }
            )
}
