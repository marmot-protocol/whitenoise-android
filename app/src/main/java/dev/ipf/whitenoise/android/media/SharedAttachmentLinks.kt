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
)

/**
 * The FileProvider links to attachment copies that this process handed to other apps. A share back is matched against
 * the exact link, so nothing about the attachment is guessed from a file name. The records end with the process:
 * after a restart, a copy whose message was deleted meanwhile can no longer come back before its cleanup has run.
 */
internal object SharedAttachmentLinks {
    private val links = ConcurrentHashMap<Uri, HandedOutAttachment>()

    fun record(
        uri: Uri,
        attachment: HandedOutAttachment,
    ) {
        links[uri] = attachment
    }

    fun find(uri: Uri): HandedOutAttachment? = links[uri]

    /** Drops the links to an earlier copy at the path of [file], so a new copy there does not revive them. */
    fun forget(file: File) {
        links.values.removeIf { it.file.path == file.path }
    }

    /** Forgets every link, as a process restart does. */
    @VisibleForTesting
    internal fun clearForTesting() = links.clear()
}
