package dev.ipf.whitenoise.android.share

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Serializes destination shelf retention, commit, and rollback so a cancelled attempt's
 * NonCancellable rollback completes before any replacement staging for the same destination starts.
 */
private val shareDestinationCommitMutex = Mutex()

/** Captured Android draft ownership, rolled back when the UI cannot commit the exact destination. */
internal suspend fun retainShareAtDestination(
    context: Context,
    account: String,
    groups: List<String>,
    payload: SharePayload,
    commit: suspend (droppedCount: Int) -> Boolean,
): Boolean =
    shareDestinationCommitMutex.withLock {
        val files = PrivateShareFiles(context)
        val previous = mutableMapOf<String, PrivateShareShelfSnapshot>()
        var committed = false
        try {
            val dropped =
                withContext(Dispatchers.IO) {
                    val incomingDocs =
                        classifyImportedShareStreams(
                            payload.streamUris,
                            { uri ->
                                val metadata = files.metadata(uri)
                                val mime = metadata?.optString("mime").orEmpty()
                                mime.ifBlank { shareResolveMime(context, uri) }
                            },
                            payload.intentMimeType,
                            payload.importReady,
                        ).documentUris.toSet()
                    synchronized(privateShareLock) {
                        groups
                            .distinct()
                            .map { group ->
                                previous[group] = files.leases.loadShelfSnapshot(account, group)
                                val retained =
                                    files.leases.changeShelf(
                                        account,
                                        group,
                                        emptyList(),
                                        payload.streamUris,
                                        incomingDocs,
                                    )
                                payload.streamUris.count { files.owns(it) && it !in retained }
                            }.maxOrNull() ?: 0
                    }
                }
            commit(dropped).also { committed = it }
        } finally {
            if (!committed && previous.isNotEmpty()) {
                rollbackShareShelf(files, account, previous, payload.streamUris)
            }
        }
    }

private suspend fun rollbackShareShelf(
    files: PrivateShareFiles,
    account: String,
    previous: Map<String, PrivateShareShelfSnapshot>,
    streamUris: List<android.net.Uri>,
) {
    withContext(NonCancellable + Dispatchers.IO) {
        synchronized(privateShareLock) {
            previous.forEach { (group, snapshot) ->
                files.leases.changeShelf(
                    account,
                    group,
                    snapshot.uris + streamUris,
                    snapshot.uris,
                    snapshot.documentUris,
                )
            }
        }
    }
}
