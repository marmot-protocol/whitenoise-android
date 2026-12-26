package dev.ipf.whitenoise.android.ui.chats

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher

/**
 * The threads behind [Dispatchers.Default] and [Dispatchers.IO]. The app computes its lists, calls MDK and downloads
 * pictures there, so a test that asks this pool knows of work that no fixture can count.
 */
internal object CoroutinePool {
    private val threads =
        Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
    private val threadTime =
        Class.forName("java.lang.management.ThreadMXBean").getMethod("getThreadCpuTime", Long::class.java)
    private val report =
        Regex("""global CPU queue size = (\d+), .*blocking tasks = (\d+), CPUs acquired = (\d+)""")

    /**
     * How many tasks are queued or running. A task leaves the queue only for a thread that already counts as taken, so
     * the queue has to be read before the threads. The other way round, a task could move from one to the other unseen.
     */
    fun tasks(): Int {
        val (queued) = read()
        val (_, blocking, computing) = read()
        return queued + blocking + computing
    }

    /**
     * The processor time its threads have used, in nanoseconds. It stands still only while they run nothing, so it also
     * tells of a task that began and ended between two looks at [tasks].
     */
    fun timeUsed(): Long =
        Thread
            .getAllStackTraces()
            .keys
            .filter { it.name.startsWith("DefaultDispatcher-worker") }
            .sumOf(::timeOf)

    /** The processor time of [thread], which the JVM knows and the Android platform does not declare. */
    private fun timeOf(thread: Thread): Long = threadTime.invoke(threads, thread.id) as Long

    /** What the pool says about itself, as the tasks in its queue, the blocking ones and the threads that compute. */
    private fun read(): List<Int> {
        val text = (Dispatchers.Default as ExecutorCoroutineDispatcher).executor.toString()
        val numbers = checkNotNull(report.find(text)) { "the coroutine library describes its pool in a new way: $text" }
        return numbers.groupValues.drop(1).map(String::toInt)
    }
}
