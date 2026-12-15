package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.state.TimelineMessage
import java.lang.reflect.Proxy

/**
 * A native timeline holding [rows], answering the per-agent latest session and turn reads by sender. While [failing],
 * every read throws as a native failure would. Any other native call is refused.
 */
internal class FakeAgentTimeline(
    rows: List<TimelineMessage>,
) {
    @Volatile
    var records: List<TimelineMessageRecordFfi> = rows.mapNotNull { it.projected }

    @Volatile
    var failing = false

    /** Reads refused while [failing]. */
    @Volatile
    var failures = 0
        private set

    /** A native interface backed by this timeline. */
    fun marmot(): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, args ->
            when (val name = method.name.substringBefore('-')) {
                "toString" -> "agent-timeline-fixture"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                "timelineMessages" -> page(args!![1] as TimelineMessageQueryFfi)
                else -> throw UnsupportedOperationException(name)
            }
        } as MarmotInterface

    /** The rows from the query's sender, or all of them, or a failure while [failing]. */
    private fun page(query: TimelineMessageQueryFfi): TimelinePageFfi {
        if (failing) {
            failures++
            error("native read failed")
        }
        val sender = query.sender
        val rows = records.filter { sender == null || it.sender.equals(sender, ignoreCase = true) }
        return TimelinePageFfi(rows, hasMoreBefore = false, hasMoreAfter = false)
    }
}
