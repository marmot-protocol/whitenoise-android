package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.whitenoise.android.core.IndexedAttachment
import dev.ipf.whitenoise.android.core.Nip30Emoji
import dev.ipf.whitenoise.android.media.MediaReferenceSupport
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.messageTags
import dev.ipf.whitenoise.android.ui.EmojiArt
import dev.ipf.whitenoise.android.ui.ReceivedEmoji
import dev.ipf.whitenoise.android.ui.conversation.EmojiArtKey
import dev.ipf.whitenoise.android.ui.conversation.EmojiDefinitionKey
import dev.ipf.whitenoise.android.ui.conversation.ReceivedEmojiArtCache
import dev.ipf.whitenoise.android.ui.conversation.media.automaticAttachmentDownloadsPaused
import dev.ipf.whitenoise.android.ui.conversation.media.imageAttachmentBytes
import dev.ipf.whitenoise.android.ui.conversation.media.shouldMaterializeAttachmentAutomatically
import dev.ipf.whitenoise.android.ui.conversation.receivedEmojiArtCache
import dev.ipf.whitenoise.android.ui.decodeEmojiImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val ShortcodeInText = Regex(":[A-Za-z0-9_-]{1,64}:")

/**
 * NIP-30 emoji one message defines. Artwork comes through the attachment download
 * path under the automatic image policy. While its chat stays open, artwork already shown returns in the first frame.
 */
@Composable
internal fun rememberReceivedEmoji(
    item: TimelineMessage,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
): ReceivedEmoji =
    key(
        controller,
        controller.boundAccountRef,
        item.record.messageIdHex,
        item.record.groupIdHex,
        item.record.tags,
        item.record.sourceEpoch,
        item.record.plaintext,
        item.projected?.media,
    ) {
        rememberReceivedEmojiInScope(item, controller, appState)
    }

/** A quote uses only its available target in the native visible window; never the replying row's art. */
@Composable
internal fun rememberReplyReceivedEmoji(
    targetMessageIdHex: String?,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
): ReceivedEmoji {
    if (targetMessageIdHex == null) return ReceivedEmoji.None
    val window = controller.timeline
    val target =
        window.firstOrNull {
            it.record.messageIdHex == targetMessageIdHex &&
                it.record.messageIdHex !in controller.deletedMessageIds &&
                it.projected?.deleted != true
        }
    return target
        ?.takeUnless { controller.isRetainedRowGone(targetMessageIdHex) }
        ?.let { rememberReceivedEmoji(it, controller, appState) } ?: ReceivedEmoji.None
}

/**
 * Keeps all artwork slots excluded while materializing just the first image for each shortcode, starting from what the
 * open chat already decoded.
 */
@Composable
private fun rememberReceivedEmojiInScope(
    item: TimelineMessage,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
): ReceivedEmoji {
    val record = item.record
    val cache = receivedEmojiArtCache(controller)
    val attachments =
        rememberMessageAttachments(record.tags, record.messageIdHex, record.sourceEpoch, item.projected?.media)
    val defined =
        if (attachments.accepted.isEmpty()) {
            emptyMap()
        } else {
            rememberDefinedEmoji(controller, record, attachments, cache)
        }
    return if (defined.isEmpty()) {
        ReceivedEmoji.None
    } else {
        val mine = controller.isMessageMine(record)
        val allowNetwork =
            shouldMaterializeAttachmentAutomatically(
                mine = mine,
                mediaAutoDownloadAllowed = appState.shouldAutoDownloadMedia(MediaAutoDownloadType.Image),
                automaticDownloadsPaused = controller.automaticAttachmentDownloadsPaused(record.sender),
            )
        val domain = controller.mediaTrustDomain
        val shown =
            remember(cache, domain, defined) {
                loadReceivedEmojiArtwork(defined, attachments.accepted) {
                    cache?.picture(emojiArtKey(domain, record.messageIdHex, it))
                }
            }
        val messageArt by produceState(shown, record.messageIdHex, defined, domain, allowNetwork) {
            value =
                loadReceivedEmojiArtwork(defined, attachments.accepted) { attachment ->
                    val (index, reference) = attachment
                    cache.artOrDecode(emojiArtKey(domain, record.messageIdHex, attachment)) {
                        imageAttachmentBytes(
                            controller = controller,
                            messageIdHex = record.messageIdHex,
                            attachmentIndex = index,
                            reference = reference,
                            mine = mine,
                            priority = AttachmentDownloadPriority.Automatic,
                            allowNetwork = allowNetwork,
                        )
                    }
                }
        }
        // Reaction chips stay literal `:code:` text until MDK can resolve a reaction's attachment (mdk#2151).
        remember(defined, messageArt) {
            ReceivedEmoji(art = messageArt, attachmentIndexes = defined.keys)
        }
    }
}

/**
 * Preserves first-image selection in attachment order, independently of tag/map insertion order.
 * Aliases share one read; an unavailable first image stays literal instead of trying duplicate slots. Inlined, so the
 * same choice serves a composing row's already decoded pictures and a suspending load.
 */
