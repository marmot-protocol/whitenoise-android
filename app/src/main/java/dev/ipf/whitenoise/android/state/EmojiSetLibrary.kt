package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.InstalledCustomEmojiFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.core.Nip30Emoji
import dev.ipf.whitenoise.android.ui.EmojiShortcodes
import dev.ipf.whitenoise.android.ui.InstalledEmojiPicker

/** Invalidates transient picker metadata after an MDK install or removal. MDK owns the library. */
internal class EmojiSetLibrary {
    private data class PickerCacheKey(
        val account: String,
        val generation: Int,
        val revision: Int,
    )

    var revision by mutableIntStateOf(0)
        private set

    @Volatile
    private var cachedPickerKey: PickerCacheKey? = null

    @Volatile
    private var cachedPickerValue: InstalledEmojiPicker? = null

    fun invalidate() {
        cachedPickerKey = null
        cachedPickerValue = null
        revision++
    }

    /** Returns the cached installed-emoji picker for the exact active owner and revision, or null. */
    fun cachedPicker(
        account: String,
        generation: Int,
        revision: Int,
    ): InstalledEmojiPicker? =
        cachedPickerValue?.takeIf {
            cachedPickerKey == PickerCacheKey(account, generation, revision)
        }

    /** Retains one picker for the latest owner and revision, dropping any prior account's metadata and pixels. */
    fun putPicker(
        account: String,
        generation: Int,
        revision: Int,
        picker: InstalledEmojiPicker,
    ) {
        if (this.revision != revision) return
        cachedPickerValue = picker
        cachedPickerKey = PickerCacheKey(account, generation, revision)
    }

    private val discovered = mutableSetOf<Pair<String, Int>>()

    /** Whether [account] completed a relay sync on runtime [generation], so opening the browser can skip it. */
    fun hasDiscovered(
        account: String,
        generation: Int,
    ): Boolean = (account to generation) in discovered

    /** Records a sync every relay answered. An incomplete or failed one is retried on the next open. */
    fun markDiscovered(
        account: String,
        generation: Int,
    ) {
        discovered += account to generation
    }
}

/** The first installed set wins a shortcode collision. Bundled and device-local emoji keep precedence. */
internal fun installedEmojiByCode(entries: List<InstalledCustomEmojiFfi>): Map<String, InstalledCustomEmojiFfi> =
    buildMap {
        entries.forEach { entry ->
            val code = ":${entry.shortcode}:"
            if (Nip30Emoji.isSendable(code) && code !in EmojiShortcodes.builtins) putIfAbsent(code, entry)
        }
    }

/** Reads the installed bytes and checks that the selected set did not change during resolution. */
internal suspend fun MarmotInterface.readInstalledEmojiArtwork(
    account: String,
    code: String,
    entry: InstalledCustomEmojiFfi,
): LocalEmojiArtwork {
    val asset = readInstalledCustomEmoji(account, entry.setCoordinate, entry.shortcode)
    check(asset.emoji.sha256 == entry.sha256) { "installed emoji changed during send" }
    val extension =
        EMOJI_MEDIA_TYPES.entries.firstOrNull { it.value == entry.mime }?.key
            ?: if (entry.mime == "image/apng") "png" else error("unsupported installed emoji media type")
    return LocalEmojiArtwork(code, "${entry.shortcode}.$extension", entry.mime, asset.bytes)
}
