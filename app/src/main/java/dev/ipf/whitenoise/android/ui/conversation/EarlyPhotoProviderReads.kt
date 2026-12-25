package dev.ipf.whitenoise.android.ui.conversation

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.state.MediaQuality
import dev.ipf.whitenoise.android.ui.conversation.media.DEFAULT_PROVIDER_READ_TIMEOUT_MS
import dev.ipf.whitenoise.android.ui.conversation.media.MAX_WORKERS_PER_AUTHORITY
import dev.ipf.whitenoise.android.ui.conversation.media.ProviderReadResult
import dev.ipf.whitenoise.android.ui.conversation.media.openBoundedInputStream
import dev.ipf.whitenoise.android.ui.conversation.media.queryBoundedContentSize
import dev.ipf.whitenoise.android.ui.conversation.media.runBoundedProviderRead
import dev.ipf.whitenoise.android.ui.conversation.media.safeGetType
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.TimeUnit

/**
 * How [planCollectionOperation] sizes its picks: the [quality] unprepared photos will be sent at, and the sizes and
 * types already read from their providers within a deadline. Null tables mean the plan asks the provider itself, which
 * only tests and trusted local sources do.
 */
internal data class CollectionSizing(
    val quality: MediaQuality = MediaQuality.Original,
    val sizes: Map<Uri, Long?>? = null,
    val types: Map<Uri, String>? = null,
) {
    /** The declared type of [uri]: the bounded answer when one was read, an empty type when its provider stalled. */
    fun typeOf(
        resolver: ContentResolver,
        uri: Uri,
    ): String = if (types != null) types[uri].orEmpty() else safeGetType(resolver, uri)
}

/**
 * Asks the providers of the photos Send takes before they are prepared for their declared types, all within one
 * [providerReadTimeoutMs] deadline, so a stalled provider cannot hold Send's planning step (#5847). A provider that
 * does not answer in time counts as an unknown type, which plans the photo at its full size.
 */
internal suspend fun resolveUnpreparedPhotoTypes(
    context: Context,
    request: CollectionSendRequest,
    providerReadTimeoutMs: Long = DEFAULT_PROVIDER_READ_TIMEOUT_MS,
): Map<Uri, String>? {
    val uris =
        request.imageSlots
            .filter { it.id in request.unpreparedPhotoIds }
            .map { it.uri }
            .distinct()
    if (uris.isEmpty()) return null
    val resolver = context.contentResolver
    return coroutineScope {
        uris
            .map { uri ->
                async {
                    val read =
                        runBoundedProviderRead(
                            timeoutMs = providerReadTimeoutMs,
                            maxTotalMs = providerReadTimeoutMs,
                            authority = uri.authority,
                        ) { safeGetType(resolver, uri) }
                    uri to ((read as? ProviderReadResult.Completed)?.value ?: "")
                }
            }.awaitAll()
            .toMap()
    }
}

/**
 * Reads the picked photo at [uri] for an early send on a stall-watched provider worker. Returns its bytes, a marker to
 * stream it later when it is too large to hold, or null when its provider refuses, fails or has not
 * delivered it all within [providerReadTimeoutMs]. A null keeps the picker URI, and the photo is read again when its
 * message is prepared.
 */
internal suspend fun readPickedPhotoBounded(
    context: Context,
    uri: Uri,
    maxBytes: Int,
    providerReadTimeoutMs: Long = DEFAULT_PROVIDER_READ_TIMEOUT_MS,
): PickedPhotoRead? {
    val resolver = context.contentResolver
    val read =
        runBoundedProviderRead(
            timeoutMs = providerReadTimeoutMs,
            maxTotalMs = providerReadTimeoutMs,
            authority = uri.authority,
        ) { handle ->
            runCatching {
                val declared = safeGetType(resolver, uri)
                handle.checkActive()
                resolver.openBoundedInputStream(uri, handle)?.use { stream ->
                    val bytes = MediaPipeline.readBoundedBytes(stream, maxBytes)
                    when {
                        bytes == null -> PickedPhotoRead(declared, bytes = null)
                        bytes.isEmpty() -> null
                        else -> PickedPhotoRead(MediaPipeline.sniffImageMediaType(bytes) ?: declared, bytes)
                    }
                }
            }.getOrNull()
        }
    return (read as? ProviderReadResult.Completed)?.value
}

/** The size [uri]'s provider declares, or 0 when it stalls or does not say; the copy still stops at the free space. */
internal suspend fun declaredPhotoSize(
    context: Context,
    uri: Uri,
    providerReadTimeoutMs: Long,
): Long {
    val read =
        runBoundedProviderRead(
            timeoutMs = providerReadTimeoutMs,
            maxTotalMs = providerReadTimeoutMs,
            authority = uri.authority,
        ) { handle ->
            context.contentResolver.queryBoundedContentSize(uri, handle)
        }
    return ((read as? ProviderReadResult.Completed)?.value ?: 0L).coerceAtLeast(0L)
}

/** One limit of [limitMs] for all the provider reads of a step that holds Send, however many picks it covers. */
internal class SharedReadDeadline(
    private val limitMs: Long,
) {
    private val endNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(limitMs)

    private val leftMs: Long
        get() = TimeUnit.NANOSECONDS.toMillis(endNanos - System.nanoTime())

    /**
     * The limit for all the reads of the next pick. While [othersWait] behind it, a slow pick may use only one of
     * [PICK_SHARES] equal parts, so those behind it, which can be on the phone, still get their turn.
     */
    fun forPick(othersWait: Boolean): SharedReadDeadline {
        val shareMs = if (othersWait) limitMs / PICK_SHARES else limitMs
        return SharedReadDeadline(minOf(leftMs, shareMs))
    }

    /** Gives [read] the milliseconds that are left, or returns null without a read once none are. */
    suspend fun <T> withTimeLeft(read: suspend (Long) -> T): T? = leftMs.let { if (it > 0L) read(it) else null }

    private companion object {
        /** Fewer than a provider's workers: reads given up on can keep theirs, and one has to stay free for later. */
        const val PICK_SHARES = MAX_WORKERS_PER_AUTHORITY - 1
    }
}

/** One bounded read of a picked photo: its [mediaType], and its [bytes] unless it was too large to hold in memory. */
internal class PickedPhotoRead(
    val mediaType: String,
    val bytes: ByteArray?,
)
