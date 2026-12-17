package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/** Dispatches [block] against the live native runtime on [dispatcher]. */
internal suspend fun <T> WhiteNoiseAppState.dispatchMarmot(
    dispatcher: CoroutineDispatcher,
    block: suspend MarmotInterface.() -> T,
): T = withContext(dispatcher) { marmot().block() }

/** Dispatches [block] against the live native runtime on [WhiteNoiseAppState.marmotTransferDispatcher]. */
internal suspend fun <T> WhiteNoiseAppState.runMarmotTransfer(block: suspend MarmotInterface.() -> T): T =
    withContext(marmotTransferDispatcher) {
        marmot().block()
    }

/** Measures one bridge attempt on [dispatcher] only if it began under the current analytics permission. */
internal suspend fun <T> WhiteNoiseAppState.dispatchMarmot(
    dispatcher: CoroutineDispatcher,
    traceSection: String,
    block: suspend MarmotInterface.() -> T,
): T {
    val ticket = diagnostics.observations.ticket()
    return withContext(dispatcher) {
        val runtime = marmot()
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
