package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

private const val MAX_CONCURRENT_METADATA_PROBES = 4

/**
 * Resolves shelf MIME types and display names concurrently behind the provider stall watchdog so one wedged
 * document or gallery provider cannot withhold badges or display names from healthy sibling picks.
 */
internal suspend fun loadBoundedPreviewMetadata(
    context: Context,
    items: List<StagedPreviewItem>,
    providerReadTimeoutMs: Long = DEFAULT_PROVIDER_READ_TIMEOUT_MS,
): Map<Uri, LocalPreviewMetadata> {
    if (items.isEmpty()) return emptyMap()
    val permits = Semaphore(MAX_CONCURRENT_METADATA_PROBES)
    return coroutineScope {
        items
            .map { item ->
                async {
                    permits.withPermit {
                        val uri = item.uri
                        val isDocument = item is StagedPreviewItem.Document
                        val read =
                            runBoundedProviderRead(
                                timeoutMs = providerReadTimeoutMs,
                                authority = uri.authority,
                            ) {
                                val mime = safeGetType(context.contentResolver, uri)
                                LocalPreviewMetadata(
                                    isVideo = mime.startsWith("video/", ignoreCase = true),
                                    isGif = mime.equals("image/gif", ignoreCase = true),
                                    displayName =
                                        if (isDocument) {
                                            queryDisplayName(context.contentResolver, uri)
                                        } else {
                                            null
                                        },
                                )
                            }
                        val metadata =
                            when (read) {
                                is ProviderReadResult.Completed -> read.value
                                ProviderReadResult.TimedOut,
                                ProviderReadResult.Saturated,
                                -> LocalPreviewMetadata(isVideo = false, displayName = null)
                            }
                        uri to metadata
                    }
                }
            }.awaitAll()
            .toMap()
    }
}
