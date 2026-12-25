package dev.ipf.whitenoise.android.core

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotApplyResult
import dev.ipf.marmotkit.DecodedReferenceFfi
import dev.ipf.marmotkit.ReferenceContextFfi
import dev.ipf.marmotkit.ReferenceDecodeErrorFfi
import dev.ipf.marmotkit.ReferenceTargetFfi
import dev.ipf.marmotkit.decodeReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.ServiceLoader
import java.util.concurrent.atomic.AtomicLong

/**
 * Bounded outcome of decoding one Nostr reference token through MarmotKit's shared
 * decoder (`marmot-protocol/mdk#3911`). Never echoes the input token.
 */
internal sealed interface MdkReferenceDecodeResult {
    data class Decoded(
        val reference: DecodedReferenceFfi,
    ) : MdkReferenceDecodeResult

    data object Malformed : MdkReferenceDecodeResult

    data object UnsupportedFamily : MdkReferenceDecodeResult

    data object SecretRejected : MdkReferenceDecodeResult
}

/**
 * Test-only JVM fallback service loaded exclusively when native `libmarmot_uniffi` cannot
 * link in local host-JVM unit tests. Production APKs ship no implementation, so a broken
 * native library in production still surfaces [LinkageError] rather than silently degrading.
 */
internal interface MdkReferenceTestBackend {
    /** Decodes [reference] under [context] in local host-JVM unit tests. */
    fun decode(
        reference: String,
        context: ReferenceContextFfi,
    ): DecodedReferenceFfi
}

internal typealias ReferenceDecodeBackend = (String, ReferenceContextFfi) -> DecodedReferenceFfi

private data class ReferenceCacheKey(
    val context: ReferenceContextFfi,
    val reference: String,
)

private typealias ReferenceCacheEntry = MutableMap.MutableEntry<ReferenceCacheKey, MdkReferenceDecodeResult>

/**
 * Android seam over MarmotKit's stateless [decodeReference] binding (`mdk#3911`).
 *
 * Decoding is a pure function of `(reference, context)`, so results are memoized in a bounded
 * process LRU. Compose and Main-thread display paths must consult [decodeCached] or
 * [decodeCachedOrScheduleWarm], which never invoke UniFFI on the caller's thread and instead
 * schedule bounded, deduplicated off-main warms that bump narrow Compose revision buckets.
 */
@Suppress("TooManyFunctions") // Single cohesive seam for sync, cached, off-main, and test-scoped MDK reference decode.
internal object MdkReferenceDecoder {
    private const val MAX_CACHE_ENTRIES = 512
    private const val MAX_IN_FLIGHT_WARMS = 256
    private const val WARM_FANOUT = 4
    private const val REVISION_BUCKETS = 64

    private val lock = Any()
    private val cache =
        object : LinkedHashMap<ReferenceCacheKey, MdkReferenceDecodeResult>(32, 0.75f, true) {
            /** Enforces the bounded [MAX_CACHE_ENTRIES] LRU capacity. */
            override fun removeEldestEntry(eldest: ReferenceCacheEntry?): Boolean = size > MAX_CACHE_ENTRIES
        }
    private val inFlight = LinkedHashSet<ReferenceCacheKey>()
    private val overflowBuckets = LinkedHashSet<Int>()
    private var overflowProse = false
    private val revisionBuckets =
        createStateForRunningScreens { Array(REVISION_BUCKETS) { mutableIntStateOf(0) } }
    private val proseRevision = createStateForRunningScreens { mutableIntStateOf(0) }
    private val warmGate = Semaphore(WARM_FANOUT)
    private val warmScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val generation = AtomicLong(0L)

    @Volatile
    private var backendOverride: ReferenceDecodeBackend? = null

    private val jvmTestBackend: MdkReferenceTestBackend? by lazy {
        ServiceLoader.load(MdkReferenceTestBackend::class.java).firstOrNull()
    }

    /** Decodes [reference] under [context], returning a cached entry or invoking MarmotKit. */
    fun decode(
        reference: String,
        context: ReferenceContextFfi,
    ): MdkReferenceDecodeResult {
        val key = ReferenceCacheKey(context, reference)
        val expectedGen = generation.get()
        synchronized(lock) { cache[key] }?.let { return it }
        return invokeBackend(reference, context).also { result ->
            synchronized(lock) {
                if (generation.get() == expectedGen) cache[key] = result
            }
        }
    }

    /** Convenience decoder for [ReferenceContextFfi.IDENTITY] (`npub`, `nprofile`, bare hex). */
    fun decodeIdentity(reference: String): MdkReferenceDecodeResult = decode(reference, ReferenceContextFfi.IDENTITY)

