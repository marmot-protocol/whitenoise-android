package dev.ipf.whitenoise.android.ui.conversation.reactions

import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.whitenoise.android.media.MediaReferenceSupport
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.automaticMediaBlockedFor
import dev.ipf.whitenoise.android.state.reactionAttachment
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.CustomEmojiSet
import dev.ipf.whitenoise.android.ui.EmojiArt
import dev.ipf.whitenoise.android.ui.EmojiShortcodes
import dev.ipf.whitenoise.android.ui.LocalCustomEmoji
import dev.ipf.whitenoise.android.ui.ReceivedEmoji
import dev.ipf.whitenoise.android.ui.conversation.EmojiArtKey
import dev.ipf.whitenoise.android.ui.conversation.ReceivedEmojiArtCache
import dev.ipf.whitenoise.android.ui.conversation.media.automaticAttachmentDownloadsPaused
import dev.ipf.whitenoise.android.ui.conversation.media.imageAttachmentBytes
import dev.ipf.whitenoise.android.ui.conversation.messages.reactionArtworkAutoDownloadAllowed
import dev.ipf.whitenoise.android.ui.conversation.receivedEmojiArtCache
import dev.ipf.whitenoise.android.ui.decodeEmojiImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Loads the artwork one custom-emoji reaction carries, or null when it has none that can be shown. */
internal interface ReactionArtworkSource {
    /** Whether artwork may be fetched now. Read during composition, so turning downloads on retries missing art. */
    fun allowNetwork(): Boolean

    /** The artwork of the reaction [reactionMessageIdHex] when it is already decoded, for the first frame, or null. */
    fun decoded(reactionMessageIdHex: String): EmojiArt? = null

    /** The decoded artwork of the reaction [reactionMessageIdHex], fetched only when [allowNetwork], or null. */
    suspend fun load(
        reactionMessageIdHex: String,
        allowNetwork: Boolean,
    ): EmojiArt?
}

/** The open conversation's reaction artwork, null outside a conversation, where pills stay literal text. */
internal val LocalReactionArtworkSource = staticCompositionLocalOf<ReactionArtworkSource?> { null }

/**
 * The artwork for a `:shortcode:` pill, read from the reaction [reactionMessageIdHex] that defined it. Each reaction's
 * own attachment is used, so the same shortcode on another reaction never borrows it, and anything else stays null.
 */
@Composable
internal fun rememberReactionArtwork(
    emoji: String?,
    reactionMessageIdHex: String?,
): EmojiArt? {
    val source = LocalReactionArtworkSource.current
    val allowNetwork = source?.allowNetwork() == true
    val shortcode = emoji?.takeIf { it.length > 2 && it.startsWith(':') && it.endsWith(':') }
    // Keyed by the reaction's identity, so a new reaction in the same pill starts from its own art in the same frame.
    val art =
        remember(source, shortcode, reactionMessageIdHex) {
            mutableStateOf(reactionMessageIdHex?.takeIf { shortcode != null }?.let { source?.decoded(it) })
        }
    LaunchedEffect(art, allowNetwork) {
        if (source != null && shortcode != null && reactionMessageIdHex != null) {
            source.load(reactionMessageIdHex, allowNetwork)?.let { art.value = it }
        }
    }
    return art.value
}

/** The pill's received emoji: its own reaction's artwork under [emoji], or none. */
@Composable
internal fun rememberReactionReceivedEmoji(
    emoji: String?,
    reactionMessageIdHex: String?,
): ReceivedEmoji {
    val art = rememberReactionArtwork(emoji, reactionMessageIdHex)
    return remember(emoji, art) {
        if (emoji != null && art != null) ReceivedEmoji(mapOf(emoji to art), emptySet()) else ReceivedEmoji.None
    }
}

