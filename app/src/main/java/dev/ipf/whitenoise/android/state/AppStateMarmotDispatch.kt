package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

/**
 * True inside the retry of a change whose acknowledgements MDK has just recorded. That retry must reach its native
 * command: MDK keeps an acknowledgement until an attempt spends it, so a change that bailed out on its own ownership
 * guard here would leave the user's consent for some later, different change. Whether the change still applies was
 * settled before acknowledging.
 */
internal suspend fun isAdmittedGroupChange(): Boolean = currentCoroutineContext()[AdmittedGroupChange] != null

/** An acknowledged retry must use the runtime that recorded its acknowledgements. */
internal suspend fun MarmotInterface.requireAdmittedGroupChangeRuntime(): MarmotInterface {
    val expected = currentCoroutineContext()[AdmittedGroupChange]?.runtime
    if (expected != null && this !== expected) throw CancellationException("Group change runtime was replaced")
    return this
}

/** Dispatches [block] against the live native runtime on [dispatcher]. */
internal suspend fun <T> WhiteNoiseAppState.dispatchMarmot(
    dispatcher: CoroutineDispatcher,
    block: suspend MarmotInterface.() -> T,
): T = withContext(dispatcher) { marmot().requireAdmittedGroupChangeRuntime().block() }

/** Checks operation ownership on IO before measuring the native call. */
internal suspend fun <T> WhiteNoiseAppState.marmotIo(
    traceSection: String,
    beforeTrace: () -> Unit,
    block: suspend MarmotInterface.() -> T,
): T = dispatchMarmot(marmotIoDispatcher, traceSection, block, beforeTrace)

/** Measures one bridge attempt on [dispatcher] only if it began under the current analytics permission. */
internal suspend fun <T> WhiteNoiseAppState.dispatchMarmot(
    dispatcher: CoroutineDispatcher,
    traceSection: String,
    block: suspend MarmotInterface.() -> T,
    beforeTrace: (() -> Unit)? = null,
): T {
    val ticket = diagnostics.observations.ticket()
    return withContext(dispatcher) {
        val runtime = marmot().requireAdmittedGroupChangeRuntime()
        beforeTrace?.invoke()
        marmotBridgeTracer.trace(
            traceSection,
            recordTiming = { name, durationMs, outcome ->
                diagnostics.observations.record(ticket) {
                    runtime.recordHostTiming(name, durationMs.toULong(), outcome)
                }
            },
        ) { runtime.block() }
    }
}
