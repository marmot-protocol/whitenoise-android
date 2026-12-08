package dev.ipf.whitenoise.android.formal

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import java.util.zip.GZIPInputStream

/** One model transition between two points where the code is suspended. */
internal class ModelEdge(
    val from: Int,
    val action: String,
    val parameter: Any?,
    val to: Int,
)

/**
 * A TLA+ model's state graph as `formal/tlc_support.py` exports it: only the states where the code is suspended,
 * with the variables the replay can observe. [isEnd] marks the states a replay may stop in.
 */
internal class ModelGraph(
    val constants: JSONObject,
    private val fields: List<String>,
    private val states: JSONArray,
    val initial: List<Int>,
    val edges: List<ModelEdge>,
    isEnd: (Map<String, Any>) -> Boolean,
) {
    private val outgoing = edges.indices.groupBy { edges[it].from }
    private val reachedBy = HashMap<Int, Int>()
    private val towardsEnd = HashMap<Int, Int>()
    private val ends = (0 until states.length()).filter { isEnd(state(it)) }.toHashSet()

    init {
        val queue = ArrayDeque(initial)
        val seen = initial.toHashSet()
        while (queue.isNotEmpty()) {
            val state = queue.removeFirst()
            outgoing[state].orEmpty().forEach { edge ->
                if (seen.add(edges[edge].to)) {
                    reachedBy[edges[edge].to] = edge
                    queue.addLast(edges[edge].to)
                }
            }
        }
        val incoming = edges.indices.groupBy { edges[it].to }
        val backwards = ArrayDeque(ends)
        val reached = ends.toHashSet()
        while (backwards.isNotEmpty()) {
            val state = backwards.removeFirst()
            incoming[state].orEmpty().forEach { edge ->
                if (reached.add(edges[edge].from)) {
                    towardsEnd[edges[edge].from] = edge
                    backwards.addLast(edges[edge].from)
                }
            }
        }
    }

    fun state(index: Int): Map<String, Any> {
        val row = states.getJSONArray(index)
        return fields.indices.associate { fields[it] to plain(row.get(it)) }
    }

    /** The shortest run from an initial state to [state]. */
    fun prefix(state: Int): List<Int> {
        val path = generateSequence(reachedBy[state]) { reachedBy[edges[it].from] }
        return path.toList().reversed()
    }

    /** A shortest run from [from] to an end state. */
    fun continuation(from: Int): List<Int> =
        generateSequence(towardsEnd[from]) { towardsEnd[edges[it].to] }.toList().also {
            val end = if (it.isEmpty()) from else edges[it.last()].to
            check(end in ends) { "no run from ${state(from)} ends" }
        }

    /**
     * Replays every edge through a shortest prefix and continuation, skipping edges an earlier run covered, and
     * returns how many runs it took.
     */
    fun replayEveryEdge(replay: (List<Int>) -> Unit): Int {
        val covered = BooleanArray(edges.size)
        var runs = 0
        for (edge in edges.indices) {
            if (covered[edge]) continue
            val path = prefix(edges[edge].from) + edge + continuation(edges[edge].to)
            replay(path)
            path.forEach { covered[it] = true }
            runs++
        }
        assertTrue("every transition replayed", covered.all { it })
        return runs
    }

    companion object {
        fun load(
            resource: String,
            isEnd: (Map<String, Any>) -> Boolean,
        ): ModelGraph {
            val stream = checkNotNull(ModelGraph::class.java.getResourceAsStream(resource)) { "missing $resource" }
            val json = JSONObject(GZIPInputStream(stream).bufferedReader().use { it.readText() })
            val fields = json.getJSONArray("fields").let { a -> List(a.length()) { a.getString(it) } }
            val initial = json.getJSONArray("initial").let { a -> List(a.length()) { a.getInt(it) } }
            val edges =
                json.getJSONArray("edges").let { a ->
                    List(a.length()) {
                        val edge = a.getJSONArray(it)
                        val parameter = edge.get(2).takeUnless { p -> p == JSONObject.NULL }
                        ModelEdge(edge.getInt(0), edge.getString(1), parameter, edge.getInt(3))
                    }
                }
            val states = json.getJSONArray("states")
            return ModelGraph(json.getJSONObject("constants"), fields, states, initial, edges, isEnd)
        }

        private fun plain(value: Any): Any {
            if (value !is JSONArray) return value
            return List(value.length()) { plain(value.get(it)) }
        }
    }
}

/** Fails with the differing variables and the run so far when the code's projection leaves the model. */
internal fun assertFollowsModel(
    expected: Map<String, Any>,
    actual: Map<String, Any>,
    trace: List<String>,
    what: String,
) {
    if (expected != actual) {
        val differs = expected.keys.filter { expected[it] != actual[it] }.associateWith { actual[it] }
        fail("$what left the model at $differs\n" + trace.joinToString("\n"))
    }
}
