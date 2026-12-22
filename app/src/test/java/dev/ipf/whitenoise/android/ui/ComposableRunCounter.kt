package dev.ipf.whitenoise.android.ui

import androidx.compose.runtime.Composer
import androidx.compose.runtime.CompositionTracer
import androidx.compose.runtime.InternalComposeTracingApi

/** Counts executions of the composable whose simple name is [targetName] while [block] runs. */
internal fun countComposableRuns(
    targetName: String,
    block: () -> Unit,
): Int = composableRuns(block).count { it == targetName }

/** The simple name of every composable that executes while [block] runs, in order and with repeats. */
@OptIn(InternalComposeTracingApi::class)
internal fun composableRuns(block: () -> Unit): List<String> {
    val runs = mutableListOf<String>()
    Composer.setTracer(
        object : CompositionTracer {
            override fun isTraceInProgress() = true

            override fun traceEventStart(
                key: Int,
                dirty1: Int,
                dirty2: Int,
                info: String,
            ) {
                runs += info.substringBefore(" (").substringAfterLast('.')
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
