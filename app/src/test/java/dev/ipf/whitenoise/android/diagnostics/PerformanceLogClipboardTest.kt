package dev.ipf.whitenoise.android.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PerformanceLogClipboardTest {
    /** A full session of maximum-length lines copies only its newest lines, within one clip's byte budget. */
    @Test
    fun fullSessionOfLongestLinesStaysWithinTheClipboardBudget() {
        val lines =
            List(PerformanceDiagnosticEmitter.SESSION_EVENT_LIMIT) { index ->
                "schema=2 op=interaction count=$index ".padEnd(MAX_LINE_LENGTH, 'x')
            }

        val copied = performanceClipboardText(lines)!!

        assertTrue(copied.encodeToByteArray().size <= PERFORMANCE_CLIPBOARD_BYTE_LIMIT)
        val copiedLines = copied.lines()
        val omitted = lines.size - (copiedLines.size - 1)
        assertEquals(
            "schema=2 phase=events_dropped result=dropped layer=android count=$omitted",
            copiedLines.first(),
        )
        assertEquals(lines.takeLast(copiedLines.size - 1), copiedLines.drop(1))
    }

    /** A log that fits is copied whole and unmarked; an empty one copies nothing. */
    @Test
    fun smallLogIsCopiedWholeAndEmptyLogIsNotCopied() {
        val lines = listOf("schema=2 op=app_start phase=accepted", "schema=2 op=app_start phase=ready")

        assertEquals(lines.joinToString("\n"), performanceClipboardText(lines))
        assertNull(performanceClipboardText(emptyList()))
    }

    private companion object {
        // The file store's per-line bound.
        const val MAX_LINE_LENGTH = 512
    }
}