/** Displays a reaction's own artwork before the reader's same-code custom emoji, as in the transcript. */
@Composable
@Suppress("FunctionNaming")
internal fun ReactionDetailsEmoji(
    emoji: String,
    reactionMessageIdHex: String?,
    suffix: String = "",
    style: TextStyle = LocalTextStyle.current,
) {
    val received = rememberReactionReceivedEmoji(emoji, reactionMessageIdHex)
    val library = if (received.art.isEmpty()) LocalCustomEmoji.current else CustomEmojiSet.Empty
    CompositionLocalProvider(LocalCustomEmoji provides library) {
        Text(
            text = EmojiShortcodes.annotate(AnnotatedString(emoji + suffix)),
            inlineContent = EmojiShortcodes.content(received),
            style = style,
        )
    }
}

/**
 * Reaction artwork for [controller]'s chat. MDK resolves the reaction's own encrypted image without starting a
 * download, the bytes are fetched only under the automatic-download policy for someone else's media, and decoded
 * images are reused from [cache] while the conversation stays open.
 */
internal fun conversationReactionArtwork(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    cache: ReceivedEmojiArtCache = ReceivedEmojiArtCache(controller),
): ReactionArtworkSource =
    object : ReactionArtworkSource {
        /** A reaction's attachment never changes, so its id in this chat names its artwork. */
        private fun key(reactionMessageIdHex: String) = EmojiArtKey(controller.mediaTrustDomain, reactionMessageIdHex)

        override fun allowNetwork(): Boolean =
            reactionArtworkAutoDownloadAllowed(
                mediaAutoDownloadAllowed = appState.shouldAutoDownloadMedia(MediaAutoDownloadType.Image),
                automaticDownloadsPaused = controller.automaticAttachmentDownloadsPaused(),
            )

        override fun decoded(reactionMessageIdHex: String): EmojiArt? = cache.picture(key(reactionMessageIdHex))

        override suspend fun load(
            reactionMessageIdHex: String,
            allowNetwork: Boolean,
        ): EmojiArt? {
            val key = key(reactionMessageIdHex)
            return cache.pictureOrLoad(key) {
                loadReactionArtwork(controller, reactionMessageIdHex, key.domain, allowNetwork)
            }
        }
    }

/** Reaction artwork for [controller]'s open chat, sharing the pictures its messages and quotes already decoded. */
@Composable
internal fun rememberConversationReactionArtwork(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
): ReactionArtworkSource {
    val cache = receivedEmojiArtCache(controller)
    return remember(appState, controller, cache) {
        conversationReactionArtwork(appState, controller, cache ?: ReceivedEmojiArtCache(controller))
    }
}

/**
 * Reads and decodes the image reaction [reactionId] carries, fetching it only when [allowNetwork], or null when it
 * has none or it cannot be read. The decoding worker serves only [domain].
 */
private suspend fun loadReactionArtwork(
    controller: ConversationController,
    reactionId: String,
    domain: MediaTrustDomain,
    allowNetwork: Boolean,
): EmojiArt? {
    val entry = controller.reactionAttachment(reactionId)
    val accepted =
        (entry?.attachment as? MediaAttachmentOutcomeFfi.Accepted)
            ?.takeIf { MediaReferenceSupport.isImageMedia(it.reference) }
    if (entry == null || accepted == null) return null
    val effectiveAllowNetwork = allowNetwork && !controller.automaticMediaBlockedFor(entry.sender)
    // As for any reaction on iOS, the earliest reaction's artwork is read the same way whoever sent it.
    val bytes =
        runCatchingCancellable {
            imageAttachmentBytes(
                controller = controller,
                messageIdHex = entry.messageIdHex,
                attachmentIndex = accepted.attachmentIndex.toInt(),
                reference = accepted.reference,
                mine = false,
                priority = AttachmentDownloadPriority.Automatic,
                allowNetwork = effectiveAllowNetwork,
            )
        }.getOrNull()
    return bytes
        ?.let { withContext(Dispatchers.Default) { decodeEmojiImage(it, domain) } }
        ?.let(EmojiArt::Decoded)
}
