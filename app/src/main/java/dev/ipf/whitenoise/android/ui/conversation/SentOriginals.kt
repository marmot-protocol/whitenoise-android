package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.net.Uri
import dev.ipf.whitenoise.android.media.AttachmentPlaintextCache
import dev.ipf.whitenoise.android.media.OutgoingMediaDirs
import dev.ipf.whitenoise.android.state.CollectionItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.fileProviderUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Hands camera files over to an accepted send that could not copy them in time and so still reads the originals. The
 * composer drops its hold without deleting, and the send's journal releases each file when it is done with it.
 */
internal fun ConversationMediaDraftState.leaveOriginalsToSend(
    appState: WhiteNoiseAppState,
    sent: List<PendingMediaSlot>,
) {
    val read = appState.collectionItems().mapTo(HashSet()) { it.uri }
    sent.filter { it.uri.toString() in read }.forEach { pendingCameraFiles?.releasePersisted(it.uri) }
}

/**
 * Deletes the camera and pasted originals of [sent] picks once the accepted send no longer needs them: a collection
 * replaced them with its own copies, or a direct send carries its own bytes. One that a send in memory or in the
 * journal still names, or that a [remaining] shelf slot shows, stays.
 */
internal fun WhiteNoiseAppState.releaseSentOriginals(
    sent: List<PendingMediaSlot>,
    remaining: List<PendingMediaSlot>,
) {
    val needed = collectionItems().mapTo(HashSet()) { it.uri }
    remaining.forEach { needed += it.uri.toString() }
    val released = sent.filter { it.uri.toString() !in needed }
    if (released.isEmpty()) return
    launchMutation {
        withContext(Dispatchers.IO) {
            val originals = released.mapNotNull { appOwnedOriginal(appContext, it.uri) }
            attachmentCollections.withJournaledOriginals { named ->
                if (named != null) {
                    originals.filter { it.name !in named }.forEach(AttachmentPlaintextCache::deleteNowOrOnRelease)
                }
            }
        }
    }
}

/** Every item of every collection send this process holds. */
private fun WhiteNoiseAppState.collectionItems(): List<CollectionItem> =
    attachmentCollections.operations.value.values
        .flatMap { it.items }

/** The camera or paste file behind [uri], or null when it is not one of this app's originals. */
private fun appOwnedOriginal(
    context: Context,
    uri: Uri,
): File? {
    val name = uri.lastPathSegment?.substringAfterLast('/') ?: return null
    return OutgoingMediaDirs
        .originals(context.cacheDir, context.noBackupFilesDir)
        .map { (_, directory) -> File(directory, name) }
        .firstOrNull { it.isFile && runCatching { fileProviderUri(context, it) }.getOrNull() == uri }
}
