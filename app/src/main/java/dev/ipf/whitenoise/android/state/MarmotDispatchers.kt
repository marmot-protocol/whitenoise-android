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
 * leaves at least 4 for first-post enrichment even with all four parked. [marmotIo] runs only short local DB,
 * projection, and control-plane request/response calls (including short local admission calls under a group commit
 * lock) and never parks on a stream or slow network transfer. [marmotTransfer] isolates long-running media uploads,
 * Blossom downloads, sticker/emoji-set network transfers, full relay `catchUpAccounts()` calls, and per-account
 * maintenance pause/resume or backup passes in their own bounded lane so stalled transfers or queued account workers
 * cannot head-of-line block [marmotIo].
 *
 * Lock ordering: short admission steps under a group commit lock run on [marmotIo], never [marmotTransfer]. When an
 * upload-then-publish flow (such as custom-emoji sends) runs its Blossom upload on [marmotTransfer], it suspends off
 * [marmotIo] during the upload so zero [marmotIo] slots are held, and runs its locked admission strictly on [marmotIo]
 * afterwards—one-directional (`marmotTransfer` never blocks waiting for a commit lock held by `marmotTransfer`).
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal object MarmotDispatchers {
    internal const val MARMOT_IO_PARALLELISM = 16
    internal const val MARMOT_TRANSFER_PARALLELISM = 8
    internal const val NOTIFICATION_PARALLELISM = 8

    /** Short local DB, projection, and control-plane MDK calls issued through `marmotIo`. */
    val marmotIo: CoroutineDispatcher by lazy { Dispatchers.IO.limitedParallelism(MARMOT_IO_PARALLELISM) }

    /** Long-running media transfers, Blossom/pack fetches, and relay catch-up calls issued via `marmotTransfer`. */
    val marmotTransfer: CoroutineDispatcher by lazy { Dispatchers.IO.limitedParallelism(MARMOT_TRANSFER_PARALLELISM) }

    /** Notification listener, group-sync stream and notification enrichment. */
    val notification: CoroutineDispatcher by lazy { Dispatchers.IO.limitedParallelism(NOTIFICATION_PARALLELISM) }
}
