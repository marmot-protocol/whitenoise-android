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

    /** Everyone who asked for this picture, also those who left the screen since. */
    val callers = PictureFlightCallers()

    /** Callers still awaiting [result]; counted under the loader lock, released when each one returns or leaves. */
    val waiters = AtomicInteger()
}

/**
 * Created under the loader lock, so a stored decode's skip check always sees this caller counted, and a caller that
 * is not [abandonable] pins the decode before that check can run. [allowRemoteFetch] joins the download's callers.
 */
internal class PendingAvatarRequest(
    private val request: AvatarInFlightRequest,
    abandonable: Boolean,
    allowRemoteFetch: (() -> Boolean)?,
) : AvatarRequest {
    init {
        request.waiters.incrementAndGet()
        request.callers.add(allowRemoteFetch)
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

/** How one fetch or decode ended. */
internal sealed interface AvatarImageFetchResult {
    class Success(
        val image: ImageBitmap,
        val animatedSource: ByteArray? = null,
    ) : AvatarImageFetchResult

    data object Failed : AvatarImageFetchResult

    data object Unavailable : AvatarImageFetchResult
}

/**
 * Everyone who asked for one shared download, each with their own permission to contact the picture's host (#6279). The
 * download may wait long enough for the user to leave the chat it was queued for, so they are asked again at its turn.
 * A caller that left the screen still counts, because its download finishes for the next time it is shown.
 */
internal class PictureFlightCallers {
    private val permissions = mutableListOf<(() -> Boolean)?>()

    /** Adds one caller, under the loader's lock. A null [permission] may have the picture at any time. */
    fun add(permission: (() -> Boolean)?) {
        permissions += permission
    }

    /**
     * Whether nobody may have the picture any more, and then runs [retire] under the loader's [lock], so the next
     * caller starts anew. Someone who joins while the others are asked is asked too. Permissions read app state, so
     * they never run under the lock.
     */
    fun allRefuse(
        lock: Any,
        retire: () -> Unit,
    ): Boolean {
        while (true) {
            val asked = synchronized(lock) { permissions.toList() }
            if (asked.any { it == null || it() }) return false
            val complete = synchronized(lock) { (permissions.size == asked.size).also { if (it) retire() } }
            if (complete) return true
        }
    }
}

/** A picture that waits to be loaded ahead in the request lifetime [generation], for [first] and whoever joins. */
internal class QueuedPreWarm(
    val generation: Long,
    first: () -> Boolean,
) {
    val callers = PictureFlightCallers().apply { add(first) }
}