    /** Convenience decoder for [ReferenceContextFfi.EVENT] (`note`, `nevent`, `naddr`, bare/wrapped hex). */
    fun decodeEvent(reference: String): MdkReferenceDecodeResult = decode(reference, ReferenceContextFfi.EVENT)

    /** Convenience decoder for [ReferenceContextFfi.PROSE] (`npub`, `nprofile`, `note`, `nevent`, `naddr`). */
    fun decodeProse(reference: String): MdkReferenceDecodeResult = decode(reference, ReferenceContextFfi.PROSE)

    /** Decodes an identity reference to its lowercase 64-char hex public key, or null. */
    fun decodeIdentityHex(reference: String): String? =
        (decodeIdentity(reference) as? MdkReferenceDecodeResult.Decoded)
            ?.reference
            ?.target
            ?.let { it as? ReferenceTargetFfi.Identity }
            ?.publicKeyHex

    /** Cache-only identity hex lookup; never invokes UniFFI. */
    fun cachedIdentityHex(reference: String): String? =
        (decodeCached(reference, ReferenceContextFfi.IDENTITY) as? MdkReferenceDecodeResult.Decoded)
            ?.reference
            ?.target
            ?.let { it as? ReferenceTargetFfi.Identity }
            ?.publicKeyHex

    /** Pure cache lookup; never invokes UniFFI or schedules background work. */
    fun decodeCached(
        reference: String,
        context: ReferenceContextFfi,
    ): MdkReferenceDecodeResult? = synchronized(lock) { cache[ReferenceCacheKey(context, reference)] }

    /**
     * Cache-only read for Compose and Main-thread display paths. Observes the narrow revision
     * bucket for `(context, reference)` and schedules at most one bounded off-main warm on a miss.
     */
    fun decodeCachedOrScheduleWarm(
        reference: String,
        context: ReferenceContextFfi,
    ): MdkReferenceDecodeResult? {
        val key = ReferenceCacheKey(context, reference)
        observeRevision(key)
        synchronized(lock) { cache[key] }?.let { return it }
        scheduleWarmKey(key)
        return synchronized(lock) { cache[key] }
    }

    /** Suspends off-main to decode [reference] under [context] without blocking the caller. */
    suspend fun decodeOffMain(
        reference: String,
        context: ReferenceContextFfi,
    ): MdkReferenceDecodeResult {
        val key = ReferenceCacheKey(context, reference)
        synchronized(lock) { cache[key] }?.let { return it }
        return withContext(Dispatchers.Default) {
            decode(reference, context)
        }
    }

    /** Schedules bounded, deduplicated off-main warms for every uncached token in [references]. */
    fun preWarm(
        references: Iterable<String>,
        context: ReferenceContextFfi,
    ) {
        references
            .asSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
            .forEach { token -> scheduleWarmKey(ReferenceCacheKey(context, token)) }
    }

    /** Suspends off-main until every uncached token in [references] has been decoded and cached. */
    suspend fun warmBlocking(
        references: Iterable<String>,
        context: ReferenceContextFfi,
    ) {
        val pending =
            references
                .asSequence()
                .map(String::trim)
                .filter(String::isNotEmpty)
                .distinct()
                .filter { token -> synchronized(lock) { ReferenceCacheKey(context, token) !in cache } }
                .toList()
        if (pending.isEmpty()) return
        withContext(Dispatchers.Default) {
            coroutineScope {
                pending.map { token -> async { warmGate.withPermit { decode(token, context) } } }.awaitAll()
            }
        }
    }

    /** Observes the shared Compose revision bumped whenever any off-main PROSE decode settles. */
    fun observeProseRevision(): Int = proseRevision.intValue

    /** True when executing on the Android Main looper thread. */
    fun isMainThread(): Boolean {
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull() ?: return false
        return Thread.currentThread() === mainLooper.thread
    }

    /** Runs [block] with [backend] installed and a clean memo, restoring prior state afterwards. */
    internal inline fun <T> withBackendForTest(
        noinline backend: ReferenceDecodeBackend,
        block: () -> T,
    ): T {
        val previous = swapBackendForTest(backend)
        return try {
            block()
        } finally {
            swapBackendForTest(previous)
        }
    }

    /** Installs [backend] and resets the memo, returning the prior override. */
    @PublishedApi
    internal fun swapBackendForTest(backend: ReferenceDecodeBackend?): ReferenceDecodeBackend? {
        val previous = backendOverride
        clearCacheForTest()
        backendOverride = backend
        return previous
    }

    /** Drops all cached decoded references and invalidates in-flight warms for test isolation. */
    internal fun clearCacheForTest() {
        generation.incrementAndGet()
        synchronized(lock) {
            cache.clear()
            inFlight.clear()
            overflowBuckets.clear()
            overflowProse = false
        }
    }

