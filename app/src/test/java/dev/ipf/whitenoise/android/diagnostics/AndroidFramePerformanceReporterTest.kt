package dev.ipf.whitenoise.android.diagnostics

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidFramePerformanceReporterTest {
    /** Verifies Android frame buckets map to non-overlapping shared host stages. */
    @Test
    fun frameworkBucketsMapToSharedStagesWithoutDoubleCounting() {
        val sample =
            androidFramePerformanceSample(
                inputNanos = 1_200_000L,
                animationNanos = 2_100_000L,
                layoutNanos = 4_900_000L,
                drawNanos = 5_000_000L,
                syncNanos = 2_000_000L,
                commandIssueNanos = 3_000_000L,
                swapBuffersNanos = 6_800_000L,
            )

        assertEquals(
            AndroidFramePerformanceSample(updateMs = 3L, layoutMs = 4L, drawMs = 10L, presentMs = 6L),
            sample,
        )
    }

    /** Verifies unsupported framework metrics remain unavailable instead of becoming zero successes. */
    @Test
    fun unsupportedFrameworkBucketsRemainUnavailable() {
        val sample =
            androidFramePerformanceSample(
                inputNanos = -1L,
                animationNanos = -1L,
                layoutNanos = -1L,
                drawNanos = -1L,
                syncNanos = -1L,
                commandIssueNanos = -1L,
                swapBuffersNanos = -1L,
            )

        assertEquals(AndroidFramePerformanceSample(null, null, null, null), sample)
    }

    /** Verifies one incomplete aggregate does not suppress other complete frame stages. */
    @Test
    fun incompleteCombinedStageIsUnavailableWithoutDiscardingCompleteStages() {
        val sample =
            androidFramePerformanceSample(
                inputNanos = 2_000_000L,
                animationNanos = -1L,
                layoutNanos = 3_000_000L,
                drawNanos = 4_000_000L,
                syncNanos = -1L,
                commandIssueNanos = 1_000_000L,
                swapBuffersNanos = 5_000_000L,
            )

        assertEquals(AndroidFramePerformanceSample(null, 3L, null, 5L), sample)
    }

    /** Verifies queued callbacks cannot outlive their Activity token or first runtime owner. */
    @Test
    fun queuedCallbacksStayBoundToTheirLifetimeAndFirstOwner() {
        var currentOwner: String? = null
        val observed = mutableListOf<String>()
        val guard =
            FramePerformanceCallbackGuard(
                captureOwner = { currentOwner },
                isCurrent = { it == currentOwner },
            )

        assertEquals(false, guard.runIfCurrent { observed += it })
        currentOwner = "first"
        assertEquals(true, guard.runIfCurrent { observed += it })
        currentOwner = "replacement"
        assertEquals(false, guard.runIfCurrent { observed += it })
        guard.invalidate()
        currentOwner = "first"
        assertEquals(false, guard.runIfCurrent { observed += it })

        assertEquals(listOf("first"), observed)
    }

    /** Frame samples always reach MDK's local performance snapshot even when usage sharing is off. */
    @Test
    fun mainActivityNeverGatesHostPerformanceOnUsageSharing() {
        val body =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/MainActivity.kt")
                .functionBody("startFramePerformanceReporter")
        assertTrue("MainActivity must record host frame performance", "recordHostPerformance(" in body)
        assertFalse("host performance must not be gated on usage-sharing consent", "diagnostics.granted" in body)
    }
}
