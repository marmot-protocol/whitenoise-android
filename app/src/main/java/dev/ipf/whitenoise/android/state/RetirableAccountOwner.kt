package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex

/**
 * Retirable per-account MDK controller base. Serializes one user action at a time, preserves prior state when a
 * read fails, and publishes nothing after [retire] or an ownership change. An action already started still finishes
 * after [retire]; if it fails then, the failure goes to [onUnseenFailure] because no screen is left to show it.
 */
@Stable
internal abstract class RetirableAccountOwner<Action, Failure>(
    /** The account whose MDK state this owner mirrors. */
    val accountRef: String,
    /** Whether the runtime and account this owner was built for are still the live ones. */
    private val owns: () -> Boolean,
    /** Outlives the screen, so closing it does not cancel an action; null runs actions in their caller. */
    private val actionScope: CoroutineScope? = null,
    /** Receives a failure no screen showed before [retire], while its account and runtime are still live. */
    private val onUnseenFailure: (Failure) -> Unit = {},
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

    /** Set by a screen that shows [failure] until the user dismisses it, so [retire] does not hand it on. */
    var failureOnScreen = false

    /** Set by [retire] and cleared by [resume]; read from any thread, so it is volatile. */
    @Volatile
    private var retired = false

    /** True while this owner may still publish: not retired and still the live account and runtime. */
    protected val current: Boolean
        get() = !retired && owns()

    /** True while an action still runs for the live account and runtime. */
    val unfinished: Boolean
        get() = running != null && owns()

    /**
     * Stops publishing because the screen is gone. An action already running still finishes, and a [failure] the screen
     * had no time to show is handed on.
     */
    fun retire() {
        retired = true
        val unshown = failure.takeUnless { failureOnScreen }
        failureShown()
        if (unshown != null) report(unshown)
    }

    /** Publishes again for a screen reopened while an action was [unfinished]. */
    fun resume() {
        retired = false
    }

    /** Forgets the failure once the screen has shown it. */
    fun failureShown() {
        failure = null
        failureOnScreen = false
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

    /** Runs [work] to its end in [actionScope]. A caller that is cancelled only stops waiting for it. */
    protected suspend fun outliveCaller(work: suspend () -> Unit) {
        if (actionScope == null) work() else actionScope.async { work() }.await()
    }

    /** Runs one action beyond its caller, reports any non-cancellation failure once, then refreshes if current. */
    protected suspend fun act(
        action: Action,
        run: suspend () -> Unit,
    ) = act(action, failureFor = { mapFailure(action, it) }, run = run)

    /** Runs one action beyond its caller, with a failure mapper that can capture its inputs. */
    @Suppress("TooGenericExceptionCaught") // Every non-cancellation native failure is shown to the user once.
    protected suspend fun act(
        action: Action,
        failureFor: (Throwable) -> Failure,
        run: suspend () -> Unit,
    ) = outliveCaller {
        val ran =
            runExclusive(action) {
                try {
                    run()
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Throwable) {
                    report(failureFor(error))
                }
            }
        if (ran && current) refresh()
    }

    /** Publishes [failed] to the screen, or hands it on when the screen is gone; drops it after an ownership change. */
    private fun report(failed: Failure) {
        if (!owns()) return
        if (retired) {
            onUnseenFailure(failed)
        } else {
            failureOnScreen = false
            failure = failed
        }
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
