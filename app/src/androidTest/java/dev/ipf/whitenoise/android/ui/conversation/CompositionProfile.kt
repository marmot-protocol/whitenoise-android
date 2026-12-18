package dev.ipf.whitenoise.android.ui.conversation

import android.os.Looper
import androidx.compose.runtime.Composer
import androidx.compose.runtime.CompositionTracer
import androidx.compose.runtime.InternalComposeTracingApi

/**
 * Counts every composable body that ran on the main thread while open (skipped calls emit no trace event) with its
 * inclusive and exclusive wall time, so a profile names exactly which scopes an update recomposed.
 */
@OptIn(InternalComposeTracingApi::class)
internal class CompositionProfile :
    CompositionTracer,
    AutoCloseable {
    private class Frame(
        val info: String,
        val started: Long,
    ) {
        var children = 0L
    }

    private val main = Looper.getMainLooper().thread
    private val stack = ArrayList<Frame>()
    private val counts = HashMap<String, Int>()
    private val inclusive = HashMap<String, Long>()
    private val exclusive = HashMap<String, Long>()

    init {
        Composer.setTracer(this)
    }

    override fun isTraceInProgress(): Boolean = Thread.currentThread() === main

    override fun traceEventStart(
        key: Int,
        dirty1: Int,
        dirty2: Int,
        info: String,
    ) {
        if (Thread.currentThread() === main) stack += Frame(info, System.nanoTime())
    }

    override fun traceEventEnd() {
        if (Thread.currentThread() !== main || stack.isEmpty()) return
        val frame = stack.removeAt(stack.lastIndex)
        val elapsed = System.nanoTime() - frame.started
        val name = frame.info.substringBefore(" (").removePrefix(APP_PREFIX) + frame.info.location()
        counts[name] = (counts[name] ?: 0) + 1
        // A function recursing into itself is charged once, at its outermost frame.
        if (stack.none { it.info == frame.info }) inclusive[name] = (inclusive[name] ?: 0L) + elapsed
        exclusive[name] = (exclusive[name] ?: 0L) + elapsed - frame.children
        stack.lastOrNull()?.let { it.children += elapsed }
    }

    /** Stops tracing; call it on the main thread so no body is still being traced when the tables are read. */
    override fun close() {
        Composer.setTracer(null)
    }

    /** The body count and the [top] scopes by inclusive and by exclusive time. */
    fun summary(top: Int = 40): List<String> =
        listOf(
            "compositions=" + counts.values.sum(),
            "inclusive=" + inclusive.top(top),
            "exclusive=" + exclusive.top(top),
        )

    private fun HashMap<String, Long>.top(count: Int) =
        entries.sortedByDescending { it.value }.take(count).joinToString(" | ") {
            "${it.value / 1_000_000}ms x${counts[it.key]} ${it.key}"
        }

    private fun String.location(): String {
        val location = substringAfter(" (", "").substringBefore(")")
        return if (location.isEmpty()) "" else "@$location"
    }
}

private const val APP_PREFIX = "dev.ipf.whitenoise.android."
