package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.PeerPqKeyAlertFfi
import kotlinx.coroutines.delay
import java.io.InterruptedIOException
import java.net.ConnectException

/** Outcome of a bounded native peer-key alert read. */
internal sealed interface PeerKeyReadResult<out T> {
    /** Native runtime is unavailable or owner changed; wait for invalidation instead of failing. */
    data object Unavailable : PeerKeyReadResult<Nothing>

    /** Native read succeeded with [value]. */
    data class Success<T>(
        val value: T,
    ) : PeerKeyReadResult<T>

    /** Bounded automatic retries were exhausted or a permanent failure occurred; surface manual recovery. */
    data object Failed : PeerKeyReadResult<Nothing>
}

internal const val PEER_KEY_READ_ATTEMPTS = 3
internal const val PEER_KEY_READ_FIRST_DELAY_MS = 500L

/** True only while a live native runtime is installed for [owner]. */
internal fun WhiteNoiseAppState.peerKeyRuntimeReady(owner: PeerKeyOwner): Boolean {
    val live = marmotOrNull() != null
    return live && peerKeyOwner(owner.label) == owner
}

/** True only for typed transient native worker, storage, transport, or IO failures that a bounded retry can clear. */
internal fun isRetryablePeerKeyReadError(throwable: Throwable): Boolean =
    generateSequence(throwable) { current -> current.cause?.takeUnless { it === current } }.any { cause ->
        cause is MarmotKitException.RuntimeBusy ||
            cause is MarmotKitException.AccountSessionBusy ||
            cause is MarmotKitException.AccountWorkerBusy ||
            cause is MarmotKitException.AccountWorkerResponseTimedOut ||
            cause is MarmotKitException.AccountCatchUp ||
            cause is MarmotKitException.StorageBusy ||
            cause is MarmotKitException.TransportClosed ||
            cause is MarmotKitException.Io ||
            cause is InterruptedIOException ||
            cause is ConnectException
    }

/**
 * Reads account-wide peer-key alerts through [PeerKeyChanges.readAlerts] so concurrent observers on the same
 * `(owner, revision)` share one bounded retry pass and agree on its outcome.
 */
internal suspend fun WhiteNoiseAppState.readPeerKeyAlerts(
    owner: PeerKeyOwner,
    revision: Long,
): PeerKeyReadResult<List<PeerPqKeyAlertFfi>> {
    val ready = { peerKeyRuntimeReady(owner) }
    return peerKeyChanges.readAlerts(owner = owner, revision = revision, runtimeReady = ready) {
        readPeerKeysWithRetry(runtimeReady = ready) {
            marmotIo { peerPqKeyAlerts(owner.label) }
        }
    }
}

/**
 * Runs a peer-key [read] up to [attempts] times with exponential backoff while [runtimeReady] holds.
 *
 * Only typed transient failures are retried automatically; permanent failures settle immediately and JVM [Error]s and
 * coroutine cancellation propagate. Runtime teardown or owner loss before or during a read returns
 * [PeerKeyReadResult.Unavailable] so startup publication or the new owner can re-trigger cleanly.
 */
internal suspend fun <T> readPeerKeysWithRetry(
    runtimeReady: () -> Boolean,
    attempts: Int = PEER_KEY_READ_ATTEMPTS,
    firstDelayMs: Long = PEER_KEY_READ_FIRST_DELAY_MS,
    read: suspend () -> T,
): PeerKeyReadResult<T> {
    require(attempts > 0) { "Peer key read attempts must be positive" }
    var outcome: PeerKeyReadResult<T>? = null
    var pauseMs = firstDelayMs
    var attempt = 0
    while (outcome == null && attempt < attempts) {
        outcome = runPeerKeyAttempt(runtimeReady, read)
        if (outcome == null) {
            attempt++
            if (attempt < attempts) {
                delay(pauseMs)
                pauseMs *= 2
            }
        }
    }
    return outcome ?: PeerKeyReadResult.Failed
}

/** Runs one attempt: returns a settled [PeerKeyReadResult], or null when a typed transient failure may be retried. */
private suspend fun <T> runPeerKeyAttempt(
    runtimeReady: () -> Boolean,
    read: suspend () -> T,
): PeerKeyReadResult<T>? {
    if (!runtimeReady()) return PeerKeyReadResult.Unavailable
    val result = runCatchingCancellable { read() }
    val failure = result.exceptionOrNull()
    if (failure is Error) throw failure
    return when {
        !runtimeReady() -> PeerKeyReadResult.Unavailable
        result.isSuccess -> PeerKeyReadResult.Success(result.getOrThrow())
        failure != null && isRetryablePeerKeyReadError(failure) -> null
        else -> PeerKeyReadResult.Failed
    }
}
