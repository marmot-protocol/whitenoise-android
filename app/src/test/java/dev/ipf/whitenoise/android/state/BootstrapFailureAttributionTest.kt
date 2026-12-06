package dev.ipf.whitenoise.android.state

import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarmotKitException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BootstrapFailureAttributionTest {
    @Test
    fun runtimeStartFailureKeepsItsCategoryAndAddsOnlyTheStableStage() {
        val nativeDetail = "database migration 75 is newer than supported migration 69"
        val runtimeFailure = MarmotKitException.Runtime(nativeDetail)
        val result = Result.failure<Unit>(runtimeFailure)
        val failure =
            assertThrows(BootstrapStageFailure::class.java) {
                result.getOrThrowAtStartupStage(BootstrapStage.RUNTIME_START)
            }

        val report =
            privacySafeErrorPresentation(
                operationCode = "APP_BOOTSTRAP",
                throwable = failure,
                appVersion = "test",
                androidVersion = "test",
                occurredAtUtc = "2026-09-16T00:00:00Z",
            ).report

        assertTrue(failure.message == "Startup failed at RUNTIME_START")
        assertTrue(report.contains("operation=APP_BOOTSTRAP"))
        assertTrue(report.contains("error=UNEXPECTED"))
        assertTrue(report.contains("detail=stage=RUNTIME_START"))
        assertFalse(report.contains(nativeDetail))
    }

    @Test
    fun runtimeStartCancellationRemainsCancellation() {
        val cancellation = CancellationException("test cancellation")

        val thrown =
            assertThrows(CancellationException::class.java) {
                Result.failure<Unit>(cancellation).getOrThrowAtStartupStage(BootstrapStage.RUNTIME_START)
            }

        assertSame(cancellation, thrown)
    }

    /** A failed native start fails bootstrap with the runtime-start stage and without the native detail. */
    @Test
    fun failedNativeStartFailsBootstrapAtTheRuntimeStartStage() =
        runBlocking {
            val nativeDetail = "private native start detail"
            val fixture =
                NotificationBootstrapTestFixture(
                    context = ApplicationProvider.getApplicationContext(),
                    onRuntimeStart = { error(nativeDetail) },
                )
            try {
                fixture.bootstrap()

                val report = (fixture.appState.phase as AppPhase.Failed).error.report
                assertTrue(report, report.contains("detail=stage=RUNTIME_START"))
                assertFalse(report.contains(nativeDetail))
            } finally {
                fixture.close()
            }
        }
}
