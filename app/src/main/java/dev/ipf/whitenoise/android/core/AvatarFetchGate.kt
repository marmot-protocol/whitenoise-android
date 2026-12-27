package dev.ipf.whitenoise.android.core

import android.content.Context
import android.net.ConnectivityManager
import android.os.PowerManager
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import kotlinx.coroutines.sync.Semaphore
import java.util.LinkedHashMap

internal object AvatarPreWarmPolicy {
    @Volatile private var appContext: Context? = null

    fun attach(context: Context) {
        appContext = context.applicationContext
    }

    /**
     * Defers speculative avatar pre-warming under Battery Saver, metered Data Saver, or host
     * Low-data mode; visible loads still run.
     */
    fun allowed(): Boolean {
        val context = appContext ?: return true
        val lowData =
            dev.ipf.whitenoise.android.state.BandwidthSaverPolicy
                .isLowDataModeEnabled(context)
        val powerSave = context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val restricted =
            connectivity != null &&
                connectivity.isActiveNetworkMetered &&
                connectivity.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
        return !lowData && !powerSave && !restricted
    }

    /**
     * Whether a picture may be loaded ahead at this moment: every one of [permissions] says yes, and then the savers
     * too. They come last because they ask the system, so call this off the main thread.
     */
    fun allows(vararg permissions: (() -> Boolean)?): Boolean = permissions.all { it == null || it() } && allowed()
}

internal sealed interface AvatarByteFetchResult {
    data class Success(
        val bytes: ByteArray,
    ) : AvatarByteFetchResult

    data object Failed : AvatarByteFetchResult

    data object Unavailable : AvatarByteFetchResult
}

internal enum class AvatarFetchLane {
    REGULAR,
    NOTIFICATION,
    STORED,
    PREWARM_ADMITTED,
}

internal sealed interface AvatarFetchStep<T> {
    class Single<T>(
        val run: suspend () -> T,
    ) : AvatarFetchStep<T>

    class StoredReadAndDecode<T>(
        val read: suspend () -> ByteArray?,
        val decode: suspend (ByteArray) -> T,
    ) : AvatarFetchStep<T>
}

/**
 * Keeps notification image loads off the regular avatar queue. The two lane
 * counts add up to the loader's single hard network bound, while two notification
 * permits let a group shortcut and sender icon resolve in parallel.
 */
internal class AvatarFetchGate(
    regularPermits: Int,
    notificationPermits: Int,
) {
    init {
        require(regularPermits > 0) { "regularPermits must be positive" }
        require(notificationPermits > 0) { "notificationPermits must be positive" }
    }

    private val regular = Semaphore(regularPermits)
    private val notification = Semaphore(notificationPermits)

    // Local decoding has its own bounded capacity; offline socket waits cannot starve it.
    private val stored = Semaphore(2)
    private val singleUseStored = Semaphore(1)
    private val storedRead = Semaphore(2)
    private val singleUseStoredRead = Semaphore(1)

    /**
     * Overlaps local MDK byte reads with isolated single-use decoding while keeping buffered payloads
     * bounded: a request holds its read permit until it acquires its decode slot, and single-use reads
     * take at most one read permit so reusable profile decodes never queue behind a slow worker.
     */
    suspend fun <T> withStoredReadAndDecode(
        domain: MediaTrustDomain,
        skips: () -> Boolean,
        read: suspend () -> ByteArray?,
        decode: suspend (ByteArray) -> T,
        unavailable: T,
    ): T {
        val singleUse = domain == MediaTrustDomain.Unique
        if (singleUse) singleUseStoredRead.acquire()
        var holdingSingleUseRead = singleUse
        var holdingRead = false
        try {
            storedRead.acquire()
            holdingRead = true
            val bytes = if (skips()) null else read()
            if (bytes == null || skips()) return unavailable
            return withStoredPermit(domain) {
                storedRead.release()
                holdingRead = false
                if (holdingSingleUseRead) {
                    singleUseStoredRead.release()
                    holdingSingleUseRead = false
                }
                if (skips()) unavailable else decode(bytes)
            }
        } finally {
            if (holdingRead) storedRead.release()
            if (holdingSingleUseRead) singleUseStoredRead.release()
        }
    }

    /**
     * Runs a gated fetch, splitting stored byte reads from single-use decode for
     * [AvatarFetchStep.StoredReadAndDecode].
     */
    suspend fun <T> execute(
        lane: AvatarFetchLane,
        domain: MediaTrustDomain,
        step: AvatarFetchStep<T>,
        unavailable: T,
        skips: () -> Boolean,
    ): T =
        when (step) {
            is AvatarFetchStep.Single -> withPermit(lane, domain) { if (skips()) unavailable else step.run() }
            is AvatarFetchStep.StoredReadAndDecode ->
                withStoredReadAndDecode(domain, skips, step.read, step.decode, unavailable)
        }

    /** Admits one request to its fetch lane without spending a stored permit waiting for a single-use slot. */
    suspend fun <T> withPermit(
        lane: AvatarFetchLane,
        domain: MediaTrustDomain = MediaTrustDomain.Unique,
        block: suspend () -> T,
    ): T =
        when (lane) {
            AvatarFetchLane.REGULAR -> regular.withPermit(block)
            AvatarFetchLane.NOTIFICATION -> notification.withPermit(block)
            AvatarFetchLane.STORED -> withStoredPermit(domain, block)
            AvatarFetchLane.PREWARM_ADMITTED -> block()
        }

    /** Single-use requests serialize their isolated decode. Waiting requests hold no shared stored permit. */
    private suspend fun <T> withStoredPermit(
        domain: MediaTrustDomain,
        block: suspend () -> T,
    ): T =
        if (domain == MediaTrustDomain.Unique) {
            singleUseStored.withPermit { stored.withPermit(block) }
        } else {
            stored.withPermit(block)
        }

    suspend fun <T> withPreWarmAdmission(block: suspend () -> T): T = regular.withPermit(block)

    private suspend fun <T> Semaphore.withPermit(block: suspend () -> T): T {
        acquire()
        return try {
            block()
        } finally {
            release()
        }
    }
}

internal fun isAvatarFailureFresh(
    expiresAt: Long?,
    nowMillis: Long,
): Boolean = expiresAt != null && nowMillis < expiresAt

internal class AvatarFailureExpiryCache(
    private val maxEntries: Int,
) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
    }

    private val expiresAtByUrl =
        object : LinkedHashMap<String, Long>(maxEntries + 1, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean = size > maxEntries
        }

    val size: Int
        get() = expiresAtByUrl.size

    fun recordFailure(
        url: String,
        expiresAtMillis: Long,
        nowMillis: Long,
    ) {
        removeExpired(nowMillis)
        expiresAtByUrl[url] = expiresAtMillis
    }

    fun remove(url: String) {
        expiresAtByUrl.remove(url)
    }

    fun clear() {
        expiresAtByUrl.clear()
    }

    fun isFresh(
        url: String,
        nowMillis: Long,
    ): Boolean {
        val fresh = isAvatarFailureFresh(expiresAtByUrl[url], nowMillis)
        if (!fresh) {
            expiresAtByUrl.remove(url)
        }
        return fresh
    }

    private fun removeExpired(nowMillis: Long) {
        val iterator = expiresAtByUrl.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (!isAvatarFailureFresh(entry.value, nowMillis)) {
                iterator.remove()
            }
        }
    }
}
