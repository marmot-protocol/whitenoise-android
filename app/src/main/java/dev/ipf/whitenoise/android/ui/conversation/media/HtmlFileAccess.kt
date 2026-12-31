package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.requireInertReading
import dev.ipf.whitenoise.android.media.useClosingOffMain
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.downloadBoundedAttachmentSource

/**
 * Lends an HTML attachment of at most [HTML_READER_MAX_BYTES] to its reader, streamed from its source and closed after
 * [use]. A larger one throws [AttachmentTooLargeToPresentException].
 */
@Suppress("MissingUseCall") // useClosingOffMain closes the source.
internal suspend fun withHtmlReaderBytes(
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
    use: suspend (HtmlReaderBytes) -> Unit,
) {
    val source =
        resolveAttachmentSource(controller, messageIdHex, attachmentIndex, reference, mine) { resolved ->
            val limit = HTML_READER_MAX_BYTES.toLong()
            controller.downloadBoundedAttachmentSource(messageIdHex, attachmentIndex, resolved, limit)
        }
    source.useClosingOffMain { use(readForHtmlReader(it)) }
}

/** The HTML reader's view of [source], which must stay open for as long as the result is used. */
internal fun readForHtmlReader(source: AttachmentPlaintext): HtmlReaderBytes {
    source.requireInertReading()
    return HtmlReaderBytes.of(source)
}
