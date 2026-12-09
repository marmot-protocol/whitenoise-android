package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.ExperimentalComposeRuntimeApi
import androidx.compose.runtime.RecomposeScope
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.State
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.StateObject
import androidx.compose.runtime.tooling.CompositionObserver
import androidx.compose.runtime.tooling.CompositionObserverHandle
import androidx.compose.runtime.tooling.CompositionRegistrationObserver
import androidx.compose.runtime.tooling.ObservableComposition
import androidx.compose.runtime.tooling.observe
import java.lang.reflect.Modifier
import java.util.IdentityHashMap

/**
 * Counts which state object invalidated which recompose scope while open. Scopes are named by the composable that
 * owns them and states by the field holding them in [roots], or else by the first app line that read them.
 */
@OptIn(ExperimentalComposeRuntimeApi::class)
internal class InvalidationProfile(
    recomposer: Recomposer,
    roots: Map<String, Any>,
) : AutoCloseable {
    private val lock = Any()
    private val counts = HashMap<Pair<Any, Any>, Int>()
    private val stateNames = IdentityHashMap<Any, String>()
    private val scopeNames = IdentityHashMap<Any, String>()
    private val pendingCauses = IdentityHashMap<Any, MutableList<Any>>()
    private val enters = IdentityHashMap<Any, Int>()
    private val causedEnters = ArrayList<Pair<Any, List<Any>>>()
    private val seenDerived = HashMap<Pair<Any, Any>, Any?>()
    private val handles = ArrayList<CompositionObserverHandle>()

    private val observer =
        object : CompositionObserver {
            override fun onBeginComposition(composition: ObservableComposition) = Unit

            override fun onScopeEnter(scope: RecomposeScope) {
                synchronized(lock) {
                    enters[scope] = (enters[scope] ?: 0) + 1
                    val causes = pendingCauses.remove(scope)?.map { heldOrChanged(scope, it) }
                    causedEnters += scope to (causes ?: emptyList())
                    if (scope in scopeNames) return
                }
                // The innermost app frame is the composable whose restart group just opened. A library composable
                // recomposing on its own has no app frame, so it is named by its innermost library frame instead.
                val stack = Thread.currentThread().stackTrace
                val owner = stack.firstOrNull(::isAppFrame)?.short() ?: stack.firstOrNull(::isLibraryFrame)?.library()
                synchronized(lock) { scopeNames[scope] = owner ?: "?" }
            }

            override fun onReadInScope(
                scope: RecomposeScope,
                value: Any,
            ) {
                if (isDerived(value)) {
                    val current = derivedValue(value)
                    synchronized(lock) { seenDerived[scope to value] = current }
                }
                // Claim the name before anything else runs, so no nested read of the same state re-enters here.
                val unnamed =
                    synchronized(lock) {
                        (value in stateNames && stateNames[value] == null).also { if (it) stateNames[value] = "read@?" }
                    }
                if (!unnamed) return
                // Two app frames, since the innermost is often just the getter of a state-backed property.
                val stack = Thread.currentThread().stackTrace
                val reader =
                    stack
                        .filter(::isAppFrame)
                        .take(2)
                        .joinToString(" < ") { it.short() }
                        .ifEmpty { stack.firstOrNull(::isLibraryFrame)?.library().orEmpty() }
                // A skipped scope re-reads its tracked states from the runtime alone; wait for a read from real code.
                synchronized(lock) { stateNames[value] = if (reader.isEmpty()) null else "read@$reader" }
            }

            override fun onScopeExit(scope: RecomposeScope) = Unit

            override fun onEndComposition(composition: ObservableComposition) = Unit

            override fun onScopeInvalidated(
                scope: RecomposeScope,
                value: Any?,
            ) {
                val state = value ?: EXPLICIT
                synchronized(lock) {
                    pendingCauses.getOrPut(scope, ::ArrayList) += state
                    if (state !in stateNames) stateNames[state] = null
                    val key = scope to state
                    counts[key] = (counts[key] ?: 0) + 1
                }
            }

            override fun onScopeDisposed(scope: RecomposeScope) = Unit
        }

    /**
     * A derived state whose value held since the scope last read it did not make the scope run, so it is marked held:
     * the scope ran for another reason, such as its parent recomposing.
     */
    private fun heldOrChanged(
        scope: Any,
        state: Any,
    ): Any {
        if (!isDerived(state)) return state
        val current = derivedValue(state)
        val key = scope to state
        return if (key in seenDerived && seenDerived[key] == current) Held(state) else state
    }

    private val registration =
        recomposer.observe(
            object : CompositionRegistrationObserver {
                override fun onCompositionRegistered(composition: ObservableComposition) {
                    synchronized(lock) { handles += composition.setObserver(observer) }
                }

                override fun onCompositionUnregistered(composition: ObservableComposition) = Unit
            },
        )

    init {
        stateNames[EXPLICIT] = "explicit invalidate"
        roots.forEach { (name, root) -> nameStates(name, root, depth = 2) }
    }

    private fun nameStates(
        path: String,
        holder: Any,
        depth: Int,
    ) {
        var type: Class<*>? = holder.javaClass
        while (type != null && type != Any::class.java) {
            // A field typed by a class the shrinker removed makes the whole listing throw.
            runCatching { type.declaredFields }.getOrDefault(emptyArray()).forEach { field ->
                if (Modifier.isStatic(field.modifiers)) return@forEach
                val value =
                    runCatching {
                        field.isAccessible = true
                        field.get(holder)
                    }.getOrNull() ?: return@forEach
                val name = "$path.${field.name.removeSuffix("\$delegate")}"
                if (value is StateObject) {
                    stateNames.putIfAbsent(value, name)
                } else if (depth > 0 && value.javaClass.name.startsWith(APP_PACKAGE)) {
                    nameStates(name, value, depth - 1)
                }
            }
            type = type.superclass
        }
    }

    override fun close() {
        registration.dispose()
        synchronized(lock) { handles.forEach { it.dispose() } }
    }

    /**
     * The [top] scope and state pairs by invalidation count, the composables that ran most often, and what was
     * pending each time a scope ran. A conditional derived invalidation whose value held never runs its scope.
     */
    fun summary(top: Int = 80): List<String> =
        synchronized(lock) {
            val rows =
                counts.entries.sortedByDescending { it.value }.take(top).joinToString(" | ") { (key, count) ->
                    "$count ${scopeNames[key.first] ?: "?"} <= ${stateNames[key.second] ?: "?"} ${key.second.kind()}"
                }
            val entered =
                enters.entries
                    .groupingBy { scopeNames[it.key] ?: "?" }
                    .fold(0) { total, entry -> total + entry.value }
            val causes =
                causedEnters
                    .groupingBy { (scope, states) ->
                        val pending = states.map(::describe).distinct().sorted()
                        "${scopeNames[scope] ?: "?"} <= ${pending.ifEmpty { listOf("first or parent") }}"
                    }.eachCount()
            listOf(
                "invalidations=${counts.values.sum()}",
                "pairs=$rows",
                "entered=" + entered.top(top),
                "causes=" + causes.top(top),
            )
        }

    private fun describe(state: Any): String {
        if (state is Held) return "held ${describe(state.state)}"
        return "${stateNames[state] ?: "?"} ${state.kind()}"
    }

    private fun Map<String, Int>.top(top: Int): String {
        val sorted = entries.sortedByDescending { it.value }
        return sorted.take(top).joinToString(" | ") { "${it.value} ${it.key}" }
    }

    private fun StackTraceElement.short() = "${className.removePrefix(APP)}.$methodName:$lineNumber"

    private fun StackTraceElement.library() = "lib:${className.substringAfterLast('.')}.$methodName:$lineNumber"

    private fun Any.kind(): String =
        when (this) {
            is State<*> -> "${javaClass.simpleName}<${runCatching { value?.javaClass?.simpleName }.getOrNull()}>"
            else -> javaClass.simpleName
        }
}

/** An app frame outside this profiler, which sits on every stack it captures. */
private fun isAppFrame(frame: StackTraceElement): Boolean {
    val name = frame.className
    return name.startsWith(APP) && !name.contains("InvalidationProfile")
}

/** A frame of library UI code, outside the runtime that drives every recomposition and the platform beneath it. */
private fun isLibraryFrame(frame: StackTraceElement) =
    frame.className.startsWith("androidx.") &&
        !frame.className.startsWith("androidx.compose.runtime.") &&
        !frame.className.startsWith("androidx.collection.") &&
        !frame.className.startsWith("androidx.compose.ui.platform.AndroidUi") &&
        !frame.className.contains("InvalidationProfile")

// Compose keeps its derived state type internal, so it is recognised by its class name.
private fun isDerived(state: Any) = state is State<*> && state.javaClass.simpleName == "DerivedSnapshotState"

private fun derivedValue(state: Any): Any? = Snapshot.withoutReadObservation { (state as State<*>).value }

/** A pending derived state whose value had not changed when its scope ran. */
private class Held(
    val state: Any,
)

private val EXPLICIT = Any()
private const val APP_PACKAGE = "dev.ipf.whitenoise.android."
private const val APP = "dev.ipf.whitenoise.android.ui."
