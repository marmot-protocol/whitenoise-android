package dev.ipf.whitenoise.android.media

import dev.ipf.whitenoise.android.audio.VoicePlaybackController
import dev.ipf.whitenoise.android.audio.retireAttachmentPlayback
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * Removes account-owned attachment playback after the caller fences account producers. Holds never
 * postpone unlink or journal acknowledgement; a failed unlink retains provenance for the next attempt.
 */
internal suspend fun purgeAttachmentPlayback(
    account: String,
    groupIdHex: String? = null,
    messageIdsHex: Set<String> = emptySet(),
    attachmentIndex: Int? = null,
): Set<File> {
    val files = stopAttachmentBodyProducers(account, groupIdHex, messageIdsHex, attachmentIndex)
    withContext(Dispatchers.IO) { files.forEach(::unlinkRemovedPlaybackFile) }
    return files
}

/** Retires tracked inputs and stops active decoders before other derivative caches are enumerated. */
internal suspend fun stopAttachmentBodyProducers(
    account: String,
    groupIdHex: String? = null,
    messageIdsHex: Set<String> = emptySet(),
    attachmentIndex: Int? = null,
): Set<File> {
    val files = EphemeralPlaybackStore.retireAttachments(account, groupIdHex, messageIdsHex, attachmentIndex)
    val paths = files.mapTo(HashSet()) { it.absolutePath }
    withContext(Dispatchers.Main.immediate) {
        EphemeralPlaybackStore.stopRemovedPlayback(files)
        VoicePlaybackController.retireAttachmentPlayback(paths, account, messageIdsHex, attachmentIndex)
    }
    return files
}

/** Checks filesystem removal even with an active lease; failed deletion remains discoverable for retry. */
internal fun unlinkRemovedPlaybackFile(file: File) {
    if (!file.delete() && file.exists()) throw IOException("Unable to remove attachment playback")
    EphemeralPlaybackStore.onFileDeleted(file)
}

/** Gates final playback-file publication while leaving source reads and temp writes outside the fence. */
internal fun publishAttachmentBodyIfCurrent(
    token: AttachmentBodyFence.Token?,
    account: String? = null,
    publish: () -> Unit,
): Boolean =
    when {
        account != null -> AttachmentBodyFence.publishFor(token, account, publish)
        token != null -> AttachmentBodyFence.publish(token, publish)
        else -> {
            publish()
            true
        }
    }
