@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui

import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import dev.ipf.marmotkit.InstalledCustomEmojiFfi
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.installedEmojiByCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

private const val INSTALLED_EMOJI_RETRY_MILLIS = 250L

/** Transient picker metadata. The image bytes are read from MDK only for visible cells. */
internal class InstalledEmojiPicker(
    val entries: Map<String, InstalledCustomEmojiFfi>,
    private val read: suspend (InstalledCustomEmojiFfi) -> EmojiArt?,
) {
    private val decodes = Semaphore(2)
    private val artworkCache = LruCache<String, EmojiArt>(INSTALLED_EMOJI_ARTWORK_CACHE_LIMIT)

    /** Returns an already-decoded thumbnail for [entry] synchronously, or null on a cold or unkeyed cell. */
    fun cachedArtwork(entry: InstalledCustomEmojiFfi): EmojiArt? = cacheKey(entry)?.let(artworkCache::get)

    /** Decodes a bounded thumbnail without persisting the set's artwork on Android. */
    @Suppress("TooGenericExceptionCaught") // A failed decode leaves the shortcode visible.
    suspend fun artwork(entry: InstalledCustomEmojiFfi): EmojiArt? {
        val key = cacheKey(entry)
        if (key != null) {
            artworkCache.get(key)?.let { return it }
        }
        return decodes.withPermit {
            if (key != null) {
                artworkCache.get(key)?.let { return@withPermit it }
            }
            try {
                read(entry)?.also { art ->
                    if (key != null) artworkCache.put(key, art)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
    }

    /** Emoji with the same image share one entry. An emoji without a checksum is not cached. */
    private fun cacheKey(entry: InstalledCustomEmojiFfi): String? = entry.sha256.takeIf { it.isNotEmpty() }

    private companion object {
        const val INSTALLED_EMOJI_ARTWORK_CACHE_LIMIT = 64
    }
}

/**
 * Reads the active account's installed emoji. Changing owner immediately drops the old projection. A failed read gets
 * one retry, so a composer that stays open does not go without the account's sets.
 *
 * Installed emoji come from published sets, so their bytes are already public and they decode in the account's
 * [MediaTrustDomain.PublicProfiles] worker, as stickers do.
 */
@Composable
internal fun rememberInstalledEmojiPicker(appState: WhiteNoiseAppState?): InstalledEmojiPicker? {
    val account = appState?.activeAccountRef ?: return null
    val generation = appState.runtimeGeneration
    val revision = appState.emojiSetLibrary.revision
    return key(appState, account, generation, revision) {
        val domain = MediaTrustDomain.publicProfiles(account)
        val cached = appState.emojiSetLibrary.cachedPicker(account, generation, revision)
        val picker by produceState<InstalledEmojiPicker?>(cached) {
            if (value != null) return@produceState
            val loadEpoch = appState.emojiSetLibrary.cacheEpoch()
            val entries =
                readInstalledEmoji(appState, account) ?: run {
                    delay(INSTALLED_EMOJI_RETRY_MILLIS)
                    readInstalledEmoji(appState, account)
                }
            if (entries != null && appState.activeAccountRef == account && appState.runtimeGeneration == generation) {
                val loaded =
                    InstalledEmojiPicker(entries) { entry ->
                        val bytes =
                            appState.marmotIo {
                                readInstalledCustomEmoji(account, entry.setCoordinate, entry.shortcode)
                                    .takeIf { it.emoji.sha256 == entry.sha256 }
                                    ?.bytes
                            }
                        val art =
                            withContext(Dispatchers.IO) {
                                bytes?.let { decodeEmojiImage(it, domain)?.let(EmojiArt::Decoded) }
                            }
                        art.takeIf {
                            appState.activeAccountRef == account && appState.runtimeGeneration == generation
                        }
                    }
                appState.emojiSetLibrary.putPicker(account, generation, revision, loadEpoch, loaded)
                value = loaded
            }
        }
        picker
    }
}

/** Reads [account]'s installed emoji by shortcode, or null when the read fails. */
@Suppress("TooGenericExceptionCaught") // An unavailable native projection cannot replace device-local emoji.
private suspend fun readInstalledEmoji(
    appState: WhiteNoiseAppState,
    account: String,
): Map<String, InstalledCustomEmojiFfi>? =
    try {
        appState.marmotIo { installedEmojiByCode(installedCustomEmoji(account)) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

/** Keeps installed set thumbnails scoped to the composer picker and shortcode strip. */
@Composable
internal fun ComposerEmojiLibrary(
    installed: InstalledEmojiPicker?,
    conversation: ConversationEmojiPicker? = null,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(
        LocalCustomEmoji provides rememberComposerEmojiLibrary(installed, conversation),
        content = content,
    )
}

/** The device emoji plus the composer's installed and chat sets, as [ComposerEmojiLibrary] provides them. */
@Composable
internal fun rememberComposerEmojiLibrary(
    installed: InstalledEmojiPicker?,
    conversation: ConversationEmojiPicker?,
): CustomEmojiSet {
    val local = LocalCustomEmoji.current
    return remember(local, installed, conversation) {
        CustomEmojiSet(
            local.entries,
            installed ?: local.installed,
            conversation ?: local.conversation,
            local.undrawable,
        )
    }
}

/**
 * Artwork the composer sends for [emoji]: installed or conversation sets when they own the code,
 * otherwise bundled or device-local files. Null for Unicode and for codes whose artwork has not loaded.
 */
@Composable
internal fun composerEmojiArtwork(
    emoji: String,
    library: CustomEmojiSet = LocalCustomEmoji.current,
): EmojiArt? =
    if (library.usesInstalledArtwork(emoji) || library.usesConversationArtwork(emoji)) {
        libraryEmojiArtwork(emoji, library)
    } else {
        EmojiShortcodes.art(emoji, library, emptyMap())
    }

/** Resolves one visible shortcode without retaining stale pixels when its set or account changes. */
@Composable
internal fun libraryEmojiArtwork(
    shortcode: String,
    library: CustomEmojiSet = LocalCustomEmoji.current,
): EmojiArt? {
    val conversation = library.conversation
    if (library.usesConversationArtwork(shortcode) && conversation != null) {
        return key(conversation, shortcode) {
            val art by produceState<EmojiArt?>(null) { value = conversation.artwork(shortcode) }
            art
        }
    }
    val picker = library.installed
    val entry = picker?.entries?.get(shortcode)
    return if (picker == null || entry == null) {
        null
    } else {
        key(picker, entry) {
            val cached = picker.cachedArtwork(entry)
            val art by produceState(initialValue = cached) {
                if (value == null) value = picker.artwork(entry)
            }
            art
        }
    }
}