internal inline fun loadReceivedEmojiArtwork(
    defined: Map<Int, List<String>>,
    attachments: List<IndexedAttachment>,
    load: (IndexedAttachment) -> EmojiArt?,
): Map<String, EmojiArt> {
    val selected = mutableSetOf<String>()
    val artwork = mutableMapOf<String, EmojiArt>()
    for (attachment in attachments) {
        val codes = defined[attachment.index].orEmpty().filter { selected.add(it) }
        if (codes.isEmpty()) continue
        load(attachment)?.let { art -> codes.forEach { artwork[it] = art } }
    }
    return artwork
}

/** Reads the tags a conversation-window row left off and matches them to [attachments]; empty when unreadable. */
private suspend fun readDefinedEmoji(
    controller: ConversationController,
    record: AppMessageRecordFfi,
    attachments: MessageAttachmentSet,
): Map<Int, List<String>> {
    val tags = controller.messageTags(record.messageIdHex).orEmpty()
    return Nip30Emoji.attachmentShortcodes(tags, attachments.accepted)
}

/** The picture this open chat's cache keeps under [key], else the one decoded from [bytes], also without a cache. */
private suspend fun ReceivedEmojiArtCache?.artOrDecode(
    key: EmojiArtKey,
    bytes: suspend () -> ByteArray?,
): EmojiArt? = if (this == null) emojiArt(key.domain, bytes) else pictureOrLoad(key) { emojiArt(key.domain, bytes) }

/** Names the picture [attachment] of the message [messageIdHex] holds in the chat [domain] stands for. */
private fun emojiArtKey(
    domain: MediaTrustDomain,
    messageIdHex: String,
    attachment: IndexedAttachment,
) = EmojiArtKey(domain, messageIdHex, attachment.index, attachment.value.plaintextSha256)

/**
 * Which attachments the message's own emoji tags claim, with every alias each carries, keyed by index. Tags read for a
 * message once are reused from [cache], so its artwork is recognized in the first frame when it returns.
 */
@Composable
private fun rememberDefinedEmoji(
    controller: ConversationController,
    record: AppMessageRecordFfi,
    attachments: MessageAttachmentSet,
    cache: ReceivedEmojiArtCache?,
): Map<Int, List<String>> {
    // Conversation-window rows omit event tags, so only a message that could define emoji is re-read.
    val hasEmojiTags = remember(record.tags) { Nip30Emoji.hasEmojiTags(record.tags) }
    val mayDefineEmoji =
        remember(record.plaintext, attachments, hasEmojiTags) {
            !hasEmojiTags &&
                attachments.accepted.any { MediaReferenceSupport.isImageMedia(it.value) } &&
                ShortcodeInText.containsMatchIn(record.plaintext)
        }
    return when {
        !hasEmojiTags && !mayDefineEmoji -> emptyMap()
        hasEmojiTags ->
            remember(record.tags, attachments) {
                Nip30Emoji.attachmentShortcodes(record.tags, attachments.accepted)
            }
        else -> {
            val key = EmojiDefinitionKey(controller.mediaTrustDomain, record.messageIdHex, attachments.accepted)
            val known = remember(cache, key) { cache?.definitions(key) }
            produceState(known.orEmpty(), key, record.tags, attachments, mayDefineEmoji) {
                value = known ?: readDefinedEmoji(controller, record, attachments)
                cache?.keepDefinitions(key, value)
            }.value
        }
    }
}

/**
 * Whether a reaction's artwork may be fetched automatically. The reactor sent it, never the viewer's
 * own message, so the message's authorship must not widen the policy. Reaction artwork is gated off
 * until MDK can resolve a kind-7 attachment per message (mdk#2151), so nothing calls this yet.
 */
internal fun reactionArtworkAutoDownloadAllowed(
    mediaAutoDownloadAllowed: Boolean,
    automaticDownloadsPaused: Boolean,
): Boolean =
    shouldMaterializeAttachmentAutomatically(
        mine = false,
        mediaAutoDownloadAllowed = mediaAutoDownloadAllowed,
        automaticDownloadsPaused = automaticDownloadsPaused,
    )

/** Decoded artwork, in a worker serving only [domain], or null when unavailable under policy or undecodable. */
internal suspend fun emojiArt(
    domain: dev.ipf.whitenoise.android.media.MediaTrustDomain,
    bytes: suspend () -> ByteArray?,
): EmojiArt? {
    val data =
        try {
            bytes()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (
            @Suppress("TooGenericExceptionCaught") _: Exception,
        ) {
            null
        }
    return data?.let { withContext(Dispatchers.Default) { decodeEmojiImage(it, domain) } }?.let(EmojiArt::Decoded)
}

/** The message's attachments minus the ones that are inline emoji artwork. */
internal fun MessageAttachmentSet.withoutEmoji(received: ReceivedEmoji): MessageAttachmentSet {
    if (received.attachmentIndexes.isEmpty()) {
        return this
    }
    return MessageAttachmentSet(accepted.filter { it.index !in received.attachmentIndexes }, rejected)
}