    /** Claims and runs at most one bounded off-main warm for [key], bumping Compose revisions on completion. */
    @Suppress("TooGenericExceptionCaught") // Background warm must contain unexpected backend failures safely.
    private fun scheduleWarmKey(key: ReferenceCacheKey) {
        val expectedGen = generation.get()
        if (!claimWarmSlot(key)) return
        warmScope.launch {
            var stored = false
            try {
                warmGate.withPermit {
                    if (generation.get() == expectedGen) {
                        val decoded = invokeBackend(key.reference, key.context)
                        synchronized(lock) {
                            if (generation.get() == expectedGen) {
                                cache[key] = decoded
                                stored = true
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // Background warm failures must never crash the process or starve sibling warms.
            } finally {
                finishWarmSlot(key, expectedGen, stored)
            }
        }
    }

    /** Reserves an in-flight warm slot for [key], or records its bucket for retry when at capacity. */
    private fun claimWarmSlot(key: ReferenceCacheKey): Boolean =
        synchronized(lock) {
            when {
                key in cache || key in inFlight -> false
                inFlight.size >= MAX_IN_FLIGHT_WARMS -> {
                    overflowBuckets.add(bucketIndex(key))
                    if (key.context == ReferenceContextFfi.PROSE) overflowProse = true
                    false
                }
                else -> inFlight.add(key)
            }
        }

    /** Releases [key]'s in-flight slot and bumps any settled or overflowed Compose revision buckets. */
    private fun finishWarmSlot(
        key: ReferenceCacheKey,
        expectedGen: Long,
        stored: Boolean,
    ) {
        val drainedBuckets: List<Int>
        val drainedProse: Boolean
        synchronized(lock) {
            inFlight.remove(key)
            val drain = generation.get() == expectedGen && overflowBuckets.isNotEmpty()
            drainedBuckets = if (drain) overflowBuckets.toList() else emptyList()
            drainedProse = drain && overflowProse
            if (drain) {
                overflowBuckets.clear()
                overflowProse = false
            }
        }
        if (generation.get() != expectedGen) return
        val buckets =
            buildList {
                if (stored) add(bucketIndex(key))
                drainedBuckets.forEach { bucket -> if (bucket !in this) add(bucket) }
            }
        val bumpProse = (stored && key.context == ReferenceContextFfi.PROSE) || drainedProse
        if (buckets.isNotEmpty()) bumpRevisionsOnMain(buckets, bumpProse)
    }

    /** Calls the active native or test decoder and maps typed MDK errors without echoing input. */
    private fun invokeBackend(
        reference: String,
        context: ReferenceContextFfi,
    ): MdkReferenceDecodeResult =
        try {
            val decoded =
                backendOverride?.invoke(reference, context) ?: run {
                    try {
                        decodeReference(reference, context)
                    } catch (linkage: LinkageError) {
                        jvmTestBackend?.decode(reference, context) ?: throw linkage
                    }
                }
            MdkReferenceDecodeResult.Decoded(decoded)
        } catch (_: ReferenceDecodeErrorFfi.SecretRejected) {
            MdkReferenceDecodeResult.SecretRejected
        } catch (_: ReferenceDecodeErrorFfi.UnsupportedFamily) {
            MdkReferenceDecodeResult.UnsupportedFamily
        } catch (_: ReferenceDecodeErrorFfi.Malformed) {
            MdkReferenceDecodeResult.Malformed
        }

    /** Reads the Compose revision bucket for [key] so callers recompose when [key] settles. */
    private fun observeRevision(key: ReferenceCacheKey): Int = revisionBuckets[bucketIndex(key)].intValue

    /** Advances every revision slot in [buckets] (and [proseRevision] when [includeProse]) on Main. */
    private fun bumpRevisionsOnMain(
        buckets: List<Int>,
        includeProse: Boolean,
    ) {
        val bump = { applyRevisionBump(buckets, includeProse) }
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        if (mainLooper != null) {
            Handler(mainLooper).post(bump)
        } else {
            bump()
        }
    }

    /** Publishes revision increments in a fresh mutable snapshot so observers always receive apply notifications. */
    private fun applyRevisionBump(
        buckets: List<Int>,
        includeProse: Boolean,
    ) {
        while (true) {
            val snapshot = Snapshot.takeMutableSnapshot()
            val applied =
                try {
                    snapshot.enter {
                        buckets.forEach { index -> revisionBuckets[index].intValue += 1 }
                        if (includeProse) proseRevision.intValue += 1
                    }
                    snapshot.apply() is SnapshotApplyResult.Success
                } finally {
                    snapshot.dispose()
                }
            if (applied) return
        }
    }

    /** Maps [key] into one of the fixed [REVISION_BUCKETS] Compose revision slots. */
    private fun bucketIndex(key: ReferenceCacheKey): Int = key.hashCode() and (REVISION_BUCKETS - 1)
}
