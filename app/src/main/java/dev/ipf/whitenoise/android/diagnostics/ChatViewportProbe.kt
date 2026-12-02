package dev.ipf.whitenoise.android.diagnostics

import android.os.SystemClock
import dev.ipf.whitenoise.android.BuildConfig
import org.json.JSONObject

/** Temporary staging capture of layout, paint and input geometry. Only enabled by the local diagnostics toggle. */
internal object ChatViewportProbe {
    const val EXPORT_NAME = "chat-viewport-geometry.jsonl"
    private const val MAX_RECORDS = 768
    private const val MAX_GEOMETRY_CHARS = 280
    private val last = mutableMapOf<String, String>()
    private val records = ArrayDeque<String>()

    fun active(): Boolean = BuildConfig.STARTUP_DIAGNOSTICS_ENABLED && PerformanceDiagnostics.isActive()

    fun record(
        kind: String,
        always: Boolean = false,
        geometry: () -> String,
    ) {
        if (!active()) return
        val value = geometry().take(MAX_GEOMETRY_CHARS)
        synchronized(records) {
            if (!always && last.put(kind, value) == value) return
            if (records.size == MAX_RECORDS) records.removeFirst()
            records.addLast("${SystemClock.elapsedRealtime()} $kind $value")
        }
    }

    fun export(): Map<String, ByteArray> =
        synchronized(records) {
            if (records.isEmpty()) return emptyMap()
            val lines = records.joinToString(separator = "\n", postfix = "\n") { line ->
                JSONObject().put("geometry", line).toString()
            }
            mapOf(EXPORT_NAME to lines.encodeToByteArray())
        }

    fun clear(): Boolean =
        synchronized(records) {
            val hadRecords = records.isNotEmpty()
            records.clear()
            last.clear()
            hadRecords
        }
}
