package dev.ipf.whitenoise.android.ui

import androidx.compose.runtime.Composer
import androidx.compose.runtime.CompositionTracer
import androidx.compose.runtime.InternalComposeTracingApi

/** Counts executions of the composable whose simple name is [targetName] while [block] runs. */
internal fun countComposableRuns(
    targetName: String,
    block: () -> Unit,
): Int = countComposableRuns(setOf(targetName), block).getValue(targetName)

/** Counts each requested composable by simple name during the same execution of [block]. */
@OptIn(InternalComposeTracingApi::class)
internal fun countComposableRuns(
    targetNames: Set<String>,
    block: () -> Unit,
): Map<String, Int> {
    val runs = targetNames.associateWith { 0 }.toMutableMap()
    Composer.setTracer(
        object : CompositionTracer {
            override fun isTraceInProgress() = true

            override fun traceEventStart(
                key: Int,
                dirty1: Int,
                dirty2: Int,
                info: String,
            ) {
                val name = info.substringBefore(" (").substringAfterLast('.')
                val count = runs[name] ?: return
                runs[name] = count + 1
            }

            override fun traceEventEnd() = Unit
        },
    )
    try {
        block()
    } finally {
        Composer.setTracer(null)
    }
    return runs
}
