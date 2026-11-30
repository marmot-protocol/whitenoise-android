package dev.ipf.whitenoise.android.ui

import androidx.compose.runtime.Composer
import androidx.compose.runtime.CompositionTracer
import androidx.compose.runtime.InternalComposeTracingApi

/** Counts executions of the composable whose simple name is [targetName] while [block] runs. */
@OptIn(InternalComposeTracingApi::class)
internal fun countComposableRuns(
    targetName: String,
    block: () -> Unit,
): Int {
    var runs = 0
    Composer.setTracer(
        object : CompositionTracer {
            override fun isTraceInProgress() = true

            override fun traceEventStart(
                key: Int,
                dirty1: Int,
                dirty2: Int,
                info: String,
            ) {
                if (info.substringBefore(" (").substringAfterLast('.') == targetName) runs++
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
