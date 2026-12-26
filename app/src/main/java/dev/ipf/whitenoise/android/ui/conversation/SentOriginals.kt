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
 * Deletes the camera and pasted originals of [sent] picks that the accepted send replaced with its own copies, once
 * no send reads them and none of the [remaining] shelf slots shows them.
 */
internal fun WhiteNoiseAppState.releaseReplacedOriginals(
    sent: List<PendingMediaSlot>,
    remaining: List<PendingMediaSlot>,
) {
    val items = collectionItems()
    val needed = items.mapTo(HashSet()) { it.uri }
    remaining.forEach { needed += it.uri.toString() }
    val copied = items.associate { it.id to it.uri }
    val replaced =
        sent.filter { slot ->
            val uri = slot.uri.toString()
            copied[slot.id]?.let { it != uri } == true && uri !in needed
        }
    if (replaced.isEmpty()) return
    launchMutation {
        withContext(Dispatchers.IO) {
            replaced.forEach { slot ->
                appOwnedOriginal(appContext, slot.uri)?.let(AttachmentPlaintextCache::deleteNowOrOnRelease)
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
