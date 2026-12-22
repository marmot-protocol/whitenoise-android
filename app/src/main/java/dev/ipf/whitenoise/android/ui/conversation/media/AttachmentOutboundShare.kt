@file:Suppress("MatchingDeclarationName") // The attachment share entry points and their one-attachment model.

package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.net.Uri
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.SharedMediaOwnership
import dev.ipf.whitenoise.android.share.OutboundShareStream
import dev.ipf.whitenoise.android.share.launchOutboundShare
import dev.ipf.whitenoise.android.share.outboundShareChooser
import dev.ipf.whitenoise.android.share.outboundShareIntent
import dev.ipf.whitenoise.android.state.OwnedAttachmentHandoff
import kotlinx.coroutines.CancellationException

/**
 * Stages one attachment's whole verified file, preferring an MDK handoff lease via [acquireHandoff] and falling
 * back to [plaintext] only when no retained MDK body exists, for Android's share sheet: its original bytes and
 * verified name, never a reader's truncated preview, and none of its message's caption or other attachments.
 * [isCurrent] is checked again once staged, so a reader closed or switched meanwhile opens no share sheet and
 * releases its undispatched lease or staged plaintext.
 */
@Suppress("LongParameterList")
internal suspend fun shareAttachmentExternally(
    context: Context,
    accountRef: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    chooserTitle: String,
    isCurrent: suspend () -> Boolean,
    messageIdHex: String? = null,
    acquireHandoff: (suspend () -> OwnedAttachmentHandoff?)? = null,
    ownership: SharedMediaOwnership? = null,
    plaintext: suspend () -> AttachmentPlaintext,
) = shareStagedAttachments(
    context = context,
    accountRef = accountRef,
    sources = listOf(MessageShareAttachmentSource.Confirmed(attachmentIndex, reference, messageIdHex, ownership)),
    chooserTitle = chooserTitle,
    beforeLaunch = { if (!isCurrent()) throw CancellationException("shared attachment owner changed") },
    acquireHandoff = acquireHandoff?.let { acquire -> { acquire() } },
) { plaintext() }

/** One verified attachment of a multi-attachment share, acquiring a handoff lease or fallback [plaintext] on demand. */
internal class OutboundShareAttachment(
    val reference: MediaAttachmentReferenceFfi,
    val messageIdHex: String? = null,
    val attachmentIndex: Int = 0,
    val acquireHandoff: (suspend () -> OwnedAttachmentHandoff?)? = null,
    val ownership: SharedMediaOwnership? = null,
    val plaintext: suspend () -> AttachmentPlaintext,
)

/**
 * Stages every attachment's whole verified file as one bounded set and opens one share sheet for them, with no
 * caption. [beforeLaunch] runs once the set is staged and throws to cancel it, so no share sheet opens and every
 * undispatched lease or staged file is cleaned up.
 */
internal suspend fun shareAttachmentsExternally(
    context: Context,
    accountRef: String,
    attachments: List<OutboundShareAttachment>,
    chooserTitle: String,
    beforeLaunch: suspend () -> Unit,
) = shareStagedAttachments(
    context = context,
    accountRef = accountRef,
    // The list position selects its reader; durable ownership and handoff closures retain the original MDK slot.
    sources =
        attachments.mapIndexed { position, attachment ->
            MessageShareAttachmentSource.Confirmed(
                position,
                attachment.reference,
                attachment.messageIdHex,
                attachment.ownership,
                attachment.attachmentIndex,
            )
        },
    chooserTitle = chooserTitle,
    beforeLaunch = beforeLaunch,
    acquireHandoff = { source -> attachments[source.attachmentIndex].acquireHandoff?.invoke() },
) { source -> attachments[source.attachmentIndex].plaintext() }

/** Resolves a share target before staging any plaintext, then stages [sources] and launches after [beforeLaunch]. */
@Suppress("LongParameterList")
private suspend fun shareStagedAttachments(
    context: Context,
    accountRef: String,
    sources: List<MessageShareAttachmentSource>,
    chooserTitle: String,
    beforeLaunch: suspend () -> Unit,
    acquireHandoff: (suspend (MessageShareAttachmentSource) -> OwnedAttachmentHandoff?)? = null,
    resolveSource: suspend (MessageShareAttachmentSource) -> AttachmentPlaintext,
) {
    // Resolve handler availability before decrypting or retaining any new plaintext, as the message Share does.
    val probe =
        outboundShareIntent(
            null,
            sources.map { source ->
                OutboundShareStream(
                    uri = Uri.parse("content://${context.packageName}.fileprovider/outbound-share-probe"),
                    mediaType = source.mediaType,
                )
            },
        )
    outboundShareChooser(context, probe, chooserTitle)
    val staged = stageMessageShareStreams(context, accountRef, sources, acquireHandoff, resolveSource)
    launchStagedMessageShare(staged, context, beforeLaunch) { streams ->
        launchOutboundShare(context, outboundShareIntent(null, streams), chooserTitle)
    }
}
