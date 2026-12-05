package dev.ipf.whitenoise.android

import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ErrorPresentation
import dev.ipf.whitenoise.android.state.awaitBootstrapAttempt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BootstrapSplashHandoffTest {
    /** The system splash yields quickly to the branded Compose loading surface. */
    @Test
    fun systemSplashHandsSlowBootstrapToComposePromptly() {
        assertTrue(shouldRetainSystemSplash(AppPhase.Bootstrapping, MAX_RETAINED_SYSTEM_SPLASH_MILLIS - 1L))
        assertFalse(shouldRetainSystemSplash(AppPhase.Bootstrapping, MAX_RETAINED_SYSTEM_SPLASH_MILLIS))
        assertTrue(MAX_RETAINED_SYSTEM_SPLASH_MILLIS <= 300L)
    }

    /** A share launch never hands off to the ordinary startup surface or an unseeded picker. */
    @Test
    fun pendingShareKeepsSystemSplashUntilItsLocalPickerFrameIsReady() {
        assertTrue(
            shouldRetainSystemSplash(
                phase = AppPhase.Bootstrapping,
                elapsedMs = MAX_RETAINED_SYSTEM_SPLASH_MILLIS * 4,
                pendingShareFirstFrameReady = false,
            ),
        )
        assertTrue(
            shouldRetainSystemSplash(
                phase = AppPhase.Ready,
                elapsedMs = MAX_RETAINED_SYSTEM_SPLASH_MILLIS * 4,
                firstUsefulFrameReady = true,
                pendingShareFirstFrameReady = false,
            ),
        )
        assertFalse(
            shouldRetainSystemSplash(
                phase = AppPhase.Ready,
                elapsedMs = MAX_RETAINED_SYSTEM_SPLASH_MILLIS * 4,
                firstUsefulFrameReady = true,
                pendingShareFirstFrameReady = true,
            ),
        )
    }

    /** Account setup and recovery remain explicit surfaces rather than frozen share splashes. */
    @Test
    fun pendingShareDoesNotHideOnboardingOrFailureBehindSystemSplash() {
        val failure = AppPhase.Failed(ErrorPresentation(AppText.Plain("safe"), "operation=TEST"))

        assertFalse(
            shouldRetainSystemSplash(
                phase = AppPhase.Onboarding,
                elapsedMs = 0L,
                pendingShareFirstFrameReady = false,
            ),
        )
        assertFalse(
            shouldRetainSystemSplash(
                phase = failure,
                elapsedMs = 0L,
                pendingShareFirstFrameReady = false,
            ),
        )
    }

    /** The splash waits on bootstrap, so the first composition must not delay its start. */
    @Test
    fun bootstrapStartsBeforeTheFirstComposition() {
        val onCreate =
            mainActivitySource()
                .substringAfter("override fun onCreate(savedInstanceState: Bundle?)")
                .substringBefore("\n    }\n")
        val bootstrapIndex = onCreate.indexOf("appState.bootstrap()")
        val amberIndex = onCreate.indexOf("registerAmberSignerLauncher()")

        assertTrue("onCreate must start bootstrap", bootstrapIndex >= 0)
        assertTrue("bootstrap may need the Amber launcher", amberIndex in 0 until bootstrapIndex)
        assertTrue(bootstrapIndex < onCreate.indexOf("installComposeContent()"))
    }

    @Test
    fun splashDeadlineStartsBeforeActivityAndApplicationSetup() {
        val source = mainActivitySource()
        val onCreate = source.substringAfter("override fun onCreate(savedInstanceState: Bundle?)")

        assertTrue(onCreate.indexOf("splashInstalledAtMs = SystemClock.elapsedRealtime()") >= 0)
        assertTrue(
            onCreate.indexOf("splashInstalledAtMs = SystemClock.elapsedRealtime()") <
                onCreate.indexOf("super.onCreate(savedInstanceState)"),
        )
    }

    @Test
    fun releasedSplashRecordsTheComposeHandoff() {
        val source = mainActivitySource()
        val handoff = source.substringAfter("private fun holdSplashThroughBootstrap(")

        val recordHandoffIndex = handoff.indexOf("appState.recordStartupSystemSplashHandoff()")
        val schedulePeriodicWorkIndex = handoff.indexOf("schedulePeriodicWorkAfterFirstFrame()")
        val returnRetainIndex = handoff.indexOf("retain\n")

        assertTrue(handoff.contains("if (!retain) {"))
        assertTrue(recordHandoffIndex >= 0)
        assertTrue(schedulePeriodicWorkIndex > recordHandoffIndex)
        assertTrue(returnRetainIndex > schedulePeriodicWorkIndex)
    }

    @Test
    fun periodicWorkIsPostedToTheAnimationStepAfterSplashRelease() {
        val source = mainActivitySource()
        val scheduling = source.substringAfter("private fun schedulePeriodicWorkAfterFirstFrame()")

        val postAnimationIndex = scheduling.indexOf("window.decorView.postOnAnimation")
        val schedulePeriodicWorkIndex =
            scheduling.indexOf("(application as WhiteNoiseApplication).ensurePeriodicWorkScheduled()")

        assertTrue(postAnimationIndex >= 0)
        assertTrue(schedulePeriodicWorkIndex > postAnimationIndex)
    }

    @Test
    fun startupMarkersUseTheOptInTypedPerformanceEmitter() {
        val source = performanceTraceSource()
        val startupTiming = startupPerformanceSource()

        assertTrue(startupTiming.contains("PerformanceDiagnostics.record("))
        assertTrue(source.contains("startupPerformance.record(PerformancePhase.SYSTEM_SPLASH_HANDOFF"))
        assertTrue(source.contains("startupPerformance.record(PerformancePhase.FIRST_LOCAL_FRAME"))
        assertTrue(appStateSource().contains("performanceTrace.recordStartupSystemSplashHandoff()"))
    }

    @Test
    fun completedAndFailedPhasesNeverRetainSystemSplash() {
        val failure = AppPhase.Failed(ErrorPresentation(AppText.Plain("safe"), "operation=TEST"))

        assertFalse(shouldRetainSystemSplash(AppPhase.Ready, 0L))
        assertFalse(shouldRetainSystemSplash(AppPhase.Onboarding, 0L))
        assertFalse(shouldRetainSystemSplash(failure, 0L))
    }

    @Test
    fun stalledAttemptTimesOutAndRetryCanAwaitTheSameAttempt() =
        runTest {
            val attempt = CompletableDeferred<Unit>()

            assertFalse(awaitBootstrapAttempt(attempt, timeoutMillis = 1L))
            assertTrue(attempt.isActive)

            attempt.complete(Unit)
            assertTrue(awaitBootstrapAttempt(attempt, timeoutMillis = 1L))
        }

    @Test
    fun normalAttemptCompletesWithoutTimeout() =
        runTest {
            val attempt = CompletableDeferred(Unit)

            assertTrue(awaitBootstrapAttempt(attempt, timeoutMillis = 1L))
        }

    private fun mainActivitySource(): String =
        sequenceOf(
            File("src/main/java/dev/ipf/whitenoise/android/MainActivity.kt"),
            File("app/src/main/java/dev/ipf/whitenoise/android/MainActivity.kt"),
        ).firstOrNull(File::isFile)?.readText() ?: error("Missing MainActivity.kt")

    private fun appStateSource(): String =
        sequenceOf(
            File("src/main/java/dev/ipf/whitenoise/android/state/AppState.kt"),
            File("app/src/main/java/dev/ipf/whitenoise/android/state/AppState.kt"),
        ).firstOrNull(File::isFile)?.readText() ?: error("Missing AppState.kt")

    private fun performanceTraceSource(): String =
        sequenceOf(
            File("src/main/java/dev/ipf/whitenoise/android/state/AppPerformanceTrace.kt"),
            File("app/src/main/java/dev/ipf/whitenoise/android/state/AppPerformanceTrace.kt"),
        ).firstOrNull(File::isFile)?.readText() ?: error("Missing AppPerformanceTrace.kt")

    private fun startupPerformanceSource(): String =
        sequenceOf(
            File("src/main/java/dev/ipf/whitenoise/android/diagnostics/StartupPerformanceDiagnostics.kt"),
            File("app/src/main/java/dev/ipf/whitenoise/android/diagnostics/StartupPerformanceDiagnostics.kt"),
        ).firstOrNull(File::isFile)?.readText() ?: error("Missing StartupPerformanceDiagnostics.kt")
}
