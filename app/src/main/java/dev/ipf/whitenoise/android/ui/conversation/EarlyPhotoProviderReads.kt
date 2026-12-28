package dev.ipf.whitenoise.android.ui.conversation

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
import java.util.concurrent.TimeUnit

/**
 * How [planCollectionOperation] sizes its picks: the [quality] unprepared photos will be sent at, and the [sizes]
 * already read from their providers within a deadline. A null table means the plan asks the provider itself, which only
 * tests and trusted local sources do.
 */
internal data class CollectionSizing(
    val quality: MediaQuality = MediaQuality.Original,
    val sizes: Map<Uri, Long?>? = null,
)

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

/** One limit of [limitMs] for all the provider reads that hold Send, however many picks and steps they cover. */
internal class SharedReadDeadline(
    private val limitMs: Long,
) {
    private val endNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(limitMs)

    /** The milliseconds that are left, zero or less once none are. */
    val leftMs: Long
        get() = TimeUnit.NANOSECONDS.toMillis(endNanos - System.nanoTime())

    /**
     * The limit for all the reads of the next pick. While [othersWait] behind it, a slow pick may use only one of
     * [PICK_SHARES] equal parts, so those behind it, which can be on the phone, still get their turn.
     */
    fun forPick(othersWait: Boolean): SharedReadDeadline {
        val shareMs = if (othersWait) limitMs / PICK_SHARES else limitMs
        return SharedReadDeadline(minOf(leftMs, shareMs))
    }

    /**
     * The limit for the size reads that plan [request]. Only a send that still has photos to copy after them keeps the
     * rest for that; without an answer such a photo counts with the size its type allows.
     */
    fun forSizes(request: CollectionSendRequest) = forPick(othersWait = request.unpreparedPhotos.isNotEmpty())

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
