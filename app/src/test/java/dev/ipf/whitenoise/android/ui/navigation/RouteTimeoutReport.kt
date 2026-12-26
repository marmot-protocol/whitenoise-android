package dev.ipf.whitenoise.android.ui.navigation

import android.os.Looper
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.accountWipeCleanupMutex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import org.robolectric.Shadows.shadowOf
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.jvm.internal.CoroutineStackFrame

/**
 * Explains a route wait that ran out: which native calls the route made, and where its unfinished work is
 * suspended or blocked. Nothing here runs app code, so recording cannot change the order under test.
 */
internal class RouteTimeoutReport {
    private val startedNanos = System.nanoTime()
    private val calls = ConcurrentLinkedQueue<String>()

    /** Wraps a fake native client so that each call's start, end, thread and error is kept for the report. */
    fun recording(marmot: MarmotInterface): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, arguments ->
            if (method.name == "equals") return@newProxyInstance proxy === arguments?.firstOrNull()
            val label = "${method.name}(${arguments?.firstOrNull() as? String ?: ""}) on ${Thread.currentThread().name}"
            calls += "${elapsedMillis()}ms start $label"
            try {
                method.invoke(marmot, *arguments.orEmpty()).also { calls += "${elapsedMillis()}ms end $label" }
            } catch (failure: InvocationTargetException) {
                calls += "${elapsedMillis()}ms threw $label: ${failure.targetException}"
                throw failure.targetException
            }
        } as MarmotInterface

    /** Describes the app's state now. Call it on the main thread, before any of the [gate]'s latches is released. */
    fun describe(
        appState: WhiteNoiseAppState,
        gate: Any,
    ): String =
        buildString {
            appendLine("after ${elapsedMillis()}ms: activeAccount=${appState.activeAccountRef}")
            appendLine("latches still closed: ${closedLatches(gate)}")
            appendLine("account wipe cleanup locked: ${accountWipeCleanupMutex.isLocked}")
            appendLine("main looper idle: ${shadowOf(Looper.getMainLooper()).isIdle}")
            appendLine("unfinished app work:")
            runCatching { appendSuspendedWork(appState) }.onFailure { appendLine("  stopped early: $it") }
            appendLine("threads running app code:")
            append(threadsInAppCode())
            appendLine("native calls:")
            calls.forEach { appendLine("  $it") }
        }

    /** Milliseconds since the fixture was built, so calls can be placed on one timeline. */
    private fun elapsedMillis() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos)
}

/** Names the gate latches that have not opened yet. */
private fun closedLatches(gate: Any): List<String> =
    gate.javaClass.declaredFields
        .filter { it.type == CountDownLatch::class.java }
        .filter { (gate.readField(it.name) as CountDownLatch).count > 0L }
        .map { it.name }

/** Lists each unfinished coroutine of the app's process scope with the calls it is suspended in. */
private fun StringBuilder.appendSuspendedWork(appState: WhiteNoiseAppState) {
    val scope = appState.readField("mutationsScope") as CoroutineScope
    appendJob(scope.coroutineContext[Job] as Any, depth = 1)
}

/** Job.children omits a coroutine's own suspension point, so this reads the job's node list instead. */
private fun StringBuilder.appendJob(
    job: Any,
    depth: Int,
) {
    val indent = "  ".repeat(depth)
    appendLine("$indent$job")
    // A withContext or coroutineScope block keeps the caller that is waiting for it here.
    if (job.hasField("uCont")) appendFrames(job.readField("uCont"), "$indent  called ")
    jobNodes(job).forEach { node ->
        when (node.javaClass.simpleName) {
            "ChildHandleNode" -> appendJob(requireNotNull(node.readField("childJob")), depth + 1)
            "ChildContinuation" -> appendFrames(node.readField("child")?.readField("delegate"), "$indent  waits ")
        }
    }
}

/** Prints the suspended calls behind one continuation, innermost first. */
private fun StringBuilder.appendFrames(
    continuation: Any?,
    prefix: String,
) = generateSequence(continuation as? CoroutineStackFrame) { it.callerFrame }
    .mapNotNull { it.getStackTraceElement() }
    .forEach { appendLine("${prefix}at $it") }

/** Returns the completion nodes of one job: none, one bare node, or a circular list behind a head. */
private fun jobNodes(job: Any): List<Any> {
    val state = job.readField("_state\$volatile") ?: return emptyList()
    if (state.javaClass.simpleName.startsWith("Child")) return listOf(state)
    val head = if (state.hasField("list")) state.readField("list") else state
    if (head == null || !head.hasField("_next\$volatile")) return emptyList()
    return generateSequence(nextNode(head)) { nextNode(it) }.takeWhile { it !== head }.toList()
}

/** Follows one list link. A node whose child has just finished holds its successor in a Removed wrapper. */
private fun nextNode(node: Any): Any? {
    val next = node.readField("_next\$volatile")
    return if (next?.javaClass?.simpleName == "Removed") next.readField("ref") else next
}

/** Prints each other thread with app or test code on its stack, which leaves out workers that wait for a task. */
private fun threadsInAppCode(): String =
    buildString {
        Thread
            .getAllStackTraces()
            .filter { (thread, _) -> thread !== Thread.currentThread() }
            .filter { (_, stack) -> stack.any { it.className.startsWith(APP_PACKAGE) } }
            .forEach { (thread, stack) ->
                appendLine("  ${thread.name} ${thread.state}")
                stack.take(MAX_FRAMES).forEach { appendLine("    at $it") }
            }
    }

/** Finds a declared field on this object's class or any superclass. */
private fun Any.field(name: String) =
    generateSequence<Class<*>>(javaClass) { it.superclass }
        .flatMap { it.declaredFields.asSequence() }
        .firstOrNull { it.name == name }

private fun Any.hasField(name: String) = field(name) != null

/** Reads a private field, naming the class when a dependency update has renamed it. */
private fun Any.readField(name: String): Any? {
    val field = requireNotNull(field(name)) { "no field $name in ${javaClass.name}" }
    field.isAccessible = true
    return field.get(this)
}

private const val APP_PACKAGE = "dev.ipf.whitenoise"
private const val MAX_FRAMES = 25
