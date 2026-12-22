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
    /** The account whose MDK state this owner mirrors. */
    val accountRef: String,
    /** Whether the runtime and account this owner was built for are still the live ones. */
    private val owns: () -> Boolean,
) {
    /** The action in flight, so the screen can show which one is running; null when idle. */
    var running by mutableStateOf<Action?>(null)
        protected set

    /** The last action failure not yet shown to the user; cleared by [failureShown]. */
    var failure by mutableStateOf<Failure?>(null)
        protected set

    /** Held for the duration of one action; a second tap while it is held is dropped, not queued. */
    private val actions = Mutex()

    /** Serializes [refresh] reads so overlapping refreshes cannot publish out of order. */
    protected val reads = Mutex()

    /** Set once by [retire]; read from any thread, so it is volatile. */
    @Volatile
    private var retired = false

    /** True while this owner may still publish: not retired and still the live account and runtime. */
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
    protected suspend fun act(
        action: Action,
        run: suspend () -> Unit,
    ) = act(action, failureFor = { mapFailure(action, it) }, run = run)

    /** Runs one action with a failure mapper that can capture its inputs. */
    @Suppress("TooGenericExceptionCaught") // Every non-cancellation native failure is shown to the user once.
    protected suspend fun act(
        action: Action,
        failureFor: (Throwable) -> Failure,
        run: suspend () -> Unit,
    ) {
        val ran =
            runExclusive(action) {
                try {
                    run()
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Throwable) {
                    if (current) failure = failureFor(error)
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
