package dev.ipf.whitenoise.android.ui.conversation

import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidedValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import dev.ipf.whitenoise.android.core.IndexedAttachment
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.ui.EmojiArt

/** Decoded emoji pictures kept for the open chat, by pixel size. */
private const val EMOJI_ART_CACHE_BYTES = 8 * 1024 * 1024

/** Messages whose emoji definitions are kept for the open chat. */
private const val EMOJI_DEFINITION_CACHE_ENTRIES = 256

/** A four-byte pixel, as every decoded emoji picture uses. */
private const val BYTES_PER_PIXEL = 4

/**
 * Names one received emoji picture: the [domain] it may be shown in, the message or reaction that carries it and, for
 * a message, which attachment it is and what that attachment contains. A reaction carries at most one picture.
 */
internal data class EmojiArtKey(
    val domain: MediaTrustDomain,
    val messageIdHex: String,
    val attachmentIndex: Int? = null,
    val plaintextSha256: String? = null,
)

/** Names one message's emoji definitions, which hold only for the exact [attachments] they were matched against. */
internal data class EmojiDefinitionKey(
    val domain: MediaTrustDomain,
    val messageIdHex: String,
    val attachments: List<IndexedAttachment>,
)

/**
 * Emoji pictures already shown in the chat [owner] has open, readable while a returning row composes its first frame.
 *
 * It lives as long as [owner], which a chat, account, runtime or media session change replaces, and it keeps nothing
 * outside a named conversation. Only pictures and definitions that were read are kept, so a missing one is always
 * tried again. The least recently shown are dropped first and then load as they did the first time.
 */
internal class ReceivedEmojiArtCache(
    val owner: ConversationController,
    maxBytes: Int = EMOJI_ART_CACHE_BYTES,
) {
    private val pictures =
        object : LruCache<EmojiArtKey, EmojiArt>(maxBytes) {
            /** Counts the pixels a decoded picture holds. */
            override fun sizeOf(
                key: EmojiArtKey,
                value: EmojiArt,
            ): Int = (value as? EmojiArt.Decoded)?.image?.run { width * height * BYTES_PER_PIXEL } ?: 1
        }
    private val definitions = LruCache<EmojiDefinitionKey, Map<Int, List<String>>>(EMOJI_DEFINITION_CACHE_ENTRIES)

    /** The picture kept under [key], or null. */
    fun picture(key: EmojiArtKey): EmojiArt? = pictures.get(key)

    /** The picture kept under [key], else the one [load] finds, which is kept unless it found none. */
    suspend fun pictureOrLoad(
        key: EmojiArtKey,
        load: suspend () -> EmojiArt?,
    ): EmojiArt? =
        picture(key) ?: load()?.also { art ->
            if (key.domain is MediaTrustDomain.Conversation) pictures.put(key, art)
        }

    /** The shortcodes kept under [key] by attachment index, or null. */
    fun definitions(key: EmojiDefinitionKey): Map<Int, List<String>>? = definitions.get(key)

    /** Keeps the shortcodes [defined] by a message; an empty result may be a failed read, so it is not kept. */
    fun keepDefinitions(
        key: EmojiDefinitionKey,
        defined: Map<Int, List<String>>,
    ) {
        if (defined.isNotEmpty() && key.domain is MediaTrustDomain.Conversation) definitions.put(key, defined)
    }
}

/** The open chat's emoji pictures, null outside a conversation, where every picture is loaded on its own. */
private val LocalReceivedEmojiArtCache = staticCompositionLocalOf<ReceivedEmojiArtCache?> { null }

/** Provides one picture cache for [controller]'s chat to its transcript and composer. */
@Composable
internal fun emojiArtFor(controller: ConversationController): ProvidedValue<*> =
    LocalReceivedEmojiArtCache provides remember(controller) { ReceivedEmojiArtCache(controller) }

/** The cache provided for [controller]'s own chat; one that belongs to another controller is never returned. */
@Composable
internal fun receivedEmojiArtCache(controller: ConversationController): ReceivedEmojiArtCache? =
    LocalReceivedEmojiArtCache.current?.takeIf { it.owner === controller }
