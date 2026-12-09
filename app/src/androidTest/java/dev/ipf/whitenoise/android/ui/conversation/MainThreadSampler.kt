package dev.ipf.whitenoise.android.ui.conversation

import android.os.Looper
import android.os.SystemClock

/**
 * Samples the main thread's stack while open and summarises where it spent its time: the deepest app frame of each
 * sample (library work charged to the app code that asked for it) and the innermost frame of each sample.
 */
internal class MainThreadSampler(
    private val periodMs: Long = 2L,
) : AutoCloseable {
    private val main = Looper.getMainLooper().thread
    private val deepestApp = HashMap<String, Int>()
    private val innermost = HashMap<String, Int>()
    private val inclusiveApp = HashMap<String, Int>()
    private val inclusiveAll = HashMap<String, Int>()
    private val chains = HashMap<String, Int>()
    private val recomposed = HashMap<String, Int>()
    private val derivedReaders = HashMap<String, Int>()
    private val screenLines = HashMap<String, Int>()
    private val applyObservers = HashMap<String, Int>()
    private val drawNodes = HashMap<String, Int>()
    private var samples = 0

    @Volatile private var running = true
    private val thread =
        Thread {
            while (running) {
                val stack = main.stackTrace
                if (stack.isNotEmpty() && !stack[0].methodName.contains("nativePollOnce")) record(stack)
                SystemClock.sleep(periodMs)
            }
        }.apply {
            name = "main-sampler"
            start()
        }

    @Synchronized
    private fun record(stack: Array<StackTraceElement>) {
        samples++
        innermost.bump(stack[0].key())
        stack.firstOrNull { it.className.startsWith(APP) }?.let { deepestApp.bump(it.key()) }
        stack
            .map { "${it.className.substringAfterLast('.')}.${it.methodName}" }
            .toSet()
            .forEach { inclusiveAll.bump(it) }
        chains.bump(
            stack.take(CHAIN).joinToString(" < ") {
                "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}"
            },
        )
        recordComposition(stack)
        recordApplyAndDraw(stack)
        // The screen body is one large function; its innermost frame names the call that spent the time.
        stack
            .firstOrNull { it.className.endsWith(SCREEN_FILE) && it.methodName == SCREEN_BODY }
            ?.let { screenLines.bump("${SCREEN_BODY}:${it.lineNumber}") }
        stack
            .filter { it.className.startsWith(APP) }
            .map { "${it.className.removePrefix(APP)}.${it.methodName}" }
            .toSet()
            .forEach { inclusiveApp.bump(it) }
    }

    /** The scope each recomposition sample ran in, and the app code that read each derived state being recomputed. */
    private fun recordComposition(stack: Array<StackTraceElement>) {
        val scope = stack.indexOfFirst { it.className.endsWith("RecomposeScopeImpl") && it.methodName == "compose" }
        if (scope > 0) {
            val callee = stack[scope - 1].key()
            val app =
                (scope - 1 downTo 0)
                    .firstOrNull { stack[it].className.startsWith(APP) && stack[it].lineNumber > 0 }
                    ?.let { stack[it].key() }
            recomposed.bump("$callee => $app")
        }
        val derived = stack.indexOfLast { it.className.endsWith("DerivedSnapshotState") }
        if (derived >= 0) {
            val reader = (derived + 1 until stack.size).firstOrNull { stack[it].className.startsWith(APP) }
            derivedReaders.bump(reader?.let { stack[it].key() } ?: stack.getOrNull(derived + 1)?.key().orEmpty())
        }
    }

    /** The snapshot apply observers and draw modifier nodes that a sample was inside. */
    private fun recordApplyAndDraw(stack: Array<StackTraceElement>) {
        // Snapshot apply notifications run every observer; the frames inside name the observers that cost the time.
        val apply = stack.indexOfLast { it.methodName == "advanceGlobalSnapshot" }
        if (apply > 0) {
            applyObservers.bump(
                (apply - 1 downTo maxOf(0, apply - APPLY_DEPTH)).joinToString(" > ") {
                    "${stack[it].className.substringAfterLast('.')}.${stack[it].methodName}"
                },
            )
        }
        // Inclusive draw time per draw modifier node class, for samples inside the view draw pass.
        if (stack.any { it.methodName == "performDraw" && it.className.endsWith("ViewRootImpl") }) {
            stack
                .filter { it.methodName == "draw" && !it.className.startsWith("android.") }
                .map { it.className.substringAfterLast('.') }
                .toSet()
                .forEach { drawNodes.bump(it) }
        }
    }

    /** Stops sampling and waits for the sampler thread, so [summary] reads final counts. */
    override fun close() {
        running = false
        thread.join()
    }

    /** Busy-sample count followed by the most frequent frames, chains, recompositions and derived-state readers. */
    @Synchronized
    fun summary(top: Int = 25): List<String> =
        listOf(
            "busy_samples=$samples",
            "deepest_app=" + deepestApp.top(top),
            "innermost=" + innermost.top(top),
            "inclusive_app=" + inclusiveApp.top(top + 15),
            "inclusive_all=" + inclusiveAll.top(top * 4),
            "chains=" + chains.top(top),
            "recomposed=" + recomposed.top(top + 15),
            "derived_readers=" + derivedReaders.top(top),
            "screen_lines=" + screenLines.top(top),
            "apply_observers=" + applyObservers.top(top),
            "draw_nodes=" + drawNodes.top(top + 15),
        )

    private fun StackTraceElement.key() = "${className.removePrefix(APP)}.$methodName:$lineNumber"

    private fun HashMap<String, Int>.bump(key: String) {
        this[key] = (this[key] ?: 0) + 1
    }

    private fun HashMap<String, Int>.top(count: Int): String {
        val top = entries.sortedByDescending { it.value }.take(count)
        return top.joinToString(" | ") { "${it.value} ${it.key}" }
    }
}

private const val CHAIN = 5
private const val APPLY_DEPTH = 4
private const val APP = "dev.ipf.whitenoise.android."
private const val SCREEN_FILE = ".ui.conversation.ConversationScreenKt"
private const val SCREEN_BODY = "ConversationScreen"
