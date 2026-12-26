package dev.ipf.whitenoise.android.ui

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodePolicy
import dev.ipf.whitenoise.android.media.sandbox.MediaTrustScope
import java.io.File
import java.io.IOException

/**
 * The domain of the device's own custom-emoji files: [dev.ipf.whitenoise.android.media.MediaTrustDomain.Local]
 * of the active account. The store is device-wide, so every account's user already holds these files.
 */
internal fun customEmojiDomain(context: android.content.Context): dev.ipf.whitenoise.android.media.MediaTrustDomain {
    val app = context.applicationContext as? dev.ipf.whitenoise.android.WhiteNoiseApplication
    return dev.ipf.whitenoise.android.media.MediaTrustDomain
        .local(app?.initializedAppState()?.activeAccountRef)
}

/** What a header inspection says about a saved emoji file. */
internal enum class EmojiFileCheck {
    /** An image within the source bounds. */
    VALID,

    /**
     * The decoder gave no answer. It was busy or had to restart, or the file is not an image, so the first draw
     * decides.
     */
    UNANSWERED,

    /** Unreadable, empty, or outside the byte or source bounds. */
    REJECTED,
}

/** Checks an emoji file's image header and source bounds in [domain] without allocating a decoded bitmap. */
internal fun checkEmojiFile(
    file: File,
    domain: MediaTrustDomain,
): EmojiFileCheck {
    val bytes = runCatching { file.readBytes() }.getOrNull()
    if (bytes == null || bytes.isEmpty() || bytes.size > CustomEmojiStore.MAX_BYTES) return EmojiFileCheck.REJECTED
    val info =
        MediaTrustScope.within(domain) { IsolatedMediaDecoder.inspect(bytes) } ?: return EmojiFileCheck.UNANSWERED
    val allowed = MediaDecodePolicy.sourceAllowed(info.width, info.height)
    return if (allowed) EmojiFileCheck.VALID else EmojiFileCheck.REJECTED
}

/** The installed emoji file, and whether every superseded file for the same code was deleted. */
internal data class EmojiWriteOutcome(
    val file: File,
    val cleanupComplete: Boolean,
)

/** Atomically writes [bytes] to `<code>.<extension>` in [directory] and deletes superseded files for [code]. */
internal fun writeEmojiFile(
    directory: File,
    code: String,
    extension: String,
    bytes: ByteArray,
): EmojiWriteOutcome {
    if (!directory.isDirectory && !directory.mkdirs()) {
        throw IOException("cannot create $directory")
    }
    val staged = File(directory, ".$code.tmp")
    staged.writeBytes(bytes)

    // Install first so a failed rename keeps the previous emoji.
    val target = File(directory, "$code.$extension")
    val previous = emojiFilesFor(directory, code).filter { it != target }
    if (!staged.renameTo(target)) {
        staged.delete()
        throw IOException("cannot store $code")
    }
    var cleanupComplete = true
    for (file in previous) {
        if (!file.delete() && file.exists()) cleanupComplete = false
    }
    return EmojiWriteOutcome(target, cleanupComplete)
}

/** Lists every file in [directory] whose filename stem matches [code]. */
internal fun emojiFilesFor(
    directory: File,
    code: String,
): List<File> {
    val files = directory.listFiles().orEmpty()
    return files.filter { it.isFile && it.nameWithoutExtension == code }
}

/** File extension for a decodable image, from its content rather than its name, inspected in [domain]. */
internal fun imageExtension(
    bytes: ByteArray,
    domain: MediaTrustDomain,
): String? {
    val info = MediaTrustScope.within(domain) { IsolatedMediaDecoder.inspect(bytes) } ?: return null
    if (!MediaDecodePolicy.sourceAllowed(info.width, info.height)) return null
    return when (info.mime) {
        "image/png" -> "png"
        "image/gif" -> "gif"
        "image/webp" -> "webp"
        "image/jpeg" -> "jpg"
        // Other decodable formats cannot be sent as emoji, so they are refused instead of kept as literal-only.
        else -> null
    }
}

/** The process-wide store, loaded on first use. While shown, it gives failed emoji their timed retry. */
@Composable
internal fun rememberCustomEmojiStore(context: Context = LocalContext.current): CustomEmojiStore {
    val application = context.applicationContext as WhiteNoiseApplication
    val store = remember(application) { application.customEmojiStore }
    LaunchedEffect(store) {
        store.load()
        store.retryFailedDecodes()
    }
    return store
}
