package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Marks the retry that follows recorded acknowledgements and binds it to their runtime. */
internal class AdmittedGroupChange(
    val runtime: MarmotInterface?,
) : AbstractCoroutineContextElement(AdmittedGroupChangeKey)

private object AdmittedGroupChangeKey : CoroutineContext.Key<AdmittedGroupChange>

/**
 * True inside the retry of a change whose acknowledgements MDK has just recorded. That retry must reach its native
 * command: MDK keeps an acknowledgement until an attempt spends it, so a change that bailed out on its own ownership
 * guard here would leave the user's consent for some later, different change. Whether the change still applies was
 * settled before acknowledging.
 */
internal suspend fun isAdmittedGroupChange(): Boolean = currentCoroutineContext()[AdmittedGroupChangeKey] != null

/** An acknowledged retry must use the runtime that recorded its acknowledgements. */
internal suspend fun MarmotInterface.requireAdmittedGroupChangeRuntime(): MarmotInterface {
    val expected = currentCoroutineContext()[AdmittedGroupChangeKey]?.runtime
    if (expected != null && this !== expected) throw CancellationException("Group change runtime was replaced")
    return this
}

/** Dispatches [block] against the live native runtime on [dispatcher]. */
internal suspend fun <T> WhiteNoiseAppState.dispatchMarmot(
    dispatcher: CoroutineDispatcher,
    block: suspend MarmotInterface.() -> T,
): T = withContext(dispatcher) { marmot().requireAdmittedGroupChangeRuntime().block() }

/** Measures one bridge attempt on [dispatcher] only if it began under the current analytics permission. */
internal suspend fun <T> WhiteNoiseAppState.dispatchMarmot(
    dispatcher: CoroutineDispatcher,
    traceSection: String,
    block: suspend MarmotInterface.() -> T,
): T {
    val ticket = diagnostics.observations.ticket()
    return withContext(dispatcher) {
        val runtime = marmot().requireAdmittedGroupChangeRuntime()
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
