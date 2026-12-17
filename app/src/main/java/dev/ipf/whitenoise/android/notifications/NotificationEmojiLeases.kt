package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import dev.ipf.whitenoise.android.core.deleteDirectorySafely
import java.io.File
import java.nio.file.Files

private const val NOTIFICATION_EMOJI_EXPORT_DIRECTORY = "notification_emoji"
private val historyArtworkName = Regex("[0-9a-f-]{36}\\.png")

/** Transient export ownership, shared by new artwork and posts carrying older image rows. */
internal object NotificationEmojiLeases {
    val lock = Any()
    private val references = mutableMapOf<String, Int>()

    fun contains(name: String): Boolean = synchronized(lock) { name in references }

    fun retain(names: Set<String>): AutoCloseable {
        synchronized(lock) {
            names.forEach { name -> references[name] = (references[name] ?: 0) + 1 }
        }
        var closed = false
        return AutoCloseable {
            synchronized(lock) {
                if (!closed) {
                    closed = true
                    names.forEach { name ->
                        val count = (references[name] ?: 1) - 1
                        if (count == 0) references.remove(name) else references[name] = count
                    }
                }
            }
        }
    }
}

/** Acquire alongside the confirmed history read under the same gate used by export pruning. */
internal fun retainNotificationEmojiHistoryArtwork(
    context: Context,
    messages: List<NotificationCompat.MessagingStyle.Message>,
): AutoCloseable {
    val names =
        messages
            .mapNotNull { message ->
                val uri = message.dataUri
                val segments = uri?.pathSegments.orEmpty()
                val ownedProvider =
                    uri != null && uri.scheme == "content" && uri.authority == "${context.packageName}.fileprovider"
                val ownedPath = segments.size == 2 && segments.first() == NOTIFICATION_EMOJI_EXPORT_DIRECTORY
                if (ownedProvider && ownedPath) {
                    segments.last().takeIf(historyArtworkName::matches)
                } else {
                    null
                }
            }.toSet()
    return NotificationEmojiLeases.retain(names)
}

/**
 * Revokes URI read grants for owned cached emoji artifacts and removes `cacheDir/notification_emoji` without
 * following symbolic links, used when the last account is wiped (#5398).
 */
internal fun clearNotificationEmojiArtwork(context: Context): Boolean =
    synchronized(NotificationEmojiLeases.lock) {
        val directory = File(context.cacheDir, NOTIFICATION_EMOJI_EXPORT_DIRECTORY)
        if (directory.isDirectory && !Files.isSymbolicLink(directory.toPath())) {
            directory.listFiles().orEmpty().forEach { file ->
                if (file.isFile && !Files.isSymbolicLink(file.toPath()) && historyArtworkName.matches(file.name)) {
                    runCatching {
                        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                        context.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                }
            }
        }
        deleteDirectorySafely(directory)
    }
