package dev.ipf.whitenoise.android.diagnostics

/**
 * Largest performance log copy, in UTF-8 bytes. A full 4096-event session is about 1.4 MB, past the roughly 1 MB
 * binder transaction one clip travels in, which would show Not copied instead.
 */
internal const val PERFORMANCE_CLIPBOARD_BYTE_LIMIT = 256 * 1024

private const val TRUNCATION_MARKER_RESERVE_BYTES = 128

/**
 * Joins the newest [lines] that fit in [byteLimit] UTF-8 bytes, or returns null when there are none. When older
 * lines do not fit, the text starts with a closed-schema `events_dropped` line whose `count=` is how many were left
 * out; the ZIP export still carries every line.
 */
internal fun performanceClipboardText(
    lines: List<String>,
    byteLimit: Int = PERFORMANCE_CLIPBOARD_BYTE_LIMIT,
): String? {
    if (lines.isEmpty()) return null
    val sizes = lines.map { it.encodeToByteArray().size + 1 }
    var first = lines.size
    var bytes = if (sizes.sum() <= byteLimit) 0 else TRUNCATION_MARKER_RESERVE_BYTES
    while (first > 0 && bytes + sizes[first - 1] <= byteLimit) {
        first -= 1
        bytes += sizes[first]
    }
    val kept = lines.subList(first, lines.size)
    val marker =
        "schema=2 phase=${PerformancePhase.EVENTS_DROPPED.wireName} result=${PerformanceResult.DROPPED.wireName} " +
            "layer=${PerformanceLayer.ANDROID.wireName} count=$first"
    return (if (first == 0) kept else listOf(marker) + kept).joinToString("\n")
}
