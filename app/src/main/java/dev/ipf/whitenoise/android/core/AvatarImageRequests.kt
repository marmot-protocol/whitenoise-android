package dev.ipf.whitenoise.android.core

import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.atomic.AtomicInteger

/** Internal handle for awaiting a cached or shared in-flight avatar fetch/decode. */
internal sealed interface AvatarRequest {
    /** Waits for this request's pixels, optionally waiting for detached remote fetch completion too. */
    suspend fun await(waitForDetachedFetch: Boolean): ImageBitmap?
}

/** Immediate [AvatarRequest] returned when an entry is already resolved in memory or terminally unavailable. */
internal class CompletedAvatarRequest(
    private val image: ImageBitmap?,
) : AvatarRequest {
    /** Returns the already-resolved [image] without suspending. */
    override suspend fun await(waitForDetachedFetch: Boolean): ImageBitmap? = image
}

/**
 * One shared fetch or decode for [key]. It stays [abandonable] only while every caller that joined it allowed a skip,
 * and [waiters] counts the callers still waiting for its result.
 */
internal class AvatarInFlightRequest(
    /** The [AvatarImageLoader] cache key this request is registered under while in flight. */
    val key: ProfileFetchKey,
    /** Whether every caller so far may leave it unfinished; any other caller clears this under the loader lock. */
    @Volatile var abandonable: Boolean,
) {
    val result = CompletableDeferred<ImageBitmap?>()
    val fetchCompleted = CompletableDeferred<Unit>()

    /** Callers still awaiting [result]; counted under the loader lock, released when each one returns or leaves. */
    val waiters = AtomicInteger()
}

/**
 * Created under the loader lock, so a stored decode's skip check always sees this caller counted, and a caller that
 * is not [abandonable] pins the decode before that check can run.
 */
internal class PendingAvatarRequest(
    private val request: AvatarInFlightRequest,
    abandonable: Boolean,
) : AvatarRequest {
    init {
        request.waiters.incrementAndGet()
        if (!abandonable) request.abandonable = false
    }

    /** Waits for the shared result, counting this caller as waiting until it returns or is cancelled. */
    override suspend fun await(waitForDetachedFetch: Boolean): ImageBitmap? {
        try {
            val image = request.result.await()
            if (waitForDetachedFetch) request.fetchCompleted.await()
            return image
        } finally {
            request.waiters.decrementAndGet()
        }
    }
}
