package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi

/**
 * Bounded lanes for MDK/FFI work.
 *
 * Each lane is a `Dispatchers.IO.limitedParallelism(n)` view. Views share the elastic IO thread pool but each caps
 * its own concurrency, so a stalled MDK call (for example an account worker waiting on its lock) can occupy at most
 * its lane's slots and can never take Android's shared 64 IO threads from `SharedPreferences`, disk caches, avatar
 * loaders or WorkManager, which keep using raw `Dispatchers.IO`.
 *
 * Sizing: the long-lived blocking `.next()` subscription loops do not run on these lanes except two. Every UI,
 * attention, chat-list, block-list, device-link and history loop opens its own `withContext(Dispatchers.IO)` hop
 * per `.next()` call, and the muted-receipt loop launches on raw `Dispatchers.IO`, so none of those occupy a
 * lane slot. The only loops that park a [notification] thread for their lifetime are the notification listener
 * (one per runtime, not per account) and the group-sync event stream (one per runtime), plus at most one more of
 * each while a failed runtime restarts. [notification] therefore holds [NOTIFICATION_PARALLELISM] slots, which
 * leaves at least 4 for first-post enrichment even with all four parked. [marmotIo] runs only short
 * request/response calls and never parks on a stream.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal object MarmotDispatchers {
    internal const val MARMOT_IO_PARALLELISM = 16
    internal const val NOTIFICATION_PARALLELISM = 8

    /** Short MDK request/response calls issued through `marmotIo`. */
    val marmotIo: CoroutineDispatcher by lazy { Dispatchers.IO.limitedParallelism(MARMOT_IO_PARALLELISM) }

    /** Notification listener, group-sync stream and notification enrichment. */
    val notification: CoroutineDispatcher by lazy { Dispatchers.IO.limitedParallelism(NOTIFICATION_PARALLELISM) }
}
