package dev.ipf.whitenoise.android.media

import android.net.Uri
import androidx.annotation.VisibleForTesting
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** One attachment another app received, with the name and type it was handed out with. */
internal class HandedOutAttachment(
    val file: File,
    val name: String,
    val mime: String,
    val size: Long = file.length(),
)

/**
 * The FileProvider links to attachment copies that this process handed to other apps. A share back is matched against
 * the exact link, so nothing about the attachment is guessed from a file name. The records end with the process:
 * after a restart, a copy whose message was deleted meanwhile can no longer come back before its cleanup has run.
 */
internal object SharedAttachmentLinks {
    private val links = ConcurrentHashMap<Uri, HandedOutAttachment>()

    @Volatile private var closed = false

    /** Records [uri], and drops the links whose copy was evicted, so the records stay as few as the cached copies. */
    fun record(
        uri: Uri,
        attachment: HandedOutAttachment,
    ) {
        links.values.removeIf { !it.file.exists() }
        links[uri] = attachment
    }

    fun find(uri: Uri): HandedOutAttachment? = if (closed) null else links[uri]

    /** Drops the links to an earlier copy at the path of [file], so a new copy there does not revive them. */
    fun forget(file: File) {
        links.values.removeIf { it.file.path == file.path }
    }

    /**
     * Refuses every link until the process restarts, also one an open still in flight records later. A removal that
     * cannot read which copies it owns uses this.
     */
    fun closeUntilRestart() {
        closed = true
        links.clear()
    }

    /** Starts over without any link, as a process restart does. */
    @VisibleForTesting
    fun restartForTesting() {
        links.clear()
        closed = false
    }
}
