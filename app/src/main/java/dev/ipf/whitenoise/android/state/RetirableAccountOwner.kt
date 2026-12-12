package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex

/**
 * Retirable per-account MDK controller base. Serializes one user action at a time, drops late
 * results after [retire] or an ownership change, and preserves prior state when a read fails.
 */
@Stable
internal abstract class RetirableAccountOwner<Action, Failure>(
    val accountRef: String,
    private val owns: () -> Boolean,
) {
    var running by mutableStateOf<Action?>(null)
        protected set

    var failure by mutableStateOf<Failure?>(null)
        protected set

    private val actions = Mutex()
    protected val reads = Mutex()

    @Volatile
    private var retired = false

    protected val current: Boolean
        get() = !retired && owns()

    /** Stops publishing for good. */
    fun retire() {
        retired = true
    }

    /** Forgets the failure once the screen has shown it. */
    fun failureShown() {
        failure = null
    }

    /** Re-reads mirrored MDK state for [accountRef]. */
    abstract suspend fun refresh()

    /** Maps a failed [action] into the failure value shown once to the screen. */
    protected abstract fun mapFailure(
        action: Action,
        error: Throwable,
    ): Failure

    /** Runs [block] exclusively as [action] while this owner is current, dropping overlapping calls. */
    protected suspend fun runExclusive(
        action: Action,
        block: suspend () -> Unit,
    ): Boolean {
        if (!current || !actions.tryLock()) return false
        try {
            running = action
            block()
        } finally {
            running = null
            actions.unlock()
        }
        return true
    }

    /** Runs one action, records any non-cancellation failure if still current, then refreshes state. */
    @Suppress("TooGenericExceptionCaught") // Every non-cancellation native failure is shown to the user once.
    protected suspend fun act(
        action: Action,
        run: suspend () -> Unit,
    ) {
        val ran =
            runExclusive(action) {
                try {
                    run()
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Throwable) {
                    if (current) failure = mapFailure(action, error)
                }
            }
        if (ran) refresh()
    }

    @Suppress("TooGenericExceptionCaught") // Every non-cancellation native failure keeps the prior value.
    protected suspend fun <T> read(call: suspend () -> T): T? =
        try {
            call()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            null
        }
}
